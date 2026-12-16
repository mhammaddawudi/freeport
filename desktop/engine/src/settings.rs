//! What the person chose, kept in the app data folder (`~/Library/Application Support/Freeport` on macOS, `%APPDATA%\Freeport` on Windows).

use std::fs;
use std::path::PathBuf;

use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};

use crate::model::{IpVersion, Noize, Protocol, ScanMode};

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    pub protocol: Protocol,
    /// What Home's button connects with. `protocol` is what the engine runs;
    /// the V2Ray tab sets it to its own while it holds the connection, and
    /// Home's choice waits here untouched.
    pub home_protocol: Protocol,
    pub scan_mode: ScanMode,
    pub noize: Noize,
    pub ip_version: IpVersion,
    /// The SOCKS5 port apps are pointed at. It stays the same whatever runs
    /// behind it, so a reconnect never breaks a configured app.
    pub socks_port: u16,
    /// The HTTP proxy port, for the system proxy and `HTTPS_PROXY`.
    pub http_port: u16,
    pub region_unlock: bool,
    /// Two-letter country for the region-unlock exit; empty lets Psiphon pick.
    pub exit_country: String,
    /// Point the system proxy at Freeport while connected.
    pub system_proxy: bool,
    pub fetch_ech: bool,
    pub keepalive_secs: u16,
    pub fragment: bool,
    pub pinned_peer: String,
    /// Let measured speeds choose the obfuscation profile.
    #[serde(default = "yes")]
    pub auto_tune: bool,
    /// MASQUE packet size the tuner is trying; 0 keeps the core's own. Not saved.
    #[serde(skip)]
    pub masque_mtu: u16,
    /// Whether the core may reach the exit country by itself (see
    /// engine::native_exit). Not saved: a session turns it off once that
    /// failed, and Psiphon carries the exit instead.
    #[serde(skip, default = "yes")]
    pub native_exit: bool,
    /// Send traffic through a TUN interface, for programs that ignore proxies.
    #[serde(default)]
    pub tun: bool,
    /// In TUN mode, only the apps in `proxied_apps`.
    #[serde(default)]
    pub tun_per_app: bool,
    /// Offer the proxies to devices on the same Wi-Fi.
    #[serde(default)]
    pub lan_share: bool,
    /// Apps Freeport opens through its proxy, leaving the rest of the system alone.
    #[serde(default)]
    pub proxied_apps: Vec<String>,
    /// The per-app list steers the proxy: those apps open pointed at
    /// Freeport, or, with `per_app_except`, away from it.
    #[serde(default = "yes")]
    pub proxy_per_app: bool,
    /// The per-app list names the apps to leave out, not the ones to send.
    #[serde(default)]
    pub per_app_except: bool,
    /// Open those apps as soon as a session comes up.
    #[serde(default)]
    pub open_apps_on_connect: bool,
    /// Which one-off upgrades of saved choices have run; 0 in older files.
    #[serde(default)]
    pub revision: u32,
}

fn yes() -> bool {
    true
}

/// Bump with each upgrade in [`Settings::upgrade`].
const REVISION: u32 = 1;

impl Default for Settings {
    fn default() -> Self {
        Self {
            protocol: Protocol::Auto,
            home_protocol: Protocol::Auto,
            scan_mode: ScanMode::Smart,
            noize: Noize::Firewall,
            ip_version: IpVersion::V4,
            socks_port: 1819,
            http_port: 1820,
            region_unlock: true,
            exit_country: String::new(),
            system_proxy: false,
            fetch_ech: true,
            keepalive_secs: 5,
            fragment: false,
            pinned_peer: String::new(),
            auto_tune: true,
            masque_mtu: 0,
            native_exit: true,
            tun: false,
            tun_per_app: false,
            lan_share: false,
            proxied_apps: Vec::new(),
            proxy_per_app: true,
            per_app_except: false,
            open_apps_on_connect: false,
            revision: REVISION,
        }
    }
}

impl Settings {
    /// The chosen obfuscation, or the protocol's own when the choice belongs
    /// to the other transport's vocabulary.
    pub fn effective_noize(&self) -> Noize {
        match self.protocol.noize_choices().contains(&self.noize) {
            true => self.noize,
            false => self.protocol.default_noize(),
        }
    }

    pub fn with_protocol(&self, protocol: Protocol) -> Settings {
        Settings { protocol, ..self.clone() }
    }

    pub fn load() -> Settings {
        let Ok(path) = settings_file() else {
            return Settings::default();
        };
        let saved: Option<Settings> = fs::read_to_string(&path).ok().and_then(|text| serde_json::from_str(&text).ok());
        match saved {
            Some(settings) if settings.revision < REVISION => {
                let upgraded = settings.upgrade().automatic();
                let _ = upgraded.save();
                upgraded
            }
            Some(settings) => settings.automatic(),
            None => Settings::default(),
        }
    }

    /// Everything but where traffic goes is Freeport's to choose: the scan,
    /// and the obfuscation, packet size and ClientHello split the tuner
    /// learns from measured speed. Older saves and the window cannot pin them.
    pub fn automatic(self) -> Settings {
        Settings { scan_mode: Settings::default().scan_mode, ..self }
    }

    /// Brings choices saved by an older build up to date.
    fn upgrade(self) -> Settings {
        // 1: Balanced became the scan everyone starts on.
        Settings { scan_mode: ScanMode::Balanced, revision: REVISION, ..self }
    }

    pub fn save(&self) -> Result<()> {
        let path = settings_file()?;
        let text = serde_json::to_string_pretty(self).context("could not encode the settings")?;
        fs::write(&path, text).with_context(|| format!("could not write {}", path.display()))
    }
}

/// The app data folder, created on first use.
pub fn data_dir() -> Result<PathBuf> {
    let base = dirs::data_dir().context("this system has no application support folder")?;
    let dir = base.join("Freeport");
    fs::create_dir_all(&dir).with_context(|| format!("could not create {}", dir.display()))?;
    Ok(dir)
}

pub fn sub_dir(name: &str) -> Result<PathBuf> {
    let dir = data_dir()?.join(name);
    fs::create_dir_all(&dir).with_context(|| format!("could not create {}", dir.display()))?;
    Ok(dir)
}

fn settings_file() -> Result<PathBuf> {
    Ok(data_dir()?.join("settings.json"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn noize_from_the_other_vocabulary_falls_back() {
        let settings = Settings { protocol: Protocol::WireGuard, noize: Noize::Gfw, ..Settings::default() };
        assert_eq!(settings.effective_noize(), Noize::Amnezia);
        let masque = settings.with_protocol(Protocol::MasqueH2);
        assert_eq!(masque.effective_noize(), Noize::Gfw);
    }

    #[test]
    fn older_settings_move_to_the_balanced_scan_once() {
        let old: Settings = serde_json::from_str(r#"{"scan_mode":"turbo"}"#).unwrap();
        assert_eq!(old.revision, 0);
        let upgraded = old.upgrade();
        assert_eq!(upgraded.scan_mode, ScanMode::Balanced);
        assert_eq!(upgraded.revision, REVISION);
        let chosen: Settings = serde_json::from_str(r#"{"scan_mode":"turbo","revision":1}"#).unwrap();
        assert_eq!(chosen.scan_mode, ScanMode::Turbo);
    }

    #[test]
    fn only_the_scan_is_forced() {
        let chosen: Settings = serde_json::from_str(
            r#"{"scan_mode":"ironclad","noize":"gfw","fragment":true,"pinned_peer":"1.2.3.4:5","auto_tune":false,"tun":true,"revision":1}"#,
        )
        .unwrap();
        let auto = chosen.automatic();
        assert_eq!(auto.scan_mode, ScanMode::Smart);
        assert!(!auto.auto_tune && auto.fragment && auto.pinned_peer == "1.2.3.4:5");
        assert!(auto.tun);
        assert!(Settings::default().auto_tune, "a fresh install starts automatic");
    }

    #[test]
    fn missing_fields_take_their_defaults() {
        let settings: Settings = serde_json::from_str(r#"{"protocol":"wire-guard"}"#).unwrap();
        assert_eq!(settings.protocol, Protocol::WireGuard);
        assert_eq!(settings.socks_port, 1819);
        assert!(settings.region_unlock);
        assert!(settings.proxy_per_app);
        assert!(!settings.per_app_except);
    }
}
