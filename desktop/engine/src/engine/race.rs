//! Finds a way out: known edges and fresh scans of every wanted protocol at
//! once, the first tunnel that carries real data wins. On a filtered line
//! nobody can say beforehand which protocol gets through, and trying them
//! one after another made the person wait out every dead one.
//!
//! Everything here lives in the future it is polled in: dropping the race
//! drops the scans and closes the tunnels it had opened.

use std::collections::HashSet;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use futures::stream::{FuturesUnordered, StreamExt};
use parking_lot::Mutex;
use tokio::sync::mpsc;
use tokio::time::{sleep, timeout, Instant};
use warp::api::{Cancel, Endpoint};

use super::core::CoreJob;
use super::board::{self, SLOW_KBPS};
use super::{native_exit, tuner, Engine, Phase};
use crate::model::{Protocol, ScanMode};
use crate::net::ports;
use crate::settings::Settings;

/// The core's own SOCKS ports are searched for from here, out of the way of
/// the front ports apps are pointed at; one block per lane.
const INNER_BASE: u16 = 41_819;
const LANE_PORTS: u16 = 100;

/// One edge gets this long when nothing else waits in its lane.
const STARTUP: Duration = Duration::from_secs(20);
/// A MASQUE handshake made through Psiphon abroad: Psiphon starts first.
const HANDOFF_STARTUP: Duration = Duration::from_secs(150);
/// An edge that worked before is up within this or has gone stale.
const KNOWN_PATIENCE: Duration = Duration::from_secs(4);
const FOUND_PATIENCE: Duration = Duration::from_secs(8);
/// A known edge that still works is up within this, and spares the line a scan.
const SCAN_HEAD_START: Duration = Duration::from_millis(1_500);
const SCAN_WITHIN: Duration = Duration::from_secs(20);
const SHARED_FETCH: Duration = Duration::from_secs(4);
const SHARED_TRIES: usize = 2;
const SCANS: usize = 3;
const RESCAN_DELAY: Duration = Duration::from_secs(1);

pub(super) const LIMIT: Duration = Duration::from_secs(60);
/// One protocol picked by hand gets less: what follows it is another protocol.
pub(super) const PICKED_LIMIT: Duration = Duration::from_secs(40);
pub(super) const HANDOFF_LIMIT: Duration = Duration::from_secs(200);

/// A tunnel that is open and has carried data from outside.
pub(crate) struct Route {
    pub job: CoreJob,
    /// None when the core picks the edge itself.
    pub endpoint: Option<Endpoint>,
    pub settings: Settings,
    pub port: u16,
    pub via_auto: bool,
    /// It runs on the second identity, so the next one beside it must use the first.
    pub spare: bool,
}

impl Route {
    pub fn pinned(&self) -> bool {
        !self.settings.pinned_peer.trim().is_empty()
    }
}

pub(super) struct Search {
    pub wanted: Vec<Settings>,
    /// Edges that carried before, best first.
    pub known: Vec<(Protocol, Endpoint)>,
    pub skip: HashSet<SocketAddr>,
    pub via_auto: bool,
    pub spare: bool,
    pub limit: Duration,
    /// The person is waiting for it, so its steps show in the status.
    pub shown: bool,
}

#[derive(Clone)]
struct Candidate {
    settings: Settings,
    endpoint: Endpoint,
    known: bool,
}

impl Engine {
    /// None when nothing carried within the search's limit.
    pub(super) async fn race(&self, search: Search) -> Option<Route> {
        // HTTP/2's switches are the ones only it reads; the rest goes with each job.
        let first = search.wanted.iter().find(|s| s.protocol.is_tcp()).or(search.wanted.first())?;
        self.core.apply_environment(first);
        for settings in &search.wanted {
            if let Some(name) = self.cache.name(settings.protocol, settings.ip_version) {
                self.core.prefer_name(settings.protocol, &name).await;
            }
        }
        let lanes = ["masque", "wg"].into_iter().enumerate().filter_map(|(index, transport)| {
            let wanted: Vec<&Settings> = search.wanted.iter().filter(|s| s.protocol.transport() == transport).collect();
            (!wanted.is_empty()).then(|| self.lane(wanted, INNER_BASE + index as u16 * LANE_PORTS, &search))
        });
        let mut lanes: FuturesUnordered<_> = lanes.collect();
        timeout(search.limit, async {
            while let Some(route) = lanes.next().await {
                if route.is_some() {
                    return route;
                }
            }
            None
        })
        .await
        .ok()
        .flatten()
    }

    /// One identity's protocols: they scan side by side, and their edges are
    /// opened one at a time, since two tunnels on one identity push each
    /// other out.
    async fn lane(&self, wanted: Vec<&Settings>, ports_from: u16, search: &Search) -> Option<Route> {
        let failed = Mutex::new(search.skip.clone());
        let (found, mut waiting) = mpsc::unbounded_channel::<Candidate>();
        for (protocol, endpoint) in &search.known {
            if let Some(settings) = wanted.iter().find(|s| s.protocol == *protocol) {
                let _ = found.send(Candidate { settings: (*settings).clone(), endpoint: *endpoint, known: true });
            }
        }
        let known = !waiting.is_empty();
        let pinned = wanted.iter().any(|s| !s.pinned_peer.trim().is_empty());
        let failures = &failed;
        let scans = async move {
            let shared = async {
                if !pinned {
                    self.shared_into(&wanted, &found).await;
                }
            };
            let scans = async {
                if known {
                    sleep(SCAN_HEAD_START).await;
                }
                let scans = wanted.iter().map(|settings| self.scan_until(settings, failures, &found, search.spare));
                futures::future::join_all(scans).await;
            };
            tokio::join!(shared, scans);
            // Nothing more will come; what is being opened keeps its time.
            drop(found);
            std::future::pending::<()>().await
        };
        let opening = async {
            let mut next = waiting.recv().await?;
            loop {
                if !pinned && failed.lock().contains(&next.endpoint.socket()) {
                    next = waiting.recv().await?;
                    continue;
                }
                let handoff = native_exit::handoff(&next.settings).is_some();
                let patience = if handoff {
                    HANDOFF_STARTUP
                } else if next.known {
                    KNOWN_PATIENCE
                } else {
                    FOUND_PATIENCE
                };
                let started = Instant::now();
                let after = {
                    let attempt = self.open(&next, ports_from, search);
                    tokio::pin!(attempt);
                    let overtaken = async {
                        sleep(patience).await;
                        match waiting.recv().await {
                            Some(other) => other,
                            None => std::future::pending().await,
                        }
                    };
                    tokio::select! {
                        opened = &mut attempt => match opened {
                            Some(route) => return Some(route),
                            None => None,
                        },
                        other = overtaken => Some(other),
                    }
                };
                log::debug!(target: "freeport", "[*] {} given up after {}ms", next.endpoint.socket(), started.elapsed().as_millis());
                failed.lock().insert(next.endpoint.socket());
                if handoff {
                    // The next attempt leaves the exit country to Psiphon.
                    return None;
                }
                next = match after {
                    Some(other) => other,
                    None => waiting.recv().await?,
                };
            }
        };
        tokio::select! {
            route = opening => route,
            () = scans => None,
        }
    }

    /// Edges others measured as fast on this protocol, once the shared list answers.
    async fn shared_into(&self, wanted: &[&Settings], found: &mpsc::UnboundedSender<Candidate>) {
        let v6 = ports::has_ipv6();
        let lists = wanted.iter().map(|settings| async move {
            let mut edges = timeout(SHARED_FETCH, board::fetch(settings.protocol, settings.ip_version, None)).await.unwrap_or_default();
            edges.retain(|e| e.kbps >= SLOW_KBPS && (v6 || e.addr.is_ipv4()));
            edges.sort_by_key(|e| e.reel_ms());
            for edge in edges.into_iter().take(SHARED_TRIES) {
                let _ = found.send(Candidate { settings: (*settings).clone(), endpoint: edge.endpoint(), known: true });
            }
        });
        futures::future::join_all(lists).await;
    }

    /// Scans for one protocol, again each time what it found has failed.
    async fn scan_until(&self, settings: &Settings, failed: &Mutex<HashSet<SocketAddr>>, found: &mpsc::UnboundedSender<Candidate>, spare: bool) {
        let protocol = settings.protocol;
        let identity = match self.core.identity_of(protocol, spare).await {
            Ok(identity) => identity,
            Err(e) => return log::warn!(target: "freeport", "[-] {} identity: {e:#}", protocol.name()),
        };
        for turn in 0..SCANS {
            let mut quick = settings.clone();
            // The first look takes the first edge that answers: what it is
            // worth shows when its tunnel is opened.
            if turn == 0 && settings.scan_mode == ScanMode::Smart {
                quick.scan_mode = ScanMode::Turbo;
            }
            let skip = failed.lock().clone();
            match timeout(SCAN_WITHIN, self.core.scan(&identity, &quick, &skip, &Cancel::new())).await {
                Ok(Ok(endpoint)) => {
                    log::info!(target: "freeport", "[+] {} {} answered in {}ms", protocol.name(), endpoint.socket(), endpoint.rtt_ms);
                    self.note_reach(protocol, endpoint.rtt_ms as i64);
                    let _ = found.send(Candidate { settings: settings.clone(), endpoint, known: false });
                    while !failed.lock().contains(&endpoint.socket()) {
                        sleep(Duration::from_millis(200)).await;
                    }
                }
                Ok(Err(e)) => {
                    log::warn!(target: "freeport", "[-] {}: {e:#}", protocol.name());
                    self.note_reach(protocol, super::probe::NO_ANSWER);
                    // Counted against this recipe, so the tuner moves off one the network blocks.
                    self.tuner.record(protocol, tuner::Recipe::of(settings), 0);
                    sleep(RESCAN_DELAY).await;
                }
                Err(_) => log::info!(target: "freeport", "[-] {}: no answer yet, looking again", protocol.name()),
            }
        }
    }

    async fn open(&self, candidate: &Candidate, ports_from: u16, search: &Search) -> Option<Route> {
        let Candidate { settings, endpoint, known } = candidate;
        let (protocol, socket) = (settings.protocol, endpoint.socket());
        let identity = self.core.identity_of(protocol, search.spare).await.ok()?;
        let port = ports::free_from(ports_from)?;
        self.core.apply_mtu(settings);
        log::info!(target: "freeport", "[*] opening {} tunnel to {socket}{}", protocol.name(), if *known { ", known from before" } else { "" });
        if search.shown {
            self.update(|status| {
                status.phase = Phase::Connecting;
                status.protocol = Some(protocol);
                status.endpoint = Some(*endpoint);
            });
        }
        let mut job = self.core.start_tunnel(identity, *endpoint, settings, port).await;
        let handoff = native_exit::handoff(settings).is_some();
        let startup = if handoff { HANDOFF_STARTUP } else { STARTUP };
        let failure = tokio::select! {
            ready = ports::await_carrying(port, startup) => (!ready).then(|| format!("did not come up within {}s", startup.as_secs())),
            reason = job.outcome() => Some(reason),
        };
        if let Some(reason) = failure {
            log::warn!(target: "freeport", "[-] {} {socket}: {reason}", protocol.name());
            self.cache.forget_edge(protocol, settings.ip_version, *endpoint);
            if super::attempt::refused(&reason) {
                // It would turn the tunnel down again.
                self.slow.lock().insert(socket);
            } else {
                self.tuner.record(protocol, tuner::Recipe::of(settings), 0);
            }
            self.note_native_exit_failed(settings);
            return None;
        }
        let pinned = !settings.pinned_peer.trim().is_empty();
        let opens = if search.via_auto { ports::OPENS_NEEDED } else { 1 };
        if !pinned && !ports::healthy(port, opens).await {
            log::warn!(target: "freeport", "[-] {} {socket} opened but nothing outside answered through it", protocol.name());
            self.cache.forget_edge(protocol, settings.ip_version, *endpoint);
            self.slow.lock().insert(socket);
            self.tuner.record(protocol, tuner::Recipe::of(settings), 0);
            return None;
        }
        Some(Route { job, endpoint: Some(*endpoint), settings: settings.clone(), port, via_auto: search.via_auto, spare: search.spare })
    }
}

/// A helper task that ends with whatever holds it.
pub(crate) struct Helper(pub tokio::task::JoinHandle<()>);

impl Drop for Helper {
    fn drop(&mut self) {
        self.0.abort();
    }
}

/// Keeps `old` alive for a while after the session has moved off it, so
/// the downloads on it finish; ends early with the session.
pub(super) fn linger(engine: &Arc<Engine>, old: Route) {
    const LINGER: Duration = Duration::from_secs(30);
    let task = tokio::spawn(async move {
        sleep(LINGER).await;
        drop(old);
    });
    *engine.lingering.lock() = Some(Helper(task));
}
