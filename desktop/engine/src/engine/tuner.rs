//! Learns which protocol and obfuscation carry the most here, the way the
//! Android app's Tuner does. Every session's speed is measured once it
//! connects; while nothing has been fast yet, the next connection tries a
//! profile not measured (lighter first, since obfuscation costs speed), and
//! once one is good, or all are measured, the fastest is used.

use std::collections::HashMap;
use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use parking_lot::Mutex;

use crate::model::{Noize, Protocol};
use crate::settings;

/// Fast enough that looking for better is not worth a slower connection.
pub const GOOD_KBPS: u64 = 1_500;
/// What Automatic assumes of a protocol not measured yet; WireGuard leads.
const UNMEASURED_WARM_KBPS: u64 = 1_000;
const UNMEASURED_KBPS: u64 = 800;
const TTL_SECS: u64 = 7 * 24 * 3600;
const FAILURE_TTL_SECS: u64 = 6 * 3600;
const EXPLORE: [Noize; 2] = [Noize::Off, Noize::Light];
/// A larger MASQUE packet for HTTP/3: less overhead where the path carries it.
pub const WIDE_H3_MTU: u16 = 1350;
/// Smaller MASQUE packets, for paths that drop full-size ones after the handshake.
pub const NARROW_H3_MTU: u16 = 1200;
pub const NARROW_H2_MTU: u16 = 1280;
/// Disguises from lightest to heaviest; a step up is only ever to a heavier one.
const STRENGTH: [Noize; 7] = [Noize::Off, Noize::Light, Noize::Amnezia, Noize::Balanced, Noize::Firewall, Noize::Aggressive, Noize::Gfw];

fn strength(noize: Noize) -> usize {
    STRENGTH.iter().position(|n| *n == noize).unwrap_or(0)
}

/// One combination of per-tunnel settings, measured on its own.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Recipe {
    pub noize: Noize,
    pub masque_mtu: u16,
    /// HTTP/2 only: the TLS ClientHello split across packets.
    pub fragment: bool,
}

impl Recipe {
    pub fn plain(noize: Noize) -> Recipe {
        Recipe { noize, masque_mtu: 0, fragment: false }
    }

    /// The recipe `settings` were tuned to.
    pub fn of(settings: &crate::settings::Settings) -> Recipe {
        Recipe { noize: settings.effective_noize(), masque_mtu: settings.masque_mtu, fragment: settings.fragment }
    }

    fn id(&self) -> String {
        let mut id = self.noize.wire().to_string();
        if self.masque_mtu > 0 {
            id.push_str(&format!("+mtu{}", self.masque_mtu));
        }
        if self.fragment {
            id.push_str("+frag");
        }
        id
    }
}

/// What is worth measuring for `protocol`, the preferred profile first: the
/// obfuscation, and for HTTP/3 the packet size. Only what is read per tunnel.
pub fn recipes(protocol: Protocol, preferred: Noize) -> Vec<Recipe> {
    let choices = protocol.noize_choices();
    let first = if choices.contains(&preferred) { preferred } else { choices[0] };
    let mut noizes = vec![first];
    // Plain WireGuard is fingerprinted where it is filtered at all, so it
    // keeps its disguise; only MASQUE has lighter profiles to try.
    if protocol != Protocol::WireGuard {
        noizes.extend(EXPLORE.iter().copied().filter(|n| choices.contains(n) && *n != first));
    }
    let mut all: Vec<Recipe> = noizes.into_iter().map(Recipe::plain).collect();
    if protocol == Protocol::MasqueH3 {
        all.push(Recipe { noize: first, masque_mtu: WIDE_H3_MTU, fragment: false });
    }
    // A split ClientHello gets HTTP/2 past filters that read the server name.
    if protocol == Protocol::MasqueH2 {
        all.push(Recipe { noize: first, masque_mtu: 0, fragment: true });
    }
    all
}

/// What to try, in order, when the profile in use gets through the handshake
/// and then carries nothing: heavier disguises, a split ClientHello for
/// HTTP/2, and smaller packets for MASQUE.
pub fn ladder(protocol: Protocol, preferred: Noize) -> Vec<Recipe> {
    let choices = protocol.noize_choices();
    let first = if choices.contains(&preferred) { preferred } else { choices[0] };
    let split = protocol == Protocol::MasqueH2;
    let narrow = match protocol {
        Protocol::MasqueH2 => NARROW_H2_MTU,
        Protocol::MasqueH3 => NARROW_H3_MTU,
        _ => 0,
    };
    let mut heavier: Vec<Noize> = choices.iter().copied().filter(|n| strength(*n) > strength(first)).collect();
    heavier.sort_by_key(|n| strength(*n));
    let mut steps = vec![Recipe::plain(first)];
    for noize in std::iter::once(first).chain(heavier) {
        if noize != first {
            steps.push(Recipe::plain(noize));
        }
        if split {
            steps.push(Recipe { noize, masque_mtu: 0, fragment: true });
        }
        if narrow > 0 {
            steps.push(Recipe { noize, masque_mtu: narrow, fragment: split });
        }
    }
    steps
}

#[derive(Default)]
pub struct Tuner {
    file: Option<PathBuf>,
    /// "protocol/noize" → (KB/s, when measured, seconds since the epoch).
    known: Mutex<HashMap<String, (u64, u64)>>,
    /// The latest try of each recipe, apart from the blended speed: (failed, when).
    /// A profile that carried last week and stalls now is stalled now.
    last: Mutex<HashMap<String, (bool, u64)>>,
}

impl Tuner {
    /// Kept in the app's data folder, so it survives restarts.
    pub fn load() -> Tuner {
        let file = settings::data_dir().ok().map(|dir| dir.join("tuning.json"));
        let known = file
            .as_ref()
            .and_then(|path| std::fs::read(path).ok())
            .and_then(|bytes| serde_json::from_slice(&bytes).ok())
            .unwrap_or_default();
        Tuner { file, known: Mutex::new(known), last: Mutex::new(HashMap::new()) }
    }

    /// Folds a measured speed in; zero records a failure, which halves a
    /// speed seen before rather than erasing it.
    pub fn record(&self, protocol: Protocol, recipe: Recipe, kbps: u64) {
        self.record_at(protocol, recipe, kbps, now());
        if let Some(path) = &self.file {
            if let Ok(text) = serde_json::to_vec(&*self.known.lock()) {
                let _ = std::fs::write(path, text);
            }
        }
    }

    fn record_at(&self, protocol: Protocol, recipe: Recipe, kbps: u64, at: u64) {
        let key = key(protocol, recipe);
        let blended = match self.read(&key, at) {
            None | Some(0) => kbps,
            Some(known) if kbps == 0 => known / 2,
            Some(known) => (known + kbps) / 2,
        };
        self.last.lock().insert(key.clone(), (kbps == 0, at));
        self.known.lock().insert(key, (blended, at));
    }

    /// Whether the latest try of `recipe` failed, within the failure memory.
    fn stalled(&self, protocol: Protocol, recipe: Recipe, at: u64) -> bool {
        self.last.lock().get(&key(protocol, recipe)).is_some_and(|(failed, when)| *failed && at.saturating_sub(*when) < FAILURE_TTL_SECS)
    }

    pub fn recipe_for(&self, protocol: Protocol, preferred: Noize) -> Recipe {
        self.recipe_at(protocol, preferred, now())
    }

    fn recipe_at(&self, protocol: Protocol, preferred: Noize, at: u64) -> Recipe {
        let tries = recipes(protocol, preferred);
        let measured: Vec<(Recipe, Option<u64>)> = tries.iter().map(|r| (*r, self.read(&key(protocol, *r), at))).collect();
        let best = measured.iter().filter_map(|(r, k)| k.map(|k| (*r, k))).max_by_key(|(_, k)| *k);
        if let Some((recipe, _)) = best.filter(|(_, k)| *k >= GOOD_KBPS) {
            return recipe;
        }
        // Lighter obfuscation is only worth a look once the protocol is known
        // to get through here; before that it is the likeliest to be blocked.
        let works = best.is_some_and(|(_, k)| k > 0);
        // Nothing has carried yet on this network, or the profile in use just
        // stalled: the disguise steps up one level after each failure, never
        // down, and stays on the first level whose latest try got through.
        let ladder = ladder(protocol, preferred);
        if !works || self.stalled(protocol, ladder[0], at) {
            return ladder
                .iter()
                .find(|r| !self.stalled(protocol, **r, at) && self.read(&key(protocol, **r), at) != Some(0))
                .copied()
                .unwrap_or(ladder[0]);
        }
        measured
            .iter()
            .filter(|(r, _)| works || r.noize == tries[0].noize)
            .find(|(_, k)| k.is_none())
            .map(|(r, _)| *r)
            .or(best.filter(|_| works).map(|(r, _)| r))
            .unwrap_or(tries[0])
    }

    /// The best speed measured for `protocol`, any profile; None when never measured.
    pub fn measured(&self, protocol: Protocol) -> Option<u64> {
        let at = now();
        every_recipe(protocol).into_iter().filter_map(|r| self.read(&key(protocol, r), at)).max()
    }

    /// What Automatic expects of `protocol`: its measured best, or a prior.
    pub fn expected(&self, protocol: Protocol) -> u64 {
        self.expected_at(protocol, now())
    }

    fn expected_at(&self, protocol: Protocol, at: u64) -> u64 {
        every_recipe(protocol)
            .into_iter()
            .filter_map(|r| self.read(&key(protocol, r), at))
            .max()
            .unwrap_or(if protocol == Protocol::WireGuard { UNMEASURED_WARM_KBPS } else { UNMEASURED_KBPS })
    }

    fn read(&self, key: &str, at: u64) -> Option<u64> {
        let (kbps, when) = *self.known.lock().get(key)?;
        let ttl = if kbps == 0 { FAILURE_TTL_SECS } else { TTL_SECS };
        (at.saturating_sub(when) < ttl).then_some(kbps)
    }
}

/// Everything the tuner may have measured for `protocol`.
fn every_recipe(protocol: Protocol) -> Vec<Recipe> {
    let mut all: Vec<Recipe> = protocol.noize_choices().iter().flat_map(|n| recipes(protocol, *n).into_iter().chain(ladder(protocol, *n))).collect();
    all.dedup();
    all
}

/// Kept per network: what gets through on one Wi-Fi is blocked on another.
fn key(protocol: Protocol, recipe: Recipe) -> String {
    format!("{}|{}/{}", crate::net::netwatch::network_id(), protocol.name(), recipe.id())
}

fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn plain(noize: Noize) -> Recipe {
        Recipe::plain(noize)
    }

    #[test]
    fn a_slow_masque_profile_makes_way_for_a_lighter_one() {
        let tuner = Tuner::default();
        let p = Protocol::MasqueH3;
        assert_eq!(tuner.recipe_at(p, Noize::Firewall, 10), plain(Noize::Firewall));
        tuner.record_at(p, plain(Noize::Firewall), 300, 10);
        assert_eq!(tuner.recipe_at(p, Noize::Firewall, 10), plain(Noize::Off));
        tuner.record_at(p, plain(Noize::Off), 0, 10);
        assert_eq!(tuner.recipe_at(p, Noize::Firewall, 10), plain(Noize::Light));
        tuner.record_at(p, plain(Noize::Light), 900, 10);
        tuner.record_at(p, Recipe { noize: Noize::Firewall, masque_mtu: WIDE_H3_MTU, fragment: false }, 200, 10);
        assert_eq!(tuner.recipe_at(p, Noize::Firewall, 10), plain(Noize::Light));
        assert_eq!(tuner.expected_at(p, 10), 900);
    }

    #[test]
    fn a_stalled_wireguard_steps_up_its_disguise_and_keeps_what_worked() {
        let tuner = Tuner::default();
        let p = Protocol::WireGuard;
        assert_eq!(tuner.recipe_at(p, Noize::Amnezia, 10), plain(Noize::Amnezia));
        tuner.record_at(p, plain(Noize::Amnezia), 0, 10);
        assert_eq!(tuner.recipe_at(p, Noize::Amnezia, 10), plain(Noize::Balanced));
        tuner.record_at(p, plain(Noize::Balanced), 0, 10);
        assert_eq!(tuner.recipe_at(p, Noize::Amnezia, 10), plain(Noize::Aggressive));
        tuner.record_at(p, plain(Noize::Aggressive), 600, 10);
        assert_eq!(tuner.recipe_at(p, Noize::Amnezia, 10), plain(Noize::Aggressive));
    }

    #[test]
    fn a_stalled_http2_tries_a_split_hello_heavier_disguise_and_smaller_packets() {
        let steps = ladder(Protocol::MasqueH2, Noize::Firewall);
        assert_eq!(steps[0], plain(Noize::Firewall));
        assert_eq!(steps[1], Recipe { noize: Noize::Firewall, masque_mtu: 0, fragment: true });
        assert_eq!(steps[2], Recipe { noize: Noize::Firewall, masque_mtu: NARROW_H2_MTU, fragment: true });
        assert_eq!(steps[3], plain(Noize::Gfw));
        assert!(steps.iter().all(|r| strength(r.noize) >= strength(Noize::Firewall)));
    }

    #[test]
    fn a_profile_that_carried_before_still_steps_up_once_it_stalls() {
        let tuner = Tuner::default();
        let p = Protocol::WireGuard;
        tuner.record_at(p, plain(Noize::Amnezia), 900, 10);
        tuner.record_at(p, plain(Noize::Amnezia), 0, 20);
        assert_eq!(tuner.recipe_at(p, Noize::Amnezia, 20), plain(Noize::Balanced));
        tuner.record_at(p, plain(Noize::Balanced), 700, 30);
        assert_eq!(tuner.recipe_at(p, Noize::Amnezia, 30), plain(Noize::Balanced));
    }

    #[test]
    fn wireguard_keeps_its_disguise() {
        let tuner = Tuner::default();
        tuner.record_at(Protocol::WireGuard, plain(Noize::Amnezia), 300, 10);
        assert_eq!(tuner.recipe_at(Protocol::WireGuard, Noize::Amnezia, 10), plain(Noize::Amnezia));
    }

    #[test]
    fn a_blocked_default_does_not_try_lighter_profiles() {
        let tuner = Tuner::default();
        tuner.record_at(Protocol::MasqueH2, plain(Noize::Firewall), 0, 10);
        let split = Recipe { noize: Noize::Firewall, masque_mtu: 0, fragment: true };
        assert_eq!(tuner.recipe_at(Protocol::MasqueH2, Noize::Firewall, 10), split);
        tuner.record_at(Protocol::MasqueH2, split, 0, 10);
        let narrow = Recipe { noize: Noize::Firewall, masque_mtu: NARROW_H2_MTU, fragment: true };
        assert_eq!(tuner.recipe_at(Protocol::MasqueH2, Noize::Firewall, 10), narrow);
    }

    #[test]
    fn http3_also_measures_a_wider_packet() {
        let tuner = Tuner::default();
        for noize in [Noize::Firewall, Noize::Off, Noize::Light] {
            tuner.record_at(Protocol::MasqueH3, plain(noize), 400, 10);
        }
        let wide = Recipe { noize: Noize::Firewall, masque_mtu: WIDE_H3_MTU, fragment: false };
        assert_eq!(tuner.recipe_at(Protocol::MasqueH3, Noize::Firewall, 10), wide);
        tuner.record_at(Protocol::MasqueH3, wide, 1_200, 10);
        assert_eq!(tuner.expected_at(Protocol::MasqueH3, 10), 1_200);
    }

    #[test]
    fn http2_also_measures_a_split_client_hello() {
        let tuner = Tuner::default();
        for noize in [Noize::Firewall, Noize::Off, Noize::Light] {
            tuner.record_at(Protocol::MasqueH2, plain(noize), 400, 10);
        }
        let split = Recipe { noize: Noize::Firewall, masque_mtu: 0, fragment: true };
        assert_eq!(tuner.recipe_at(Protocol::MasqueH2, Noize::Firewall, 10), split);
        assert_eq!(split.id(), "firewall+frag");
    }

    #[test]
    fn a_good_speed_stops_the_search_and_numbers_expire() {
        let tuner = Tuner::default();
        tuner.record_at(Protocol::MasqueH2, plain(Noize::Firewall), 2_400, 10);
        assert_eq!(tuner.recipe_at(Protocol::MasqueH2, Noize::Firewall, 10), plain(Noize::Firewall));
        tuner.record_at(Protocol::MasqueH2, plain(Noize::Firewall), 0, 10);
        assert_eq!(tuner.expected_at(Protocol::MasqueH2, 10), 1_200);
        assert_eq!(tuner.expected_at(Protocol::MasqueH2, 10 + TTL_SECS), UNMEASURED_KBPS);
    }
}
