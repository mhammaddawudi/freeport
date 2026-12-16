//! Exit countries the core reaches by itself, without Psiphon carrying the
//! traffic behind the tunnel.
//!
//! MASQUE over HTTP/3 makes its handshake through Psiphon in the chosen
//! country, then moves the QUIC connection over to this line: Cloudflare
//! keeps the country it saw at the handshake and the traffic goes direct, at
//! full speed. That needs the helper to reach the Cloudflare node this line
//! reaches; from Iran, Germany does.
//!
//! Warp in warp over MASQUE dials its WireGuard hop through a public NAT64,
//! so the exit is the NAT64's country.
//!
//! Anything else, or once one of these fails in a session, keeps the
//! Psiphon relay behind the tunnel.

use crate::model::Protocol;
use crate::settings::Settings;

const HANDOFF_COUNTRIES: &[&str] = &["DE"];
const NAT64_COUNTRIES: &[&str] = &["NL", "GB", "FI", "US"];

fn chosen<'a>(settings: &'a Settings, protocol: Protocol, countries: &[&str]) -> Option<&'a str> {
    let country = settings.exit_country.as_str();
    (settings.region_unlock && settings.native_exit && settings.protocol == protocol && countries.contains(&country))
        .then_some(country)
}

/// The country the MASQUE handshake is made from.
pub(crate) fn handoff(settings: &Settings) -> Option<&str> {
    chosen(settings, Protocol::MasqueH3, HANDOFF_COUNTRIES)
}

/// The NAT64 country warp in warp exits from; none keeps the classic double hop.
pub(crate) fn nat64(settings: &Settings) -> Option<&str> {
    chosen(settings, Protocol::Gool, NAT64_COUNTRIES)
}

/// The core exits in the chosen country itself, so no relay goes behind it.
pub(crate) fn covers(settings: &Settings) -> bool {
    handoff(settings).is_some() || nat64(settings).is_some()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn unlocked(protocol: Protocol, country: &str) -> Settings {
        Settings { protocol, region_unlock: true, exit_country: country.into(), ..Settings::default() }
    }

    #[test]
    fn masque_over_h3_hands_off_from_germany_only() {
        assert_eq!(handoff(&unlocked(Protocol::MasqueH3, "DE")), Some("DE"));
        assert_eq!(handoff(&unlocked(Protocol::MasqueH3, "FR")), None);
        assert_eq!(handoff(&unlocked(Protocol::MasqueH2, "DE")), None);
        assert_eq!(handoff(&Settings { region_unlock: false, ..unlocked(Protocol::MasqueH3, "DE") }), None);
    }

    #[test]
    fn warp_in_warp_exits_through_a_nat64_country() {
        assert_eq!(nat64(&unlocked(Protocol::Gool, "GB")), Some("GB"));
        assert_eq!(nat64(&unlocked(Protocol::Gool, "DE")), None);
        assert!(covers(&unlocked(Protocol::Gool, "US")));
    }

    #[test]
    fn a_failure_hands_the_exit_back_to_psiphon() {
        let settings = Settings { native_exit: false, ..unlocked(Protocol::Gool, "NL") };
        assert!(!covers(&settings));
    }
}
