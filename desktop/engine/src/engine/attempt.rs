//! One connection attempt, from scan to the moment the tunnel drops.

use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::{Duration, Instant};

use warp::account::Identity;
use warp::api::{Cancel, Endpoint};
use tokio::task::JoinHandle;
use tokio::time::timeout;

use super::board::{self, SharedEdge, SLOW_KBPS};
use super::core::CoreJob;
use super::health::Watch;
use super::{native_exit, tuner, upgrade, Engine, Outcome, Phase, Status};
use crate::model::{self, Protocol};
use crate::net::{exit, ports};
use crate::settings::Settings;

/// The core's own SOCKS port is searched for from here, out of the way of
/// the front ports apps are pointed at.
const INNER_BASE: u16 = 41_819;
/// Psiphon's SOCKS port is searched for from here.
const RELAY_BASE: u16 = 42_819;

const TUNNEL_STARTUP: Duration = Duration::from_secs(75);
/// A good edge on a slow line still takes a few seconds of TCP and TLS.
const REMEMBERED_STARTUP: Duration = Duration::from_secs(15);
const MANAGED_STARTUP: Duration = Duration::from_secs(90);
/// A MASQUE handshake made through Psiphon abroad: Psiphon starts first.
const HANDOFF_STARTUP: Duration = Duration::from_secs(150);
/// Psiphon's first start downloads its server list; later ones take ~20s.
const RELAY_STARTUP: Duration = Duration::from_secs(75);
/// The first V2Ray connection fetches and tests the public configs.
const CONFIGS_STARTUP: Duration = Duration::from_secs(150);
/// Through Automatic the pool is already built: only its configs are tried.
const CONFIGS_AUTO_STARTUP: Duration = Duration::from_secs(45);
/// A session settles before the config lists are fetched through it.
const CONFIGS_WARM_DELAY: Duration = Duration::from_secs(30);
/// How often a long session looks again; the pool itself decides whether it is old.
const CONFIGS_WARM_EVERY: Duration = Duration::from_secs(30 * 60);
/// Snowflake finds a volunteer and Tor builds its circuits; often minutes.
const TOR_STARTUP: Duration = Duration::from_secs(240);
const PORT_RELEASE: Duration = Duration::from_millis(1_500);
const POLL: Duration = Duration::from_secs(1);
const LATENCY_EVERY: Duration = Duration::from_secs(15);
const LATENCY_KEPT: usize = 60;

/// Long enough for a few rounds of H2 probes on a line with 2s round trips.
/// The Smart scan returns a few seconds after its first answer, so this is
/// enough for H2 on a line with multi-second round trips.
const AUTO_LANE: Duration = Duration::from_secs(12);
const AUTO_PING: Duration = Duration::from_secs(20);
/// What Automatic keeps without comparing the other protocols it found.
const AUTO_GOOD_KBPS: u64 = 800;
const AUTO_GRACE: Duration = Duration::from_millis(4_000);
const MAX_KNOWN_TRIES: usize = 2;
/// Through Automatic a remembered edge either carries at once or is passed over.
const AUTO_REMEMBERED_STARTUP: Duration = Duration::from_secs(8);
/// An edge that answered the scan but carries nothing within this is passed
/// over: some networks let WireGuard's handshake by and drop the rest.
const AUTO_TUNNEL_STARTUP: Duration = Duration::from_secs(20);
/// The second look at protocols the first round cut short.
const AUTO_SECOND_LANE: Duration = Duration::from_secs(20);
const SHARED_FETCH: Duration = Duration::from_secs(4);

/// Enough to see whether an edge carries video, cheap enough for every connection.
const JUDGE_BYTES: usize = 2_000_000;
const JUDGE_WINDOW: Duration = Duration::from_millis(2_500);
const DEAD_CHECK: Duration = Duration::from_secs(8);
const UPLOAD_BYTES: usize = 384 * 1024;
/// Below this an edge is never handed over, however long the search has been.
const DEAD_KBPS: u64 = 32;

/// Aborts a helper task when the attempt that started it ends.
struct Helper(JoinHandle<()>);

impl Drop for Helper {
    fn drop(&mut self) {
        self.0.abort();
    }
}

impl Engine {
    pub(super) async fn attempt_once(self: &Arc<Self>, settings: &Settings) -> Outcome {
        let protocol = settings.protocol;
        self.update(|status| {
            *status = Status { phase: Phase::Preparing, protocol: Some(protocol), ..Status::default() }
        });
        if let Some(outcome) = self.open_upgrade().await {
            return outcome;
        }
        if protocol == Protocol::Auto {
            return self.attempt_auto(settings).await;
        }
        if protocol.is_direct() {
            return self.run_direct(settings).await;
        }
        let tuned = self.tuned(settings);
        let settings = &tuned;
        self.core.apply_environment(settings);
        log::info!(
            target: "freeport",
            "[*] {} · scan {} · noize {} · ip {}",
            protocol.name(),
            settings.scan_mode.wire_for(protocol),
            settings.effective_noize().wire(),
            settings.ip_version.wire()
        );
        if protocol == Protocol::Gool {
            return self.run_managed(settings).await;
        }

        let identity = match self.core.identity(protocol).await {
            Ok(identity) => identity,
            Err(e) => return Outcome::failed(format!("identity: {e:#}")),
        };

        if settings.pinned_peer.trim().is_empty() {
            let shared = self.shared(protocol, settings).await;
            for (_, edge) in self.known(&[(protocol, shared)], settings).into_iter().take(MAX_KNOWN_TRIES) {
                let outcome = self.try_remembered(identity.clone(), edge.endpoint(), settings, false).await;
                if outcome.connected || outcome.rotate {
                    return outcome;
                }
            }
            self.cache.forget(protocol, settings.ip_version);
        }

        self.set_phase(Phase::Scanning, Some(protocol));
        log::info!(target: "freeport", "[*] scanning for a reachable edge");
        let skip = self.slow.lock().clone();
        let endpoint = match self.core.scan(&identity, settings, &skip, &Cancel::new()).await {
            Ok(endpoint) => endpoint,
            Err(e) => {
                self.note_reach(protocol, super::probe::NO_ANSWER);
                // Counted against this recipe, so the tuner moves off one the network blocks.
                self.tuner.record(protocol, tuner::Recipe::of(settings), 0);
                return Outcome::failed(format!("scan: {e:#}"));
            }
        };
        self.note_reach(protocol, endpoint.rtt_ms as i64);
        log::info!(target: "freeport", "[+] edge {} answered in {}ms", endpoint.socket(), endpoint.rtt_ms);
        self.run_tunnel(identity, endpoint, settings, TUNNEL_STARTUP, false).await
    }

    /// Prefers MASQUE H2 whenever its edge answers within [`AUTO_H2_LANE`];
    /// only then races MASQUE and WireGuard, and hands over to warp in warp
    /// when nothing answers. WireGuard scans beside H2 the whole time, so a
    /// blocked H2 costs no extra wait. The two MASQUE carriers never scan at
    /// once: the core reads H2 or H3 from one process-wide variable.
    /// Whatever carries the most, whichever protocol that is: first the
    /// edges measured fastest by anyone, then a scan where every protocol
    /// gets the same chance and the quickest answer wins.
    async fn attempt_auto(self: &Arc<Self>, base: &Settings) -> Outcome {
        let candidates = [Protocol::MasqueH2, Protocol::MasqueH3, Protocol::WireGuard];
        let mut identities = Vec::new();
        for protocol in candidates {
            match self.core.identity(protocol).await {
                Ok(identity) => identities.push((protocol, identity)),
                Err(e) => log::warn!(target: "freeport", "[-] {} identity: {e:#}", protocol.name()),
            }
        }
        let identity_of = |p: Protocol| identities.iter().find(|(q, _)| *q == p).map(|(_, i)| i.clone());

        // The user waits on this: a known edge that carries ends the search
        // at once. Protocols not measured here yet are measured by the
        // sessions that use them, never ahead of the connection.
        if base.pinned_peer.trim().is_empty() {
            let mut shared = Vec::new();
            for protocol in candidates {
                shared.push((protocol, self.shared(protocol, base).await));
            }
            let known = self.known(&shared, base);
            if !known.is_empty() {
                log::info!(target: "freeport", "[*] automatic: {} edge(s) known to be fast, fastest first", known.len());
            }
            let benched = self.benched.lock().clone();
            let mut known: Vec<_> = known.into_iter().filter(|(p, _)| !benched.contains(p)).collect();
            known.sort_by_key(|(p, _)| std::cmp::Reverse(self.tuner.expected(*p)));
            for (protocol, edge) in known.into_iter().take(MAX_KNOWN_TRIES) {
                let Some(identity) = identity_of(protocol) else { continue };
                let chosen = self.tuned(&base.with_protocol(protocol));
                self.core.apply_environment(&chosen);
                self.auto_has_more.store(true, Ordering::SeqCst);
                let outcome = self.try_remembered(identity, edge.endpoint(), &chosen, true).await;
                self.auto_has_more.store(false, Ordering::SeqCst);
                if outcome.connected {
                    return outcome;
                }
                if outcome.rotate {
                    log::info!(target: "freeport", "[*] {}", outcome.reason);
                }
            }
        }

        log::info!(target: "freeport", "[*] automatic: scanning every protocol");
        self.set_phase(Phase::Scanning, Some(Protocol::Auto));
        let found = self.scan_lanes(&identities, base, &[], AUTO_LANE).await;
        for (protocol, _) in &identities {
            match found.iter().find(|(p, _)| p == protocol) {
                Some((_, endpoint)) => self.note_reach(*protocol, endpoint.rtt_ms as i64),
                None => {
                    self.note_reach(*protocol, super::probe::NO_ANSWER);
                    // Counts as measured for a while, so it does not hold
                    // later connections back from the edges known here.
                    if self.tuner.measured(*protocol).is_none() {
                        let missed = self.tuned(&base.with_protocol(*protocol));
                        self.tuner.record(*protocol, tuner::Recipe::of(&missed), 0);
                    }
                }
            }
        }

        let mut tried: Vec<Protocol> = Vec::new();
        if let Some(outcome) = self.carry_first(&identities, found, base, &mut tried).await {
            return outcome;
        }
        // The first answer cut the other lanes short: a WireGuard handshake
        // that came back first but carried nothing must not hide MASQUE.
        let untried: Vec<Protocol> = identities.iter().map(|(p, _)| *p).filter(|p| !tried.contains(p)).collect();
        if !untried.is_empty() {
            log::info!(target: "freeport", "[*] automatic: looking again at {}", names(&untried));
            self.set_phase(Phase::Scanning, Some(Protocol::Auto));
            let found = self.scan_lanes(&identities, base, &tried, AUTO_SECOND_LANE).await;
            if let Some(outcome) = self.carry_first(&identities, found, base, &mut tried).await {
                return outcome;
            }
        }
        // Everything that carried was slow: the fastest of them, now.
        if let Some(outcome) = self.settle_for_slow().await {
            if outcome.connected {
                return outcome;
            }
        }
        self.leave_cloudflare(base).await
    }

    /// Scans WireGuard beside the two MASQUE carriers, which take turns: the
    /// core reads HTTP/2 or HTTP/3 from one process-wide variable.
    async fn scan_lanes(
        self: &Arc<Self>,
        identities: &[(Protocol, Arc<Identity>)],
        base: &Settings,
        skip: &[Protocol],
        lane: Duration,
    ) -> Vec<(Protocol, Endpoint)> {
        let identity_of = |p: Protocol| identities.iter().find(|(q, _)| *q == p && !skip.contains(&p)).map(|(_, i)| i.clone());
        let wg_lane = identity_of(Protocol::WireGuard)
            .map(|identity| self.spawn_scan(identity, self.tuned(&base.with_protocol(Protocol::WireGuard))));
        let masque_protocols: Vec<Protocol> = [Protocol::MasqueH2, Protocol::MasqueH3].into_iter().filter(|p| !skip.contains(p)).collect();
        let masque = identity_of(Protocol::MasqueH2)
            .or_else(|| identity_of(Protocol::MasqueH3))
            .filter(|_| !masque_protocols.is_empty())
            .map(|identity| {
                let engine = self.clone();
                let base = base.clone();
                tokio::spawn(async move {
                    let mut found = Vec::new();
                    for protocol in masque_protocols {
                        let settings = engine.tuned(&base.with_protocol(protocol));
                        engine.core.apply_environment(&settings);
                        let skip = engine.slow.lock().clone();
                        match timeout(lane, engine.core.scan(&identity, &settings, &skip, &Cancel::new())).await {
                            Ok(Ok(endpoint)) => {
                                log::info!(target: "freeport", "[+] {} answered in {}ms", protocol.name(), endpoint.rtt_ms);
                                engine.note_reach(protocol, endpoint.rtt_ms as i64);
                                found.push((protocol, endpoint));
                            }
                            Ok(Err(e)) => log::warn!(target: "freeport", "[-] {}: {e:#}", protocol.name()),
                            Err(_) => log::warn!(target: "freeport", "[-] {}: no edge within {}s", protocol.name(), lane.as_secs()),
                        }
                    }
                    found
                })
            });
        // HTTP/2 counts only once its scan completes a handshake: a TCP
        // connect to 443 also succeeds where the tunnel is then dropped, and
        // Automatic would keep opening a tunnel that never comes up.
        race([wg_lane, masque], lane + AUTO_PING - AUTO_LANE).await
    }

    /// Opens the protocols found, best first, until one carries. A protocol
    /// that answered but did not carry, or carried too slowly, is benched
    /// for the session and the next one is tried at once.
    async fn carry_first(
        self: &Arc<Self>,
        identities: &[(Protocol, Arc<Identity>)],
        found: Vec<(Protocol, Endpoint)>,
        base: &Settings,
        tried: &mut Vec<Protocol>,
    ) -> Option<Outcome> {
        let benched = self.benched.lock().clone();
        let mut seen = Vec::new();
        // One edge per protocol per round: the next edge of a protocol
        // that failed would most likely fail the same way.
        let ranked: Vec<(Protocol, Endpoint)> = rank(found, &benched, |p| self.tuner.expected(p))
            .into_iter()
            .filter(|(p, _)| {
                let first = !seen.contains(p);
                seen.push(*p);
                first
            })
            .collect();
        let last = ranked.len().saturating_sub(1);
        for (index, (protocol, endpoint)) in ranked.into_iter().enumerate() {
            let Some(identity) = identities.iter().find(|(p, _)| *p == protocol).map(|(_, i)| i.clone()) else { continue };
            if !tried.contains(&protocol) {
                tried.push(protocol);
            }
            log::info!(target: "freeport", "[+] automatic: {} chosen ({}ms)", protocol.name(), endpoint.rtt_ms);
            let chosen = self.tuned(&base.with_protocol(protocol));
            self.core.apply_environment(&chosen);
            self.auto_has_more.store(index < last, Ordering::SeqCst);
            let outcome = self.run_tunnel(identity, endpoint, &chosen, AUTO_TUNNEL_STARTUP, true).await;
            self.auto_has_more.store(false, Ordering::SeqCst);
            if outcome.connected {
                return Some(outcome);
            }
            // Slow, with others found: compare the next one before settling.
            if outcome.rotate {
                log::info!(target: "freeport", "[*] {}", outcome.reason);
                continue;
            }
            log::warn!(target: "freeport", "[-] automatic: {} answered but did not carry ({}), trying the next", protocol.name(), outcome.reason);
            if !outcome.rotate {
                self.tuner.record(protocol, tuner::Recipe::of(&chosen), 0);
            }
            let mut benched = self.benched.lock();
            if !benched.contains(&protocol) {
                benched.push(protocol);
            }
        }
        None
    }

    /// Cloudflare is out of reach here: the tunnels that do not go through it.
    async fn leave_cloudflare(self: &Arc<Self>, base: &Settings) -> Outcome {
        // V2Ray is picked by hand only; Automatic never connects with it.
        for protocol in [Protocol::Psiphon, Protocol::Tor] {
            if protocol == Protocol::Tor && !super::tor::is_available() {
                continue;
            }
            log::info!(target: "freeport", "[*] automatic: nothing carried on MASQUE or WireGuard, trying {}", protocol.name());
            let outcome = self.run_direct_via(&base.with_protocol(protocol), true).await;
            if outcome.connected {
                return outcome;
            }
            log::warn!(target: "freeport", "[-] {}", outcome.reason);
        }
        Outcome::failed("automatic: nothing answered on MASQUE, WireGuard, V2Ray, Psiphon or Tor")
    }

    /// `settings` with the obfuscation that has carried fastest here, when tuning is on.
    pub(super) fn tuned(&self, settings: &Settings) -> Settings {
        let settings = &Settings {
            native_exit: settings.native_exit && !self.native_exit_failed.load(Ordering::SeqCst),
            ..settings.clone()
        };
        if !settings.auto_tune || settings.protocol == Protocol::Auto || settings.protocol.is_direct() {
            return settings.clone();
        }
        let recipe = self.tuner.recipe_for(settings.protocol, settings.effective_noize());
        if recipe != tuner::Recipe::plain(settings.effective_noize()) {
            log::info!(target: "freeport", "[*] tuning: {} with {recipe:?}", settings.protocol.name());
        }
        Settings { noize: recipe.noize, masque_mtu: recipe.masque_mtu, fragment: settings.fragment || recipe.fragment, ..settings.clone() }
    }

    async fn shared(&self, protocol: Protocol, settings: &Settings) -> Vec<SharedEdge> {
        timeout(SHARED_FETCH, board::fetch(protocol, settings.ip_version, None)).await.unwrap_or_default()
    }

    /// Known edges across protocols, by how soon a reel would start: the
    /// shared fast ones first, then this Mac's own last good edge per protocol.
    fn known(&self, shared: &[(Protocol, Vec<SharedEdge>)], settings: &Settings) -> Vec<(Protocol, SharedEdge)> {
        let slow = self.slow.lock().clone();
        let mut measured: Vec<(Protocol, SharedEdge)> = shared
            .iter()
            .flat_map(|(p, edges)| edges.iter().map(move |e| (*p, *e)))
            .filter(|(_, e)| e.kbps >= SLOW_KBPS)
            .collect();
        measured.sort_by_key(|(_, e)| e.reel_ms());
        for (protocol, _) in shared {
            if let Some(e) = self.cache.recall(*protocol, settings.ip_version) {
                measured.push((*protocol, SharedEdge { addr: e.ip, port: e.port, rtt: e.rtt_ms, kbps: 0, up: 0 }));
            }
        }
        let mut seen = std::collections::HashSet::new();
        // An IPv6 edge on a line without IPv6 fails at once (os error 10051
        // on Windows) and costs a try; it is left for when the line has it.
        let v6 = ports::has_ipv6();
        measured
            .into_iter()
            .filter(|(_, e)| v6 || e.addr.is_ipv4())
            .filter(|(p, e)| !slow.contains(&e.endpoint().socket()) && seen.insert((*p, e.endpoint().socket())))
            .collect()
    }

    fn spawn_scan(self: &Arc<Self>, identity: Arc<Identity>, settings: Settings) -> JoinHandle<Vec<(Protocol, Endpoint)>> {
        let engine = self.clone();
        tokio::spawn(async move {
            let skip = engine.slow.lock().clone();
            match engine.core.scan(&identity, &settings, &skip, &Cancel::new()).await {
                Ok(endpoint) => {
                    log::info!(target: "freeport", "[+] {} answered in {}ms", settings.protocol.name(), endpoint.rtt_ms);
                    vec![(settings.protocol, endpoint)]
                }
                Err(e) => {
                    log::warn!(target: "freeport", "[-] {}: {e:#}", settings.protocol.name());
                    Vec::new()
                }
            }
        })
    }

    async fn try_remembered(
        self: &Arc<Self>,
        identity: Arc<Identity>,
        endpoint: Endpoint,
        settings: &Settings,
        via_auto: bool,
    ) -> Outcome {
        log::info!(target: "freeport", "[*] trying the last good {} edge {} first", settings.protocol.name(), endpoint.socket());
        let startup = if via_auto { AUTO_REMEMBERED_STARTUP } else { REMEMBERED_STARTUP };
        let outcome = self.run_tunnel(identity, endpoint, settings, startup, via_auto).await;
        if !outcome.connected {
            log::warn!(target: "freeport", "[-] {} did not come back ({}), scanning instead", endpoint.socket(), outcome.reason);
        }
        outcome
    }

    /// Connects the fastest edge dropped as slow this session; None when
    /// there is none or its identity cannot be opened.
    pub(super) async fn settle_for_slow(self: &Arc<Self>) -> Option<Outcome> {
        let slow = self.best_slow.lock().take()?;
        let identity = self.core.identity(slow.settings.protocol).await.ok()?;
        log::info!(
            target: "freeport",
            "[*] nothing faster came up; going back to {} ({} KB/s)",
            slow.endpoint.socket(), slow.kbps
        );
        self.slow.lock().remove(&slow.endpoint.socket());
        self.settling.store(true, Ordering::SeqCst);
        let outcome = self.run_tunnel(identity, slow.endpoint, &slow.settings, REMEMBERED_STARTUP, slow.via_auto).await;
        self.settling.store(false, Ordering::SeqCst);
        Some(outcome)
    }

    async fn run_tunnel(
        self: &Arc<Self>,
        identity: Arc<Identity>,
        endpoint: Endpoint,
        settings: &Settings,
        startup: Duration,
        via_auto: bool,
    ) -> Outcome {
        let outcome = self.open_tunnel(identity, endpoint, settings, startup, via_auto).await;
        // The edge answered and then nothing came through: counted against
        // this disguise on this network, so the next try steps it up.
        if !outcome.connected && !outcome.rotate && !refused(&outcome.reason) {
            self.tuner.record(settings.protocol, tuner::Recipe::of(settings), 0);
        }
        // An edge that refuses the tunnel outright (an H2 edge answering
        // CONNECT-IP with an error status) will refuse it again; skip it.
        if !outcome.connected && refused(&outcome.reason) {
            log::warn!(target: "freeport", "[-] {} refused the tunnel; leaving it out", endpoint.socket());
            self.slow.lock().insert(endpoint.socket());
            self.cache.forget(settings.protocol, settings.ip_version);
        }
        outcome
    }

    async fn open_tunnel(
        self: &Arc<Self>,
        identity: Arc<Identity>,
        endpoint: Endpoint,
        settings: &Settings,
        startup: Duration,
        via_auto: bool,
    ) -> Outcome {
        let Some(port) = ports::free_from(INNER_BASE) else {
            return Outcome::failed("no free local port for the tunnel");
        };
        self.update(|status| {
            status.phase = Phase::Connecting;
            status.protocol = Some(settings.protocol);
            status.endpoint = Some(endpoint);
            status.via_auto = via_auto;
        });
        log::info!(target: "freeport", "[*] opening {} tunnel to {}", settings.protocol.name(), endpoint.socket());
        let job = self.core.start_tunnel(identity, endpoint, settings, port).await;
        // A handshake made through Psiphon abroad waits for Psiphon first.
        let startup = if native_exit::handoff(settings).is_some() { startup.max(HANDOFF_STARTUP) } else { startup };
        let outcome = self.serve(job, Some(endpoint), settings, port, startup).await;
        ports::await_released(port, PORT_RELEASE).await;
        self.note_native_exit(settings, &outcome);
        outcome
    }

    /// After the core failed to reach the exit country by itself, the rest of the session uses Psiphon.
    fn note_native_exit(&self, settings: &Settings, outcome: &Outcome) {
        if outcome.connected || !native_exit::covers(settings) || self.native_exit_failed.swap(true, Ordering::SeqCst) {
            return;
        }
        log::warn!(
            target: "freeport",
            "[-] {} could not exit in {} by itself; Psiphon carries the exit from here",
            settings.protocol.name(),
            settings.exit_country
        );
    }

    async fn run_managed(self: &Arc<Self>, settings: &Settings) -> Outcome {
        let Some(port) = ports::free_from(INNER_BASE) else {
            return Outcome::failed("no free local port for the tunnel");
        };
        self.set_phase(Phase::Connecting, Some(Protocol::Gool));
        log::info!(target: "freeport", "[*] handing the double hop to the core");
        let job = match self.core.start_managed(settings, port) {
            Ok(job) => job,
            Err(e) => return Outcome::failed(format!("core: {e:#}")),
        };
        let outcome = self.serve(job, None, settings, port, MANAGED_STARTUP).await;
        ports::await_released(port, PORT_RELEASE).await;
        self.note_native_exit(settings, &outcome);
        outcome
    }

    /// Waits for the core's proxy to accept, then holds the session.
    async fn serve(
        self: &Arc<Self>,
        mut job: CoreJob,
        endpoint: Option<Endpoint>,
        settings: &Settings,
        port: u16,
        startup: Duration,
    ) -> Outcome {
        tokio::select! {
            ready = ports::await_carrying(port, startup) => {
                if !ready {
                    return Outcome::failed(format!("the tunnel did not come up within {}s", startup.as_secs()));
                }
            }
            reason = job.outcome() => return Outcome::failed(format!("tunnel: {reason}")),
        }
        self.hold(job, endpoint, settings, port).await
    }

    /// Psiphon or Tor on its own: no scan and no Cloudflare edge, just the
    /// program's own SOCKS port behind the front ones for as long as it runs.
    async fn run_direct(self: &Arc<Self>, settings: &Settings) -> Outcome {
        self.run_direct_via(settings, false).await
    }

    async fn run_direct_via(self: &Arc<Self>, settings: &Settings, via_auto: bool) -> Outcome {
        let protocol = settings.protocol;
        self.set_phase(Phase::Connecting, Some(protocol));
        let Some(port) = ports::free_from(RELAY_BASE) else {
            return Outcome::failed("no free local port for the proxy");
        };
        let started = match protocol {
            Protocol::Tor => self.tor.start(port, TOR_STARTUP).await,
            Protocol::Configs => self.start_configs(port, if via_auto { CONFIGS_AUTO_STARTUP } else { CONFIGS_STARTUP }).await,
            Protocol::Mine => self.mine.start(port, CONFIGS_STARTUP).await,
            _ => {
                let country = if settings.region_unlock { settings.exit_country.as_str() } else { "" };
                self.relay.start(0, port, country, RELAY_STARTUP).await
            }
        };
        if let Err(e) = started {
            return Outcome::failed(format!("{e:#}"));
        }
        // Up is not the same as carrying: Psiphon reports a tunnel the
        // moment it has one, even to a server that then passes nothing.
        if !ports::await_reaching(port, direct_reach_within(protocol)).await {
            self.stop_direct(protocol).await;
            return Outcome::failed(format!("{} came up but nothing outside answered through it", protocol.name()));
        }
        self.front.point_at(port);
        let since = Instant::now();
        let config = match protocol {
            Protocol::Mine => self.mine.active(),
            Protocol::Configs => self.configs.active_name(),
            _ => None,
        };
        self.update(|status| {
            status.phase = Phase::Connected;
            status.since = Some(since);
            status.relayed = false;
            status.endpoint = None;
            status.config = config;
        });
        log::info!(target: "freeport", "[+] connected through {}", protocol.name());
        let _checks = Helper(tokio::spawn(self.clone().watch_exit(settings.clone(), port, None)));
        let _warm = (!protocol.is_v2ray()).then(|| Helper(tokio::spawn(self.clone().warm_configs(port))));
        // The same reach check as a Cloudflare tunnel, so a session that
        // goes silent ends instead of staying green. Tor is left out: its
        // circuits are slow enough to miss the probe while still carrying.
        let mut watch = (protocol != Protocol::Tor).then(|| Watch::new(port, None));
        let reason = loop {
            tokio::time::sleep(POLL).await;
            let alive = match protocol {
                Protocol::Tor => self.tor.is_alive(),
                Protocol::Configs => self.configs.is_alive(),
                Protocol::Mine => self.mine.is_alive(),
                _ => self.relay.is_alive(),
            };
            if !alive {
                break format!("{} stopped", protocol.name());
            }
            if let Some(watch) = watch.as_mut() {
                if let Some(reason) = self.check_health(watch).await {
                    break reason;
                }
            }
        };
        self.front.point_at(0);
        self.stop_direct(protocol).await;
        Outcome { reason, held: since.elapsed(), connected: true, rotate: false }
    }

    async fn stop_direct(&self, protocol: Protocol) {
        match protocol {
            Protocol::Tor => self.tor.stop().await,
            Protocol::Configs => self.configs.stop().await,
            Protocol::Mine => self.mine.stop().await,
            _ => self.relay.stop().await,
        }
    }

    /// While another session is up, keeps V2Ray's pool fresh through it, so
    /// the fastest configs are ready when V2Ray is chosen or Automatic falls back.
    async fn warm_configs(self: Arc<Self>, port: u16) {
        if !super::configs::is_available() {
            return;
        }
        tokio::time::sleep(CONFIGS_WARM_DELAY).await;
        loop {
            self.configs.warm(port).await;
            tokio::time::sleep(CONFIGS_WARM_EVERY).await;
        }
    }

    /// V2Ray, with Psiphon briefly beside it when the lists can only be
    /// fetched from outside: nothing kept and no config known to fetch through.
    async fn start_configs(self: &Arc<Self>, port: u16, within: Duration) -> anyhow::Result<()> {
        let mut via = Vec::new();
        if self.configs.needs_bootstrap() {
            if let Some(helper) = ports::free_from(port + 1) {
                log::info!(target: "freeport", "[*] configs: fetching the lists through Psiphon");
                if self.relay.start(0, helper, "", RELAY_STARTUP).await.is_ok() {
                    via.push(helper);
                }
            }
        }
        let started = self.configs.start(port, within, &via).await;
        if !via.is_empty() {
            self.relay.stop().await;
        }
        started
    }

    async fn hold(
        self: &Arc<Self>,
        mut job: CoreJob,
        endpoint: Option<Endpoint>,
        settings: &Settings,
        inner: u16,
    ) -> Outcome {
        // The tunnel carried a test connection, so the edge is worth coming
        // back to even if Psiphon does not come up behind it.
        let pinned = !settings.pinned_peer.trim().is_empty();
        if let (Some(endpoint), false) = (endpoint, pinned) {
            // Speed is checked before the proxy is handed over, so a slow
            // edge is swapped while the status still says connecting.
            self.judged_kbps.store(u64::MAX, Ordering::SeqCst);
            if let Some(verdict) = self.judge(settings, endpoint, inner).await {
                return Outcome { reason: verdict.reason, held: Duration::ZERO, connected: false, rotate: !verdict.dead };
            }
            self.cache.remember(settings.protocol, settings.ip_version, endpoint);
        }
        // A Psiphon that does not come up says nothing about the tunnel under
        // it, which just carried the judge's download: dropping it sent
        // Automatic round every protocol, burning good edges, while Psiphon
        // failed the same way each time. The tunnel stays; only the exit is
        // Cloudflare's, and the status shows no Psiphon.
        let relayed = match self.start_relay(settings, inner).await {
            Ok(relayed) => relayed,
            Err(reason) => {
                log::warn!(target: "freeport", "[-] {reason}; staying connected without region unlock");
                None
            }
        };
        let carry = relayed.unwrap_or(inner);
        self.front.point_at(carry);
        let since = Instant::now();
        self.update(|status| {
            status.phase = Phase::Connected;
            status.since = Some(since);
            status.relayed = relayed.is_some();
            status.endpoint = endpoint;
        });
        let via = endpoint.map(|e| format!(" via {}", e.socket())).unwrap_or_default();
        log::info!(target: "freeport", "[+] connected{via}");
        log::info!(target: "freeport", "[*] SOCKS5 127.0.0.1:{} · HTTP 127.0.0.1:{}", self.front.ports().0, self.front.ports().1);

        let _checks = Helper(tokio::spawn(self.clone().watch_exit(settings.clone(), inner, relayed)));
        let _warm = Helper(tokio::spawn(self.clone().warm_configs(inner)));
        let _scout = (endpoint.is_some() && !pinned)
            .then(|| Helper(tokio::spawn(self.clone().scout(settings.clone(), endpoint.unwrap(), inner))));
        let kbps = self.judged_kbps.load(Ordering::SeqCst);
        let via_auto = self.status.borrow().via_auto;
        let _upgrade = match endpoint {
            Some(current) if !pinned && kbps < SLOW_KBPS && self.may_upgrade() => {
                log::info!(target: "freeport", "[*] connected on a slow edge ({kbps} KB/s); looking for a faster one in the background");
                Some(Helper(tokio::spawn(self.clone().look_for_upgrade(settings.clone(), current, kbps, via_auto))))
            }
            _ => None,
        };

        let mut watch = Watch::new(inner, relayed);
        let reason = loop {
            tokio::time::sleep(POLL).await;
            if job.is_finished() {
                break job.outcome().await;
            }
            if let Some(reason) = self.check_health(&mut watch).await {
                break reason;
            }
            if self.upgrade_to.lock().is_some() {
                break upgrade::UPGRADE_READY.to_string();
            }
        };
        let upgrading = reason == upgrade::UPGRADE_READY;
        let held = since.elapsed();
        let tunnel_died = job.is_finished() || reason == super::health::TUNNEL_STOPPED;
        if let (Some(endpoint), true) = (endpoint, held < super::STABLE && tunnel_died) {
            // An edge whose tunnel dies within seconds is not one to hurry
            // back to, and Automatic tries the other protocols first instead
            // of opening the same one again and again.
            self.cache.forget(settings.protocol, settings.ip_version);
            self.slow.lock().insert(endpoint.socket());
            if self.status.borrow().via_auto {
                let mut benched = self.benched.lock();
                if !benched.contains(&settings.protocol) {
                    benched.push(settings.protocol);
                }
            }
            log::warn!(target: "freeport", "[-] {} dropped {}s in; trying others first", settings.protocol.name(), held.as_secs());
        }
        self.front.point_at(0);
        if relayed.is_some() {
            self.relay.stop().await;
        }
        // A swap onto a faster edge goes straight to the next attempt.
        Outcome { reason, held, connected: true, rotate: upgrading }
    }

    /// Opens the faster edge found during the last session, if there is one.
    async fn open_upgrade(self: &Arc<Self>) -> Option<Outcome> {
        let found = self.upgrade_to.lock().take()?;
        self.upgrades.fetch_add(1, Ordering::SeqCst);
        let identity = self.core.identity(found.settings.protocol).await.ok()?;
        self.core.apply_environment(&found.settings);
        let outcome = self.try_remembered(identity, found.endpoint, &found.settings, found.via_auto).await;
        (outcome.connected || outcome.rotate).then_some(outcome)
    }

    /// Measures the edge through the fresh tunnel; Some(reason) when it is
    /// too slow for video. The upload is measured and the edge shared in
    /// the background, so the connection is not held up by it.
    async fn judge(self: &Arc<Self>, settings: &Settings, endpoint: Endpoint, port: u16) -> Option<Verdict> {
        let first = board::measure(port, JUDGE_BYTES, JUDGE_WINDOW, 0).await;
        // A second, longer look before the edge counts as dead: slow lines take seconds to the first byte.
        let measured = match if first.is_ok() { first } else { board::measure(port, JUDGE_BYTES, DEAD_CHECK, 0).await } {
            Ok(measured) => measured,
            Err(e) => {
                log::warn!(target: "freeport", "[-] could not measure {}: {e:#}", endpoint.socket());
                // The tunnel came up and a download did not: a network that
                // lets the handshake by and drops the data. Held as connected,
                // it would only be found dead by the health check later.
                if self.settling.load(Ordering::SeqCst) {
                    return None;
                }
                self.slow.lock().insert(endpoint.socket());
                self.cache.forget(settings.protocol, settings.ip_version);
                return Some(Verdict::dead(format!("{} opened but carried no data", endpoint.socket())));
            }
        };
        log::info!(
            target: "freeport",
            "[*] {} delivers {} KB/s, first byte in {}ms",
            endpoint.socket(), measured.kbps, measured.first_byte_ms
        );
        // A trickle is not a connection: at 16 KB/s an H2 edge counted as
        // connected while Telegram and Instagram never loaded.
        if measured.kbps < DEAD_KBPS && !self.settling.load(Ordering::SeqCst) {
            self.slow.lock().insert(endpoint.socket());
            self.cache.forget(settings.protocol, settings.ip_version);
            return Some(Verdict::dead(format!("{} carries only {} KB/s, too little to use", endpoint.socket(), measured.kbps)));
        }
        // The speed test is Cloudflare's own server; an edge can pass it and
        // still carry nothing to Telegram or Instagram.
        if !self.settling.load(Ordering::SeqCst) && !ports::reaches(port).await {
            self.slow.lock().insert(endpoint.socket());
            self.cache.forget(settings.protocol, settings.ip_version);
            return Some(Verdict::dead(format!("{} reaches Cloudflare but not the rest of the internet", endpoint.socket())));
        }
        let tested = SharedEdge { addr: endpoint.ip, port: endpoint.port, rtt: measured.first_byte_ms, kbps: measured.kbps, up: 0 };
        let protocol = settings.protocol;
        let ip = settings.ip_version;
        tokio::spawn(async move {
            let up = board::measure(port, 0, Duration::ZERO, UPLOAD_BYTES).await.map(|m| m.up).unwrap_or(0);
            board::report(protocol, ip, SharedEdge { up, ..tested }, Some(port)).await;
            // Refreshes the kept list through the tunnel for the next start.
            let _ = board::fetch(protocol, ip, Some(port)).await;
        });
        self.tuner.record(settings.protocol, tuner::Recipe::of(&settings), measured.kbps);
        self.judged_kbps.store(measured.kbps, Ordering::SeqCst);
        // Automatic keeps what it found: the person should not wait through
        // another search, and the scout swaps in a faster edge later.
        if self.settling.load(Ordering::SeqCst) {
            return None;
        }
        let via_auto = self.status.borrow().via_auto;
        if via_auto {
            // Automatic compares what it already found instead of searching
            // again; with nothing left to compare it keeps this one, and the
            // scout swaps in a faster edge later.
            if !self.auto_has_more.load(Ordering::SeqCst) || measured.kbps >= AUTO_GOOD_KBPS {
                return None;
            }
            let mut best = self.best_slow.lock();
            if best.as_ref().map_or(true, |b| measured.kbps > b.kbps) {
                *best = Some(SlowEdge { settings: settings.clone(), endpoint, kbps: measured.kbps, via_auto });
            }
            return Some(Verdict::slow(format!(
                "{} carries only {} KB/s here, comparing the next protocol",
                settings.protocol.name(), measured.kbps
            )));
        }
        // A slow edge is handed over at once: connected beats waiting
        // through a search. A faster one is looked for in the background.
        None
    }

    /// Starts Psiphon behind the tunnel when region unlock is on, and returns
    /// the port it serves on, or why it did not come up.
    async fn start_relay(&self, settings: &Settings, inner: u16) -> Result<Option<u16>, String> {
        if !settings.region_unlock {
            return Ok(None);
        }
        if native_exit::covers(settings) {
            log::info!(target: "freeport", "[*] the tunnel itself exits in {}; no relay behind it", settings.exit_country);
            return Ok(None);
        }
        self.set_phase(Phase::Unlocking, None);
        let port = ports::free_from(RELAY_BASE).ok_or("no free local port for region unlock")?;
        match self.relay.start(inner, port, &settings.exit_country, RELAY_STARTUP).await {
            Ok(()) => Ok(Some(port)),
            Err(e) => {
                self.relay.stop().await;
                Err(format!("region unlock did not come up: {e:#}"))
            }
        }
    }

    /// Looks up the exit, moves Psiphon off a refused country, asks Claude
    /// whether it would serve, then keeps measuring latency.
    async fn watch_exit(self: Arc<Self>, settings: Settings, inner: u16, relayed: Option<u16>) {
        let carry = relayed.unwrap_or(inner);
        let mut trace = exit::trace(carry).await.ok();

        let refused = trace.as_ref().is_some_and(|t| model::is_refused(&t.country));
        if let (true, Some(port)) = (refused, relayed) {
            if settings.exit_country.is_empty() {
                let country = trace.as_ref().map(|t| t.country.clone()).unwrap_or_default();
                log::warn!(target: "freeport", "[-] psiphon exits in {country}, which services refuse; moving to {}", model::FALLBACK_EXIT);
                self.set_phase(Phase::Unlocking, None);
                match self.relay.start(inner, port, model::FALLBACK_EXIT, RELAY_STARTUP).await {
                    Ok(()) => trace = exit::trace(carry).await.ok(),
                    Err(e) => log::warn!(target: "freeport", "[-] could not move the exit: {e:#}"),
                }
                self.set_phase(Phase::Connected, None);
            }
        }

        if let Some(found) = &trace {
            let note = if relayed.is_some() { " (region unlock)" } else { "" };
            log::info!(target: "freeport", "[*] exit {} {} · colo {}{note}", model::flag(&found.country), found.country, found.colo);
        }
        let claude = exit::claude(carry).await.ok();
        match claude {
            Some(exit::ClaudeReach::Open) => log::info!(target: "freeport", "[+] Claude answers from this exit"),
            Some(exit::ClaudeReach::Refused) => log::warn!(target: "freeport", "[-] Claude refuses this exit's region"),
            None => {}
        }
        self.update(|status| {
            status.exit = trace;
            status.claude = claude;
        });

        loop {
            if let Ok(ms) = exit::latency(carry).await {
                self.update(|status| {
                    status.latency.push(ms);
                    let excess = status.latency.len().saturating_sub(LATENCY_KEPT);
                    status.latency.drain(..excess);
                });
            }
            tokio::time::sleep(LATENCY_EVERY).await;
        }
    }
}

/// Waits for the lanes; once one finds an edge, the rest get a short grace
/// to beat it.
/// Why `judge` passed over an edge; `dead` when it carried nothing at all.
struct Verdict {
    reason: String,
    dead: bool,
}

impl Verdict {
    fn slow(reason: String) -> Self {
        Self { reason, dead: false }
    }

    fn dead(reason: String) -> Self {
        Self { reason, dead: true }
    }
}

/// How long a direct core gets to show real data after it says it is up.
/// Tor builds its first circuits slowly.
fn direct_reach_within(protocol: Protocol) -> Duration {
    if protocol == Protocol::Tor { Duration::from_secs(60) } else { Duration::from_secs(25) }
}

fn names(protocols: &[Protocol]) -> String {
    protocols.iter().map(|p| p.name()).collect::<Vec<_>>().join(", ")
}

/// Automatic's order: protocols that already failed to carry this session
/// last, the rest by the speed they have shown here, then quickest answer.
fn rank(found: Vec<(Protocol, Endpoint)>, benched: &[Protocol], expected: impl Fn(Protocol) -> u64) -> Vec<(Protocol, Endpoint)> {
    let mut ranked = found;
    ranked.sort_by_key(|(protocol, endpoint)| {
        (benched.iter().position(|b| b == protocol).map_or(0, |at| at + 1), std::cmp::Reverse(expected(*protocol)), endpoint.rtt_ms)
    });
    ranked
}

async fn race<const N: usize>(lanes: [Option<JoinHandle<Vec<(Protocol, Endpoint)>>>; N], within: Duration) -> Vec<(Protocol, Endpoint)> {
    let mut pending: Vec<JoinHandle<Vec<(Protocol, Endpoint)>>> = lanes.into_iter().flatten().collect();
    let mut found = Vec::new();
    let deadline = tokio::time::Instant::now() + within;
    let mut grace_until: Option<tokio::time::Instant> = None;

    while !pending.is_empty() {
        let limit = grace_until.unwrap_or(deadline).min(deadline);
        if tokio::time::Instant::now() >= limit {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
        let mut still = Vec::new();
        for lane in pending {
            if lane.is_finished() {
                if let Ok(more) = lane.await {
                    if !more.is_empty() {
                        grace_until.get_or_insert_with(|| tokio::time::Instant::now() + AUTO_GRACE);
                    }
                    found.extend(more);
                }
            } else {
                still.push(lane);
            }
        }
        pending = still;
    }
    pending.into_iter().for_each(|lane| lane.abort());
    found
}

#[cfg(test)]
mod tests {
    use super::*;

    fn edge(rtt: u64) -> Endpoint {
        SharedEdge { addr: "162.159.192.1".parse().unwrap(), port: 443, rtt, kbps: 0, up: 0 }.endpoint()
    }

    #[test]
    fn a_protocol_that_did_not_carry_goes_last() {
        let found = vec![(Protocol::WireGuard, edge(40)), (Protocol::MasqueH2, edge(90)), (Protocol::MasqueH3, edge(70))];
        let flat = |_: Protocol| 0;
        let order: Vec<Protocol> = rank(found.clone(), &[], flat).into_iter().map(|(p, _)| p).collect();
        assert_eq!(order, [Protocol::WireGuard, Protocol::MasqueH3, Protocol::MasqueH2]);
        let order: Vec<Protocol> = rank(found.clone(), &[Protocol::WireGuard], flat).into_iter().map(|(p, _)| p).collect();
        assert_eq!(order, [Protocol::MasqueH3, Protocol::MasqueH2, Protocol::WireGuard]);
        // The speed shown here outranks a quicker answer.
        let h2_fast = |p: Protocol| if p == Protocol::MasqueH2 { 3_000 } else { 500 };
        let order: Vec<Protocol> = rank(found, &[], h2_fast).into_iter().map(|(p, _)| p).collect();
        assert_eq!(order[0], Protocol::MasqueH2);
    }
}

/// The fastest edge a session dropped as slow, kept to fall back on.
pub(crate) struct SlowEdge {
    pub settings: Settings,
    pub endpoint: Endpoint,
    pub kbps: u64,
    pub via_auto: bool,
}

/// Whether the core said the edge refused the tunnel itself (an error
/// status to CONNECT-IP), as opposed to not answering.
fn refused(reason: &str) -> bool {
    reason.split("connect-ip status").skip(1).any(|rest| {
        let code = rest.trim_start_matches([':', ' ']);
        code.len() >= 3 && matches!(code.as_bytes()[0], b'4' | b'5') && code.as_bytes()[1..3].iter().all(u8::is_ascii_digit)
    })
}

#[cfg(test)]
mod refused_tests {
    #[test]
    fn an_error_status_is_a_refusal_and_silence_is_not() {
        assert!(super::refused("tunnel: h2 connect-ip status 400 Bad Request"));
        assert!(super::refused("[h2] connect-ip status: 403"));
        assert!(!super::refused("connect-ip status: 200"));
        assert!(!super::refused("the tunnel did not come up within 15s"));
    }
}
