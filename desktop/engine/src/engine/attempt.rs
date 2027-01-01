//! One connection attempt, from the search for a way out to the moment the tunnel drops.

use std::collections::HashSet;
use std::net::SocketAddr;
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::{Duration, Instant};

use tokio::time::timeout;
use warp::api::Endpoint;

use super::health::Watch;
use super::race::{self, Helper, Route, Search};
use super::upgrade::Current;
use super::{native_exit, tuner, Engine, Outcome, Phase, Status};
use crate::model::{self, Protocol};
use crate::net::{exit, ports};
use crate::settings::Settings;

/// Warp in warp's SOCKS port is searched for from here, past the race's own.
const MANAGED_BASE: u16 = 42_119;
/// Psiphon's SOCKS port is searched for from here.
const RELAY_BASE: u16 = 42_819;

const MANAGED_STARTUP: Duration = Duration::from_secs(90);
/// Psiphon's first start downloads its server list; later ones take ~20s.
const RELAY_STARTUP: Duration = Duration::from_secs(75);
/// How long WARP has the line to itself before Psiphon starts beside it.
const STANDBY_AFTER: Duration = Duration::from_secs(6);
/// WARP is preferred when it is this close behind Psiphon.
const STANDBY_GRACE: Duration = Duration::from_secs(3);
/// The first V2Ray connection fetches and tests the public configs.
const CONFIGS_STARTUP: Duration = Duration::from_secs(150);
/// A session settles before the config lists are fetched through it.
const CONFIGS_WARM_DELAY: Duration = Duration::from_secs(30);
/// How often a long session looks again; the pool itself decides whether it is old.
const CONFIGS_WARM_EVERY: Duration = Duration::from_secs(30 * 60);
/// With the way abroad cut, hundreds of resolvers may have to be tried before one carries.
const DNS_STARTUP: Duration = Duration::from_secs(180);
/// Snowflake finds a volunteer and Tor builds its circuits; often minutes.
const TOR_STARTUP: Duration = Duration::from_secs(240);
const POLL: Duration = Duration::from_secs(1);
const LATENCY_EVERY: Duration = Duration::from_secs(15);
const LATENCY_KEPT: usize = 60;
/// Psiphon's open connections get this long after the session has moved to WARP.
const RELAY_LINGER: Duration = Duration::from_secs(3);

/// Psiphon, Tor or a V2Ray config, up on its own.
struct Direct {
    settings: Settings,
    port: u16,
    via_auto: bool,
}

impl Engine {
    pub(super) async fn attempt_once(self: &Arc<Self>, settings: &Settings) -> Outcome {
        let next = self.next.lock().take();
        if let Some(route) = next {
            return self.hold(route).await;
        }
        let protocol = settings.protocol;
        self.update(|status| *status = Status { phase: Phase::Preparing, protocol: Some(protocol), ..Status::default() });
        if protocol == Protocol::Auto {
            return self.attempt_auto(settings).await;
        }
        if protocol.is_direct() {
            return self.run_direct(settings, false).await;
        }
        let settings = self.tuned(settings);
        log::info!(
            target: "freeport",
            "[*] {} · scan {} · noize {} · ip {}",
            protocol.name(),
            settings.scan_mode.wire_for(protocol),
            settings.effective_noize().wire(),
            settings.ip_version.wire()
        );
        if protocol == Protocol::Gool {
            return match self.open_managed(&settings, false).await {
                Ok(route) => self.hold(route).await,
                Err(reason) => Outcome::failed(reason),
            };
        }
        self.set_phase(Phase::Scanning, Some(protocol));
        let limit = if native_exit::handoff(&settings).is_some() { race::HANDOFF_LIMIT } else { race::PICKED_LIMIT };
        match self.race(self.search(vec![settings], false, limit)).await {
            Some(route) => self.hold(route).await,
            None => {
                // An edge that failed a while ago may well be the one that works now.
                self.slow.lock().clear();
                Outcome::failed(format!("scan: no {} edge carried anything on this network", protocol.name()))
            }
        }
    }

    /// Opens whatever gets through first, whichever protocol that is: the
    /// edges that carried before and a scan of every protocol side by side,
    /// with Psiphon joining when WARP is not up within seconds. What the
    /// winner is worth is measured once the person is online.
    async fn attempt_auto(self: &Arc<Self>, base: &Settings) -> Outcome {
        log::info!(target: "freeport", "[*] automatic: every protocol at once, the first that carries wins");
        self.set_phase(Phase::Scanning, Some(Protocol::Auto));
        let network = crate::net::netwatch::network_id();
        // It carried here while WARP did not: no sense in waiting.
        let at_once = self.psiphon_carried_on.lock().as_deref() == Some(&*network);
        let warp = self.race(self.search(self.candidates(base), true, race::LIMIT));
        let psiphon = async {
            tokio::time::sleep(if at_once { Duration::ZERO } else { STANDBY_AFTER }).await;
            log::info!(target: "freeport", "[*] automatic: starting psiphon beside the search");
            self.open_direct(&base.with_protocol(Protocol::Psiphon), true).await
        };
        match first_up(warp, psiphon, STANDBY_GRACE).await {
            First::Warp(route) => {
                self.relay.stop().await;
                *self.psiphon_carried_on.lock() = None;
                return self.hold(route).await;
            }
            First::Standby(direct) => {
                *self.psiphon_carried_on.lock() = Some(network.to_string());
                return self.hold_direct(direct).await;
            }
            First::Neither(reason) => log::warn!(target: "freeport", "[-] nothing carried on MASQUE or WireGuard, nor psiphon: {reason}"),
        }
        self.relay.stop().await;
        self.slow.lock().clear();

        // Warp in warp hides WireGuard inside WireGuard and often gets
        // through where both alone stall.
        match self.open_managed(&base.with_protocol(Protocol::Gool), true).await {
            Ok(route) => return self.hold(route).await,
            Err(reason) => log::warn!(target: "freeport", "[-] {reason}"),
        }
        // V2Ray is picked by hand only; Automatic never connects with it.
        if super::tor::is_available() {
            log::info!(target: "freeport", "[*] automatic: nothing else answered, trying {}", Protocol::Tor.name());
            return self.run_direct(&base.with_protocol(Protocol::Tor), true).await;
        }
        Outcome::failed("automatic: nothing answered on MASQUE, WireGuard, Psiphon or Tor")
    }

    fn search(&self, wanted: Vec<Settings>, via_auto: bool, limit: Duration) -> Search {
        let skip = self.slow.lock().clone();
        Search { known: self.known(&wanted, &skip), wanted, skip, via_auto, spare: false, limit, shown: !via_auto }
    }

    /// This computer's own last good edge per protocol, the fastest protocol first.
    pub(super) fn known(&self, wanted: &[Settings], skip: &HashSet<SocketAddr>) -> Vec<(Protocol, Endpoint)> {
        // An IPv6 edge on a line without IPv6 fails at once (os error 10051
        // on Windows) and costs a try; it is left for when the line has it.
        let v6 = ports::has_ipv6();
        let mut known: Vec<(Protocol, Endpoint)> = wanted
            .iter()
            .filter(|s| s.pinned_peer.trim().is_empty())
            .filter_map(|s| Some((s.protocol, self.cache.recall(s.protocol, s.ip_version)?)))
            .filter(|(_, e)| (v6 || e.ip.is_ipv4()) && !skip.contains(&e.socket()))
            .collect();
        known.sort_by_key(|(p, _)| std::cmp::Reverse(self.tuner.expected(*p)));
        known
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

    /// After the core failed to reach the exit country by itself, the rest of the session uses Psiphon.
    pub(super) fn note_native_exit_failed(&self, settings: &Settings) {
        if !native_exit::covers(settings) || self.native_exit_failed.swap(true, Ordering::SeqCst) {
            return;
        }
        log::warn!(
            target: "freeport",
            "[-] {} could not exit in {} by itself; Psiphon carries the exit from here",
            settings.protocol.name(),
            settings.exit_country
        );
    }

    /// Warp in warp, run by the core on its own.
    async fn open_managed(self: &Arc<Self>, settings: &Settings, via_auto: bool) -> Result<Route, String> {
        let port = ports::free_from(MANAGED_BASE).ok_or("no free local port for the tunnel")?;
        self.core.apply_environment(settings);
        self.set_phase(Phase::Connecting, Some(Protocol::Gool));
        log::info!(target: "freeport", "[*] handing the double hop to the core");
        let mut job = self.core.start_managed(settings, port).map_err(|e| format!("core: {e:#}"))?;
        let failure = tokio::select! {
            ready = ports::await_reaching(port, MANAGED_STARTUP) => {
                (!ready).then(|| format!("warp in warp did not carry anything within {}s", MANAGED_STARTUP.as_secs()))
            }
            reason = job.outcome() => Some(format!("tunnel: {reason}")),
        };
        if let Some(reason) = failure {
            self.note_native_exit_failed(settings);
            return Err(reason);
        }
        Ok(Route { job, endpoint: None, settings: settings.clone(), port, via_auto, spare: false })
    }

    /// Psiphon, Tor or V2Ray on its own: no scan and no Cloudflare edge, just
    /// the program's own SOCKS port behind the front ones for as long as it runs.
    async fn run_direct(self: &Arc<Self>, settings: &Settings, via_auto: bool) -> Outcome {
        self.set_phase(Phase::Connecting, Some(settings.protocol));
        match self.open_direct(settings, via_auto).await {
            Ok(direct) => self.hold_direct(direct).await,
            Err(reason) => Outcome::failed(reason),
        }
    }

    async fn open_direct(self: &Arc<Self>, settings: &Settings, via_auto: bool) -> Result<Direct, String> {
        let protocol = settings.protocol;
        let port = ports::free_from(RELAY_BASE).ok_or("no free local port for the proxy")?;
        let started = match protocol {
            Protocol::Tor => self.tor.start(port, TOR_STARTUP).await,
            Protocol::Dns => self.dns.start(port, DNS_STARTUP).await,
            Protocol::Configs => self.start_configs(port, CONFIGS_STARTUP).await,
            Protocol::Mine => self.mine.start(port, CONFIGS_STARTUP).await,
            _ => {
                let country = if settings.region_unlock { settings.exit_country.as_str() } else { "" };
                self.relay.start(0, port, country, RELAY_STARTUP).await
            }
        };
        started.map_err(|e| format!("{e:#}"))?;
        // Up is not the same as carrying: Psiphon reports a tunnel the
        // moment it has one, even to a server that then passes nothing.
        if !ports::await_reaching(port, direct_reach_within(protocol)).await {
            self.stop_direct(protocol).await;
            return Err(format!("{} came up but nothing outside answered through it", protocol.name()));
        }
        Ok(Direct { settings: settings.clone(), port, via_auto })
    }

    async fn hold_direct(self: &Arc<Self>, direct: Direct) -> Outcome {
        let Direct { settings, port, via_auto } = direct;
        let protocol = settings.protocol;
        self.front.point_at(port);
        let since = Instant::now();
        let config = match protocol {
            Protocol::Mine => self.mine.active(),
            Protocol::Configs => self.configs.active_name(),
            Protocol::Dns => self.dns.active(),
            _ => None,
        };
        self.update(|status| {
            status.phase = Phase::Connected;
            status.protocol = Some(protocol);
            status.via_auto = via_auto;
            status.since = Some(since);
            status.relayed = false;
            status.endpoint = None;
            status.config = config;
        });
        log::info!(target: "freeport", "[+] connected through {}", protocol.name());
        let _checks = Helper(tokio::spawn(self.clone().watch_exit(settings.clone(), port, None)));
        let _warm = (!protocol.is_v2ray() && protocol != Protocol::Dns).then(|| Helper(tokio::spawn(self.clone().warm_configs(port))));
        let _return = via_auto.then(|| {
            let current = Current { settings: settings.clone(), endpoint: None, port, via_auto, spare: false, outside: true };
            Helper(tokio::spawn(self.clone().return_to_warp(current)))
        });
        // The same reach check as a Cloudflare tunnel, so a session that
        // goes silent ends instead of staying green. Tor and DNS are left out:
        // they are slow enough to miss the probe while still carrying.
        let mut watch = (!protocol.is_slow()).then(|| Watch::new(port, None));
        let reason = loop {
            tokio::time::sleep(POLL).await;
            if let Some(reason) = self.moving() {
                tokio::time::sleep(RELAY_LINGER).await;
                break reason;
            }
            let alive = match protocol {
                Protocol::Tor => self.tor.is_alive(),
                Protocol::Dns => self.dns.is_alive(),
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
        self.stop_direct(protocol).await;
        Outcome { reason, held: since.elapsed() }
    }

    /// Sends new connections to the tunnel that is ready to take over, if there is one.
    fn moving(&self) -> Option<String> {
        let next = self.next.lock();
        let next = next.as_ref()?;
        self.front.point_at(next.port);
        let edge = next.endpoint.map(|e| format!(" {}", e.socket())).unwrap_or_default();
        let reason = format!("moving to {}{edge}, which is faster", next.settings.protocol.name());
        log::info!(target: "freeport", "[+] {reason}");
        Some(reason)
    }

    async fn stop_direct(&self, protocol: Protocol) {
        match protocol {
            Protocol::Tor => self.tor.stop().await,
            Protocol::Dns => self.dns.stop().await,
            Protocol::Configs => self.configs.stop().await,
            Protocol::Mine => self.mine.stop().await,
            _ => self.relay.stop().await,
        }
    }

    /// While another session is up, keeps V2Ray's pool fresh through it, so
    /// the fastest configs are ready when V2Ray is chosen or Automatic falls back.
    async fn warm_configs(self: Arc<Self>, port: u16) {
        self.dns.servers.refresh(port).await;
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

    /// Points the proxies at `route` and watches it until it ends or a better one is ready.
    async fn hold(self: &Arc<Self>, mut route: Route) -> Outcome {
        let (settings, endpoint, inner) = (route.settings.clone(), route.endpoint, route.port);
        if let (Some(endpoint), false) = (endpoint, route.pinned()) {
            let name = self.core.name(settings.protocol).await;
            self.cache.remember(settings.protocol, settings.ip_version, endpoint, name);
        }
        self.update(|status| {
            status.protocol = Some(settings.protocol);
            status.via_auto = route.via_auto;
            status.endpoint = endpoint;
        });
        // A Psiphon that does not come up says nothing about the tunnel under
        // it, which just carried real data. The tunnel stays; only the exit
        // is Cloudflare's, and the status shows no Psiphon.
        let relayed = match self.start_relay(&settings, inner).await {
            Ok(relayed) => relayed,
            Err(reason) => {
                log::warn!(target: "freeport", "[-] {reason}; staying connected without region unlock");
                None
            }
        };
        self.front.point_at(relayed.unwrap_or(inner));
        let since = Instant::now();
        self.update(|status| {
            status.phase = Phase::Connected;
            // One that took over from another goes on with its clock.
            status.since = status.since.or(Some(since));
            status.relayed = relayed.is_some();
            status.config = None;
        });
        let via = endpoint.map(|e| format!(" via {}", e.socket())).unwrap_or_default();
        log::info!(target: "freeport", "[+] connected{via}");
        log::info!(target: "freeport", "[*] SOCKS5 127.0.0.1:{} · HTTP 127.0.0.1:{}", self.front.ports().0, self.front.ports().1);

        let _checks = Helper(tokio::spawn(self.clone().watch_exit(settings.clone(), inner, relayed)));
        let _warm = Helper(tokio::spawn(self.clone().warm_configs(inner)));
        let _scout = endpoint
            .filter(|_| !route.pinned())
            .map(|edge| Helper(tokio::spawn(self.clone().scout(settings.clone(), edge, inner, !route.spare))));
        let current = Current { settings: settings.clone(), endpoint, port: inner, via_auto: route.via_auto, spare: route.spare, outside: false };
        let _tend = Helper(tokio::spawn(self.clone().tend(current)));

        let mut watch = Watch::new(inner, relayed);
        let reason = loop {
            tokio::time::sleep(POLL).await;
            if let Some(reason) = self.moving() {
                race::linger(self, route);
                return Outcome { reason, held: since.elapsed() };
            }
            if route.job.is_finished() {
                break route.job.outcome().await;
            }
            if let Some(reason) = self.check_health(&mut watch).await {
                break reason;
            }
        };
        let held = since.elapsed();
        if let (Some(endpoint), true) = (endpoint, held < super::STABLE) {
            // An edge whose tunnel dies within seconds is not one to hurry back to.
            self.cache.forget_edge(settings.protocol, settings.ip_version, endpoint);
            self.slow.lock().insert(endpoint.socket());
            log::warn!(target: "freeport", "[-] {} dropped {}s in; trying others first", settings.protocol.name(), held.as_secs());
        }
        if relayed.is_some() {
            self.relay.stop().await;
        }
        Outcome { reason, held }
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

enum First {
    Warp(Route),
    Standby(Direct),
    Neither(String),
}

/// Whichever is up first; `warp` still wins when it comes within `grace` of the standby.
async fn first_up(
    warp: impl std::future::Future<Output = Option<Route>>,
    standby: impl std::future::Future<Output = Result<Direct, String>>,
    grace: Duration,
) -> First {
    tokio::pin!(warp, standby);
    tokio::select! {
        route = &mut warp => match route {
            Some(route) => First::Warp(route),
            None => match standby.await {
                Ok(direct) => First::Standby(direct),
                Err(reason) => First::Neither(reason),
            },
        },
        ready = &mut standby => match ready {
            Ok(direct) => match timeout(grace, warp).await {
                Ok(Some(route)) => First::Warp(route),
                _ => First::Standby(direct),
            },
            Err(reason) => match warp.await {
                Some(route) => First::Warp(route),
                None => First::Neither(reason),
            },
        },
    }
}

/// How long a direct core gets to show real data after it says it is up.
/// Tor builds its first circuits slowly, and DNS is slow all the way.
fn direct_reach_within(protocol: Protocol) -> Duration {
    if protocol.is_slow() { Duration::from_secs(60) } else { Duration::from_secs(25) }
}

/// Whether the core said the edge refused the tunnel itself (an error
/// status to CONNECT-IP), as opposed to not answering.
pub(super) fn refused(reason: &str) -> bool {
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
