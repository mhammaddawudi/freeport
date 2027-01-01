//! Drives one session: route discovery, tunnel, region unlock, and the
//! reconnect loop around them. The dashboard and the headless mode both
//! watch [`Status`] and call [`Engine::connect`] / [`Engine::disconnect`].

mod attempt;
mod board;
mod cache;
mod scout;
mod upgrade;
mod core;
mod health;
mod probe;
mod race;
mod native_exit;
mod relay;
pub mod configs;
pub mod tor;
pub mod dns;
pub(crate) mod tuner;

use std::sync::Arc;
use std::time::{Duration, Instant};

use warp::api::Endpoint;
use parking_lot::Mutex;
use tokio::sync::watch;
use tokio::task::JoinHandle;

use crate::model::Protocol;
use crate::net::exit::{ClaudeReach, Trace};
use crate::net::front::Front;
use crate::settings::Settings;

pub use relay::Relay;

#[derive(Debug, Clone, PartialEq)]
pub enum Phase {
    Idle,
    Preparing,
    Scanning,
    Connecting,
    /// The tunnel is up and Psiphon is being started behind it.
    Unlocking,
    Connected,
    Reconnecting { attempt: u32, reason: String },
    Disconnecting,
}

impl Phase {
    pub fn is_engaged(&self) -> bool {
        !matches!(self, Phase::Idle)
    }
}

#[derive(Debug, Clone)]
pub struct Status {
    pub phase: Phase,
    /// The protocol carrying (or about to carry) the session — never Auto.
    pub protocol: Option<Protocol>,
    pub via_auto: bool,
    pub endpoint: Option<Endpoint>,
    pub since: Option<Instant>,
    pub relayed: bool,
    pub exit: Option<Trace>,
    pub claude: Option<ClaudeReach>,
    /// Round trips through the whole session, newest last.
    pub latency: Vec<u64>,
    /// The V2Ray config carrying the session, by the name the V2Ray tab shows.
    pub config: Option<String>,
}

impl Default for Status {
    fn default() -> Self {
        Status {
            phase: Phase::Idle,
            protocol: None,
            via_auto: false,
            endpoint: None,
            since: None,
            relayed: false,
            exit: None,
            claude: None,
            latency: Vec::new(),
            config: None,
        }
    }
}

const NETWORK_POLL: Duration = Duration::from_secs(1);
/// A switch comes as several changes; it counts once nothing has moved for this long.
const NETWORK_SETTLE: Duration = Duration::from_secs(1);
/// A line the interfaces do not show (IPv6 only, a tunnel of the person's own)
/// is tried anyway after this.
const NETWORK_WAIT: Duration = Duration::from_secs(20);

/// Whether the session has to start over, now that the interfaces read `now`
/// and it was started on `rode`. In any phase: losing the network takes the
/// session out of Connected within seconds, so a switch is seldom seen there.
fn must_restart(rode: &str, was_gone: bool, now: &str, phase: &Phase) -> bool {
    if rode.is_empty() {
        return !now.is_empty();
    }
    if now == rode {
        // It came back as it was: a tunnel that is up may still carry.
        return was_gone && *phase != Phase::Connected;
    }
    !now.is_empty() || *phase != Phase::Connected
}

/// Stops the network watcher with the session that started it.
struct NetworkWatch(JoinHandle<()>);

impl Drop for NetworkWatch {
    fn drop(&mut self) {
        self.0.abort();
    }
}

pub struct Engine {
    pub front: Front,
    status: watch::Sender<Status>,
    session: Mutex<Option<JoinHandle<()>>>,
    /// Counts sessions, so a restart meant for one never replaces a later one.
    turn: std::sync::atomic::AtomicU64,
    /// Serialises connect and disconnect, so quick key presses cannot leave
    /// two sessions alive.
    control: tokio::sync::Mutex<()>,
    pub(crate) core: core::Core,
    pub(crate) cache: cache::EndpointCache,
    pub(crate) relay: Relay,
    pub(crate) tor: tor::Tor,
    pub(crate) dns: dns::Dns,
    pub(crate) configs: configs::Configs,
    pub(crate) mine: configs::mine::Mine,
    /// Edges found too slow for video this session; scans and the shared
    /// list skip them.
    pub(crate) slow: Mutex<std::collections::HashSet<std::net::SocketAddr>>,
    /// A better tunnel, already open beside the session; the hold loop moves onto it.
    pub(crate) next: Mutex<Option<race::Route>>,
    /// The tunnel the session has just left, kept open while its last connections finish.
    pub(crate) lingering: Mutex<Option<race::Helper>>,
    /// When the session last moved between tunnels, so it does not keep moving.
    pub(crate) moves: Mutex<Vec<Instant>>,
    /// Held by whatever uses the identity the session does not.
    pub(crate) trials: tokio::sync::Mutex<()>,
    /// The network where Psiphon carried Automatic while WARP did not.
    pub(crate) psiphon_carried_on: Mutex<Option<String>>,
    pub(crate) tuner: tuner::Tuner,
    /// Each protocol's last round trip on this network in ms; -1 when it did not answer.
    pub(crate) reach: Mutex<std::collections::HashMap<Protocol, i64>>,
    pub(crate) probing: std::sync::atomic::AtomicBool,
    /// The core's own way to the exit country failed this session; Psiphon carries it instead.
    pub(crate) native_exit_failed: std::sync::atomic::AtomicBool,
}

impl Engine {
    pub fn new(front: Front) -> Arc<Engine> {
        Arc::new(Engine {
            front,
            status: watch::channel(Status::default()).0,
            session: Mutex::new(None),
            turn: Default::default(),
            control: tokio::sync::Mutex::new(()),
            core: core::Core::default(),
            cache: cache::EndpointCache::load(),
            relay: Relay::default(),
            tor: tor::Tor::default(),
            dns: dns::Dns::default(),
            configs: configs::Configs::default(),
            mine: if cfg!(test) { configs::mine::Mine::default() } else { configs::mine::Mine::load() },
            slow: Mutex::new(Default::default()),
            next: Mutex::new(None),
            lingering: Mutex::new(None),
            moves: Mutex::new(Vec::new()),
            trials: Default::default(),
            psiphon_carried_on: Mutex::new(None),
            reach: Mutex::new(Default::default()),
            probing: Default::default(),
            native_exit_failed: Default::default(),
            tuner: if cfg!(test) { tuner::Tuner::default() } else { tuner::Tuner::load() },
        })
    }

    /// Starts the session over when the computer moves to another network: a
    /// tunnel keeps sending from the old one and would sit dead until the
    /// health check gave up on it.
    async fn watch_network(self: Arc<Self>, settings: Settings, rode: String, turn: u64) {
        let mut seen = rode.clone();
        let mut since = Instant::now();
        let mut was_gone = false;
        loop {
            tokio::time::sleep(NETWORK_POLL).await;
            let Some(now) = crate::net::netwatch::fingerprint() else { continue };
            if now != seen {
                seen = now;
                since = Instant::now();
                continue;
            }
            if since.elapsed() < NETWORK_SETTLE {
                continue;
            }
            let phase = self.status.borrow().phase.clone();
            if !must_restart(&rode, was_gone, &now, &phase) {
                was_gone = now.is_empty();
                continue;
            }
            log::info!(target: "freeport", "[*] the network {}", if now.is_empty() { "went away" } else { "changed; reconnecting on the new one" });
            // Its own task: the restart ends this session, and this watcher with it.
            // Boxed: the session it starts runs a watcher of its own.
            let engine = self.clone();
            let again: std::pin::Pin<Box<dyn std::future::Future<Output = ()> + Send>> =
                Box::pin(async move { engine.restart(settings, turn).await });
            tokio::spawn(again);
            return;
        }
    }

    /// The person's own configs, for the V2Ray tab.
    pub fn mine(&self) -> &configs::mine::Mine {
        &self.mine
    }

    pub fn dns(&self) -> &dns::Dns {
        &self.dns
    }

    /// The public config picked from the list; None for automatic.
    pub fn pinned_public(&self) -> Option<String> {
        self.configs.pinned()
    }

    /// Picks a public config, or automatic with None.
    pub fn pin_public(&self, id: Option<String>) {
        self.configs.pin(id);
    }

    /// The public pool as the V2Ray tab lists it.
    pub fn public_configs(&self) -> Vec<configs::names::Listed> {
        self.configs.listing()
    }

    pub fn watch(&self) -> watch::Receiver<Status> {
        self.status.subscribe()
    }

    pub(crate) fn update(&self, change: impl FnOnce(&mut Status)) {
        self.status.send_modify(change);
    }

    pub(crate) fn set_phase(&self, phase: Phase, protocol: Option<Protocol>) {
        self.update(|status| {
            status.phase = phase;
            if protocol.is_some() {
                status.protocol = protocol;
            }
        });
    }

    /// Starts a session with `settings`, replacing any that is running.
    pub async fn connect(self: &Arc<Self>, settings: Settings) {
        let _control = self.control.lock().await;
        self.probing.store(false, std::sync::atomic::Ordering::SeqCst);
        self.stop_session().await;
        self.begin(settings);
    }

    fn begin(self: &Arc<Self>, settings: Settings) {
        let turn = self.turn.fetch_add(1, std::sync::atomic::Ordering::SeqCst) + 1;
        let engine = self.clone();
        *self.session.lock() = Some(tokio::spawn(async move { engine.run_session(settings, turn).await }));
    }

    /// Starts session `turn` over without passing through Idle, which would
    /// give back the system proxy and take the interface down. Does nothing
    /// when the person has stopped or replaced it meanwhile.
    async fn restart(self: &Arc<Self>, settings: Settings, turn: u64) {
        let _control = self.control.lock().await;
        if self.turn.load(std::sync::atomic::Ordering::SeqCst) != turn {
            return;
        }
        let Some(handle) = self.session.lock().take() else { return };
        handle.abort();
        let _ = handle.await;
        let protocol = Some(settings.protocol);
        self.status.send_replace(Status { phase: Phase::Preparing, protocol, ..Status::default() });
        self.clear_session().await;
        self.begin(settings);
    }

    pub async fn disconnect(&self) {
        let _control = self.control.lock().await;
        self.stop_session().await;
    }

    async fn stop_session(&self) {
        let running = self.session.lock().take();
        let Some(handle) = running else { return };
        if !handle.is_finished() {
            self.set_phase(Phase::Disconnecting, None);
            handle.abort();
            let _ = handle.await;
            log::info!(target: "freeport", "[*] disconnected");
        }
        self.clear_session().await;
        self.status.send_replace(Status::default());
    }

    async fn clear_session(&self) {
        self.next.lock().take();
        self.lingering.lock().take();
        // Aborting dropped the core job; Psiphon is a child process and is
        // stopped here rather than left to the drop.
        self.relay.stop().await;
        self.tor.stop().await;
        self.dns.stop().await;
        self.configs.stop().await;
        self.mine.stop().await;
        self.front.point_at(0);
    }

    /// Searching with no network only teaches the caches that everything is dead.
    async fn await_network(&self, protocol: Protocol) -> String {
        let by = Instant::now() + NETWORK_WAIT;
        let mut told = false;
        loop {
            match crate::net::netwatch::fingerprint() {
                Some(name) if !name.is_empty() => return name,
                None => return String::new(),
                Some(_) => {}
            }
            if Instant::now() >= by && crate::net::netwatch::has_route() {
                return String::new();
            }
            if !told {
                told = true;
                log::info!(target: "freeport", "[*] no network; connecting as soon as there is one");
                let reason = "no network".to_string();
                self.update(|status| {
                    *status = Status { phase: Phase::Reconnecting { attempt: 0, reason }, protocol: Some(protocol), ..Status::default() }
                });
            }
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
    }

    async fn run_session(self: Arc<Self>, chosen: Settings, turn: u64) {
        let rode = self.await_network(chosen.protocol).await;
        self.core.forget_network().await;
        let watcher: std::pin::Pin<Box<dyn std::future::Future<Output = ()> + Send>> =
            Box::pin(self.clone().watch_network(chosen.clone(), rode, turn));
        let _network = NetworkWatch(tokio::spawn(watcher));
        let mut attempt: u32 = 0;
        let mut fallback: usize = 0;
        self.slow.lock().clear();
        self.native_exit_failed.store(false, std::sync::atomic::Ordering::SeqCst);
        self.moves.lock().clear();
        loop {
            let alternatives = chosen.protocol.alternatives();
            let current = match fallback {
                0 => chosen.clone(),
                n => chosen.with_protocol(alternatives[n - 1]),
            };
            if fallback > 0 {
                log::info!(
                    target: "freeport",
                    "[*] {} is not getting through, trying {}",
                    chosen.protocol.name(),
                    current.protocol.name()
                );
            }
            let outcome = self.attempt_once(&current).await;
            // Another tunnel is up already, and the proxies point at it.
            if self.next.lock().is_some() {
                attempt = 0;
                continue;
            }
            self.front.point_at(0);

            if outcome.held >= STABLE {
                attempt = 0;
                fallback = 0;
            }
            attempt += 1;
            // A whole search came back empty: the same one again would too.
            if outcome.reason.starts_with("scan:") || attempt % ATTEMPTS_PER_TRANSPORT == 0 {
                fallback = (fallback + 1) % (alternatives.len() + 1);
            }
            // Never give up on its own: drops usually come from a network
            // change or a sleeping Mac, and fix themselves.
            let wait = (BACKOFF * 2u32.pow((attempt - 1).min(6))).min(MAX_BACKOFF);
            log::warn!(
                target: "freeport",
                "[-] {} — retrying in {}s (attempt {attempt})",
                outcome.reason,
                wait.as_secs()
            );
            self.update(|status| {
                *status = Status {
                    phase: Phase::Reconnecting { attempt, reason: outcome.reason.clone() },
                    protocol: Some(current.protocol),
                    ..Status::default()
                }
            });
            tokio::time::sleep(wait).await;
        }
    }
}

/// Why an attempt ended, and how long it carried traffic.
pub(crate) struct Outcome {
    pub reason: String,
    pub held: Duration,
}

impl Outcome {
    pub fn failed(reason: impl Into<String>) -> Outcome {
        Outcome { reason: reason.into(), held: Duration::ZERO }
    }
}

const BACKOFF: Duration = Duration::from_secs(1);
const MAX_BACKOFF: Duration = Duration::from_secs(60);
const ATTEMPTS_PER_TRANSPORT: u32 = 2;
const STABLE: Duration = Duration::from_secs(30);

#[cfg(test)]
mod network_tests {
    use super::*;

    const HOME: &str = "en0=192.168.1.5";
    const PHONE: &str = "en0=172.20.10.3";

    #[test]
    fn another_network_restarts_the_session_in_any_phase() {
        let reconnecting = Phase::Reconnecting { attempt: 3, reason: String::new() };
        for phase in [Phase::Connected, Phase::Unlocking, Phase::Scanning, Phase::Connecting, reconnecting] {
            assert!(must_restart(HOME, false, PHONE, &phase), "{phase:?}");
            assert!(must_restart(HOME, true, PHONE, &phase), "{phase:?} after a gap");
        }
    }

    #[test]
    fn a_lost_network_stops_the_search_but_not_a_live_tunnel() {
        assert!(must_restart(HOME, false, "", &Phase::Unlocking));
        assert!(!must_restart(HOME, false, "", &Phase::Connected));
    }

    #[test]
    fn the_same_network_coming_back_leaves_a_live_tunnel_alone() {
        assert!(!must_restart(HOME, true, HOME, &Phase::Connected));
        assert!(must_restart(HOME, true, HOME, &Phase::Unlocking));
        assert!(!must_restart(HOME, false, HOME, &Phase::Scanning));
    }

    #[test]
    fn a_line_without_a_name_is_left_until_one_with_a_name_appears() {
        assert!(!must_restart("", false, "", &Phase::Scanning));
        assert!(must_restart("", false, PHONE, &Phase::Scanning));
    }
}
