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
mod native_exit;
mod relay;
pub mod configs;
pub mod tor;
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

const NETWORK_POLL: std::time::Duration = std::time::Duration::from_secs(3);
const NETWORK_SETTLE: std::time::Duration = std::time::Duration::from_millis(1500);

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
    /// Serialises connect and disconnect, so quick key presses cannot leave
    /// two sessions alive.
    control: tokio::sync::Mutex<()>,
    pub(crate) core: core::Core,
    pub(crate) cache: cache::EndpointCache,
    pub(crate) relay: Relay,
    pub(crate) tor: tor::Tor,
    pub(crate) configs: configs::Configs,
    pub(crate) mine: configs::mine::Mine,
    /// Edges found too slow for video this session; scans and the shared
    /// list skip them.
    pub(crate) slow: Mutex<std::collections::HashSet<std::net::SocketAddr>>,
    /// The fastest edge this session dropped as slow; better than nothing
    /// when nothing faster comes up.
    pub(crate) best_slow: Mutex<Option<attempt::SlowEdge>>,
    /// Set while `best_slow` is connected: the judge keeps it however slow.
    pub(crate) settling: std::sync::atomic::AtomicBool,
    /// Set while Automatic still has another found edge to compare: a slow
    /// edge then makes way for it at once, without a new search.
    pub(crate) auto_has_more: std::sync::atomic::AtomicBool,
    /// A faster edge found while a slow one carries the session; the next
    /// attempt opens it first.
    pub(crate) upgrade_to: Mutex<Option<upgrade::Upgrade>>,
    /// Swaps onto a faster edge this session.
    pub(crate) upgrades: std::sync::atomic::AtomicU32,
    /// What the last judged edge carried, in KB/s.
    pub(crate) judged_kbps: std::sync::atomic::AtomicU64,
    /// Protocols that answered Automatic's scan this session but carried
    /// nothing; the next round tries them last.
    pub(crate) benched: Mutex<Vec<crate::model::Protocol>>,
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
            control: tokio::sync::Mutex::new(()),
            core: core::Core::default(),
            cache: cache::EndpointCache::load(),
            relay: Relay::default(),
            tor: tor::Tor::default(),
            configs: configs::Configs::default(),
            mine: if cfg!(test) { configs::mine::Mine::default() } else { configs::mine::Mine::load() },
            slow: Mutex::new(Default::default()),
            best_slow: Mutex::new(None),
            settling: Default::default(),
            auto_has_more: Default::default(),
            upgrade_to: Mutex::new(None),
            upgrades: Default::default(),
            judged_kbps: Default::default(),
            benched: Mutex::new(Vec::new()),
            reach: Mutex::new(Default::default()),
            probing: Default::default(),
            native_exit_failed: Default::default(),
            tuner: if cfg!(test) { tuner::Tuner::default() } else { tuner::Tuner::load() },
        })
    }

    /// Starts the session over when the computer moves to another network
    /// while connected: a UDP tunnel keeps sending from the old one and would
    /// sit dead until the health check gave up on it.
    fn watch_network(self: Arc<Self>, settings: Settings) -> impl std::future::Future<Output = ()> + Send {
        async move { self.watch_network_loop(settings).await }
    }

    async fn watch_network_loop(self: Arc<Self>, settings: Settings) {
        let mut known = crate::net::netwatch::fingerprint();
        loop {
            tokio::time::sleep(NETWORK_POLL).await;
            let now = crate::net::netwatch::fingerprint();
            if now.is_none() || now == known {
                continue;
            }
            // A switch comes as several changes; act once it has settled.
            tokio::time::sleep(NETWORK_SETTLE).await;
            let settled = crate::net::netwatch::fingerprint();
            if settled != now {
                continue;
            }
            let empty = settled.as_deref() == Some("");
            known = settled;
            if empty || self.status.borrow().phase != Phase::Connected {
                continue;
            }
            log::info!(target: "freeport", "[*] the network changed; reconnecting on the new one");
            // Its own task: connecting ends this session, and this watcher with it.
            let engine = self.clone();
            let settings = settings.clone();
            // Boxed: the session this starts runs a watcher of its own.
            let again: std::pin::Pin<Box<dyn std::future::Future<Output = ()> + Send>> =
                Box::pin(async move { engine.connect(settings).await });
            tokio::spawn(again);
            return;
        }
    }

    /// The person's own configs, for the V2Ray tab.
    pub fn mine(&self) -> &configs::mine::Mine {
        &self.mine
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
        let engine = self.clone();
        let handle = tokio::spawn(async move { engine.run_session(settings).await });
        *self.session.lock() = Some(handle);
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
        // Aborting dropped the core job; Psiphon is a child process and is
        // stopped here rather than left to the drop.
        self.relay.stop().await;
        self.tor.stop().await;
        self.configs.stop().await;
        self.mine.stop().await;
        self.front.point_at(0);
        self.status.send_replace(Status::default());
    }

    async fn run_session(self: Arc<Self>, chosen: Settings) {
        let watcher: std::pin::Pin<Box<dyn std::future::Future<Output = ()> + Send>> =
            Box::pin(self.clone().watch_network(chosen.clone()));
        let _network = NetworkWatch(tokio::spawn(watcher));
        let mut attempt: u32 = 0;
        let mut fallback: usize = 0;
        let mut rotations: u32 = 0;
        self.slow.lock().clear();
        *self.best_slow.lock() = None;
        self.benched.lock().clear();
        self.native_exit_failed.store(false, std::sync::atomic::Ordering::SeqCst);
        *self.upgrade_to.lock() = None;
        self.upgrades.store(0, std::sync::atomic::Ordering::SeqCst);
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
            let mut outcome = self.attempt_once(&current).await;
            // A slow connection beats none: once nothing faster comes up,
            // go back to the best edge dropped as slow.
            if !outcome.connected && (!outcome.rotate || rotations >= MAX_ROTATIONS) {
                if let Some(settled) = self.settle_for_slow().await {
                    outcome = settled;
                }
            }
            self.front.point_at(0);
            // A slow edge is swapped at once, while the status still says
            // connecting, rather than after a backoff.
            if outcome.rotate && rotations < MAX_ROTATIONS {
                rotations += 1;
                continue;
            }
            rotations = 0;

            if outcome.held >= STABLE {
                attempt = 0;
                fallback = 0;
            }
            attempt += 1;
            if attempt % ATTEMPTS_PER_TRANSPORT == 0 {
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
    pub connected: bool,
    /// The edge came up but was too slow; try another straight away.
    pub rotate: bool,
}

impl Outcome {
    pub fn failed(reason: impl Into<String>) -> Outcome {
        Outcome { reason: reason.into(), held: Duration::ZERO, connected: false, rotate: false }
    }
}

const BACKOFF: Duration = Duration::from_secs(1);
const MAX_BACKOFF: Duration = Duration::from_secs(60);
const ATTEMPTS_PER_TRANSPORT: u32 = 2;
const STABLE: Duration = Duration::from_secs(30);
const MAX_ROTATIONS: u32 = 2;
