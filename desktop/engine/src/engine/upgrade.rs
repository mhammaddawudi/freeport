//! Connect first, then look for better: a slow edge is handed over at once
//! rather than held back while the search goes on, and a faster edge of the
//! same protocol is looked for in the background. Once one is measured, the
//! session moves onto it in a quick swap.

use std::collections::HashSet;
use std::net::SocketAddr;
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::Duration;

use warp::api::{Cancel, Endpoint};

use super::board::{self, SLOW_KBPS};
use super::Engine;
use crate::net::ports;
use crate::settings::Settings;

/// The first look waits for the session to settle.
const FIRST_LOOK: Duration = Duration::from_secs(10);
const LOOK_EVERY: Duration = Duration::from_secs(20);
const LOOKS: usize = 6;
/// Swaps per session, so a line where every edge is slow does not keep swapping.
pub(super) const MAX_UPGRADES: u32 = 2;
const TRIAL_BASE: u16 = 44_819;
const TRIAL_STARTUP: Duration = Duration::from_secs(10);
const TRIAL_BYTES: usize = 1_000_000;
const TRIAL_WINDOW: Duration = Duration::from_millis(2_500);

/// What the hold loop ends with when a faster edge is ready.
pub(super) const UPGRADE_READY: &str = "a faster edge is ready; moving onto it";

/// The edge the next attempt opens first: its protocol's settings, the edge,
/// and whether Automatic chose it.
#[derive(Clone)]
pub(crate) struct Upgrade {
    pub settings: Settings,
    pub endpoint: Endpoint,
    pub via_auto: bool,
}

/// Whether an edge measured at `found` is worth leaving `current` for.
pub(super) fn worth_it(current: u64, found: u64) -> bool {
    found >= SLOW_KBPS && found >= current.saturating_mul(2).max(current + 150)
}

impl Engine {
    /// Looks for an edge faster than `current` while the session runs; when
    /// one is measured it is left in `upgrade_to` for the hold loop to see.
    pub(super) async fn look_for_upgrade(self: Arc<Self>, settings: Settings, current: Endpoint, kbps: u64, via_auto: bool) {
        let protocol = settings.protocol;
        let Ok(identity) = self.core.probe_identity(protocol).await else { return };
        let mut tried: HashSet<SocketAddr> = HashSet::from([current.socket()]);
        tokio::time::sleep(FIRST_LOOK).await;
        for _ in 0..LOOKS {
            let skip: HashSet<SocketAddr> = tried.iter().copied().chain(self.slow.lock().iter().copied()).collect();
            let Ok(edge) = self.core.scan(&identity, &settings, &skip, &Cancel::new()).await else {
                tokio::time::sleep(LOOK_EVERY).await;
                continue;
            };
            tried.insert(edge.socket());
            let Some(port) = ports::free_from(TRIAL_BASE) else { return };
            let job = self.core.start_tunnel(identity.clone(), edge, &settings, port).await;
            let measured = if ports::await_carrying(port, TRIAL_STARTUP).await {
                board::measure(port, TRIAL_BYTES, TRIAL_WINDOW, 0).await.ok()
            } else {
                None
            };
            let reaches = measured.is_some() && ports::reaches(port).await;
            drop(job);
            ports::await_released(port, Duration::from_millis(1_500)).await;
            match measured {
                Some(m) if reaches && worth_it(kbps, m.kbps) => {
                    log::info!(
                        target: "freeport",
                        "[+] {} {} carries {} KB/s against {} KB/s now; switching to it",
                        protocol.name(), edge.socket(), m.kbps, kbps
                    );
                    self.slow.lock().insert(current.socket());
                    let found = Endpoint { rtt_ms: m.first_byte_ms, ..edge };
                    *self.upgrade_to.lock() = Some(Upgrade { settings, endpoint: found, via_auto });
                    return;
                }
                Some(m) => log::info!(target: "freeport", "[*] {} {} carries {} KB/s; staying on the current edge", protocol.name(), edge.socket(), m.kbps),
                None => log::info!(target: "freeport", "[*] {} {} carried nothing; staying on the current edge", protocol.name(), edge.socket()),
            }
            tokio::time::sleep(LOOK_EVERY).await;
        }
    }

    /// Whether this session may still swap onto a faster edge.
    pub(super) fn may_upgrade(&self) -> bool {
        self.upgrades.load(Ordering::SeqCst) < MAX_UPGRADES
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_clearly_faster_edge_is_worth_a_swap() {
        assert!(worth_it(21, 400));
        assert!(!worth_it(21, 120));
        assert!(!worth_it(250, 380));
        assert!(worth_it(250, 600));
    }
}
