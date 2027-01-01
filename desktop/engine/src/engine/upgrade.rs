//! Connect first, then look for better: whatever carried first is handed over
//! at once, and only then measured. While it is slow, or while Psiphon stands
//! in for WARP, another tunnel is opened beside the session; when it carries
//! clearly more, new connections go to it and the old ones finish where they are.

use std::collections::HashSet;
use std::sync::Arc;
use std::time::{Duration, Instant};

use warp::api::Endpoint;

use super::board::{self, SharedEdge, SLOW_KBPS};
use super::race::{Route, Search};
use super::{tuner, Engine};
use crate::model::Protocol;
use crate::settings::Settings;

/// The person's first page or video goes ahead of the measurement.
const SETTLE: Duration = Duration::from_secs(4);
const JUDGE_BYTES: usize = 2_000_000;
const JUDGE_WINDOW: Duration = Duration::from_millis(2_500);
const UPLOAD_BYTES: usize = 384 * 1024;

const ROUNDS: usize = 3;
const EVERY: Duration = Duration::from_secs(60);
const LIMIT: Duration = Duration::from_secs(40);
/// Moves allowed within the window, so a line where everything is slow does not keep moving.
const MAX_MOVES: usize = 5;
const MOVES_WINDOW: Duration = Duration::from_secs(10 * 60);

const FIRST_WARP_LOOK: Duration = Duration::from_secs(45);
const WARP_RETURN: Duration = Duration::from_secs(3 * 60);
const MAX_WARP_RETURN: Duration = Duration::from_secs(30 * 60);

/// What a search beside the session has to know about it.
#[derive(Clone)]
pub(super) struct Current {
    pub settings: Settings,
    /// None when it does not run on a Cloudflare edge.
    pub endpoint: Option<Endpoint>,
    pub port: u16,
    pub via_auto: bool,
    pub spare: bool,
    pub outside: bool,
}

/// Whether a tunnel measured at `found` is worth leaving `current` for. From
/// one outside Cloudflare, WARP only has to match it.
pub(super) fn worth_it(current: u64, found: u64, outside: bool) -> bool {
    found >= SLOW_KBPS && if outside { found >= current } else { found >= current.saturating_mul(2).max(current + 150) }
}

/// Psiphon behind the tunnel would have to start over, and a pinned edge is the person's choice.
pub(super) fn may_move(settings: &Settings) -> bool {
    !settings.region_unlock && settings.pinned_peer.trim().is_empty()
}

impl Engine {
    /// Measures what the edge delivers, keeps and shares it, and looks for a
    /// better one while it is too slow for video.
    pub(super) async fn tend(self: Arc<Self>, current: Current) {
        tokio::time::sleep(SETTLE).await;
        let kbps = self.settle(&current).await;
        if kbps >= SLOW_KBPS || !may_move(&current.settings) {
            return;
        }
        for _ in 0..ROUNDS {
            if self.improve(&current, kbps).await {
                return;
            }
            tokio::time::sleep(EVERY).await;
        }
    }

    /// Psiphon is Automatic's fallback, not its goal: WARP is looked for beside it.
    pub(super) async fn return_to_warp(self: Arc<Self>, current: Current) {
        if !may_move(&current.settings) {
            return;
        }
        tokio::time::sleep(FIRST_WARP_LOOK).await;
        let kbps = board::measure(current.port, JUDGE_BYTES, JUDGE_WINDOW, 0).await.map(|m| m.kbps).unwrap_or(0);
        let mut wait = WARP_RETURN;
        while !self.improve(&current, kbps).await {
            tokio::time::sleep(wait).await;
            wait = (wait * 2).min(MAX_WARP_RETURN);
        }
    }

    async fn settle(&self, current: &Current) -> u64 {
        let (settings, port) = (&current.settings, current.port);
        let received = || self.front.stats.down.load(std::sync::atomic::Ordering::Relaxed);
        let (before, started) = (received(), Instant::now());
        let measured = board::measure(port, JUDGE_BYTES, JUDGE_WINDOW, 0).await.ok();
        // The person's own traffic beside the test counts towards the speed.
        let beside = (received().saturating_sub(before) * 1000 / started.elapsed().as_millis().max(1) as u64) / 1024;
        let kbps = measured.as_ref().map_or(0, |m| m.kbps) + beside;
        let name = current.endpoint.map_or_else(|| settings.protocol.name().to_string(), |e| e.socket().to_string());
        log::info!(target: "freeport", "[*] {name} delivers {kbps} KB/s");
        let (Some(endpoint), Some(measured)) = (current.endpoint, measured) else { return kbps };
        self.tuner.record(settings.protocol, tuner::Recipe::of(settings), kbps);
        if !settings.pinned_peer.trim().is_empty() {
            return kbps;
        }
        let up = board::measure_up(port, UPLOAD_BYTES).await.unwrap_or(0);
        let tested = SharedEdge { addr: endpoint.ip, port: endpoint.port, rtt: measured.first_byte_ms, kbps, up };
        board::report(settings.protocol, settings.ip_version, tested, Some(port)).await;
        // Refreshes the kept list through the tunnel for the next start.
        let _ = board::fetch(settings.protocol, settings.ip_version, Some(port)).await;
        kbps
    }

    /// Opens another tunnel beside the session and leaves it in `next` when it carries clearly more.
    async fn improve(&self, current: &Current, kbps: u64) -> bool {
        let _trial = self.trials.lock().await;
        // The tunnel left behind still holds the identity this one needs.
        while self.lingering.lock().as_ref().is_some_and(|old| !old.0.is_finished()) {
            tokio::time::sleep(Duration::from_secs(1)).await;
        }
        if !self.moves_left() {
            return false;
        }
        log::info!(target: "freeport", "[*] looking for a faster way beside this session ({kbps} KB/s)");
        let here = current.endpoint.map(|e| e.socket());
        let wanted = if current.via_auto { self.candidates(&current.settings) } else { vec![current.settings.clone()] };
        let skip: HashSet<_> = self.slow.lock().iter().copied().chain(here).collect();
        let search = Search {
            known: self.known(&wanted, &skip),
            wanted,
            skip,
            via_auto: current.via_auto,
            spare: !current.spare,
            limit: LIMIT,
            shown: false,
        };
        let found = self.race(search).await;
        let kept = match found {
            Some(found) => self.take_if_faster(found, current, kbps).await,
            None => false,
        };
        if !kept && !current.outside {
            // The running tunnel reads some switches again when it reconnects.
            self.core.apply_environment(&current.settings);
        }
        kept
    }

    async fn take_if_faster(&self, found: Route, current: &Current, kbps: u64) -> bool {
        let carries = board::measure(found.port, JUDGE_BYTES, JUDGE_WINDOW, 0).await.map(|m| m.kbps).unwrap_or(0);
        let edge = found.endpoint.map(|e| format!(" {}", e.socket())).unwrap_or_default();
        log::info!(target: "freeport", "[*] {}{edge} carries {carries} KB/s beside this session's {kbps} KB/s", found.settings.protocol.name());
        if !worth_it(kbps, carries, current.outside) {
            return false;
        }
        self.moves.lock().push(Instant::now());
        *self.next.lock() = Some(found);
        true
    }

    fn moves_left(&self) -> bool {
        let mut moves = self.moves.lock();
        moves.retain(|at| at.elapsed() < MOVES_WINDOW);
        moves.len() < MAX_MOVES
    }

    /// The protocols Automatic tries at once, each with what has carried best here.
    /// The exit country is left to Psiphon behind the tunnel: the handshake
    /// abroad takes switches every other protocol would read too.
    pub(super) fn candidates(&self, base: &Settings) -> Vec<Settings> {
        let base = Settings { native_exit: false, ..base.clone() };
        [Protocol::MasqueH2, Protocol::MasqueH3, Protocol::WireGuard].into_iter().map(|p| self.tuned(&base.with_protocol(p))).collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_clearly_faster_tunnel_is_worth_a_move() {
        assert!(worth_it(21, 400, false));
        assert!(!worth_it(21, 120, false));
        assert!(!worth_it(250, 380, false));
        assert!(worth_it(250, 600, false));
    }

    #[test]
    fn warp_only_has_to_match_what_stands_in_for_it() {
        assert!(worth_it(500, 520, true));
        assert!(!worth_it(900, 520, true));
        assert!(!worth_it(100, 200, true));
    }
}
