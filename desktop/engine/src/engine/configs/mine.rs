//! The person's own V2Ray configs: subscriptions they added, links they
//! pasted or scanned, the last test of each, and which one they chose. Kept
//! in one JSON file. As a protocol, the chosen config carries the session
//! through Xray, and when it does not answer the next quickest takes over,
//! so a dead server in a subscription never leaves the computer offline.

use std::collections::HashSet;
use std::fs;
use std::path::PathBuf;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use anyhow::{bail, Context, Result};
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};

use super::link::{self, ShareLink};
use super::names;
use super::tester::{self, Healthy};
use super::xray::{self, Route, Running};

pub const MANUAL: &str = "manual";
/// A config whose last test got no answer.
pub const FAILED: i64 = -1;
const DEFAULT_INTERVAL_HOURS: u32 = 12;
const MAX_TRIES: usize = 8;
const TEST_BATCH: usize = 40;
const SPEED_TESTED: usize = 10;
const SPEED_WINDOW: Duration = Duration::from_millis(2_500);
const FETCH_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_BODY: usize = 4 * 1024 * 1024;
/// Providers answer an unknown client with a web page instead of the list.
const USER_AGENT: &str = "v2rayNG/1.10.5";

/// What a provider says is left on a subscription, from `subscription-userinfo`.
#[derive(Debug, Clone, Copy, Default, PartialEq, Serialize, Deserialize)]
pub struct Usage {
    pub up: u64,
    pub down: u64,
    pub total: u64,
    /// Seconds since the epoch; 0 when it does not expire.
    pub expire: u64,
}

impl Usage {
    /// `upload=1; download=2; total=3; expire=4`, any order, any part missing.
    pub fn parse(header: &str) -> Option<Usage> {
        let mut usage = Usage::default();
        let mut any = false;
        for pair in header.split(';') {
            let Some((key, value)) = pair.split_once('=') else { continue };
            let Ok(value) = value.trim().parse::<f64>() else { continue };
            let value = value.max(0.0) as u64;
            match key.trim().to_lowercase().as_str() {
                "upload" => usage.up = value,
                "download" => usage.down = value,
                "total" => usage.total = value,
                "expire" => usage.expire = value,
                _ => continue,
            }
            any = true;
        }
        any.then_some(usage)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Subscription {
    pub id: String,
    pub name: String,
    pub url: String,
    #[serde(default = "yes")]
    pub auto_update: bool,
    #[serde(default = "default_interval")]
    pub interval_hours: u32,
    /// Seconds since the epoch.
    #[serde(default)]
    pub updated_at: u64,
    #[serde(default)]
    pub usage: Option<Usage>,
    #[serde(default)]
    pub error: Option<String>,
}

fn yes() -> bool {
    true
}

fn default_interval() -> u32 {
    DEFAULT_INTERVAL_HOURS
}

impl Subscription {
    fn is_due(&self, now: u64) -> bool {
        self.auto_update && now.saturating_sub(self.updated_at) >= u64::from(self.interval_hours) * 3600
    }
}

/// One config: its share link, where it came from, and the last test.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UserConfig {
    pub raw: String,
    pub name: String,
    /// A subscription's id, or [`MANUAL`].
    pub source: String,
    /// Null before any test, [`FAILED`] when it did not answer.
    #[serde(default)]
    pub delay_ms: Option<i64>,
    #[serde(default)]
    pub kbps: Option<u64>,
    #[serde(default)]
    pub tested_at: u64,
}

impl UserConfig {
    fn of(link: &ShareLink, source: &str) -> UserConfig {
        UserConfig { raw: link.raw.clone(), name: names::label_of(link), source: source.to_string(), delay_ms: None, kbps: None, tested_at: 0 }
    }

    pub fn link(&self) -> Option<ShareLink> {
        link::parse(&self.raw)
    }

    pub fn key(&self) -> String {
        self.link().map(|l| l.key()).unwrap_or_else(|| self.raw.clone())
    }

    fn works(&self) -> bool {
        self.delay_ms.is_some_and(|d| d >= 0)
    }

    fn failed(&self) -> bool {
        self.delay_ms == Some(FAILED)
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct Saved {
    #[serde(default)]
    subscriptions: Vec<Subscription>,
    #[serde(default)]
    configs: Vec<UserConfig>,
    /// The chosen config's key; none lets the fastest tested one carry the session.
    #[serde(default)]
    selected: Option<String>,
}

/// What the V2Ray tab shows.
#[derive(Debug, Clone, Serialize)]
pub struct View {
    pub subscriptions: Vec<Subscription>,
    pub configs: Vec<ConfigView>,
    pub selected: Option<String>,
    pub updating: Vec<String>,
    pub testing: Vec<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct ConfigView {
    pub key: String,
    pub raw: String,
    pub name: String,
    pub source: String,
    pub delay_ms: Option<i64>,
    pub kbps: Option<u64>,
    /// Two-letter country its name points to, for a flag; empty when none.
    pub country: String,
}

/// What adding some text did.
#[derive(Debug, Clone, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum Added {
    Subscription { name: String, count: usize },
    Configs { count: usize },
    Nothing,
    Failed { reason: String },
}

#[derive(Default)]
pub struct Mine {
    saved: Mutex<Saved>,
    updating: Mutex<HashSet<String>>,
    testing: Mutex<HashSet<String>>,
    /// One test at a time: each runs its own Xray on the test ports.
    test_lock: tokio::sync::Mutex<()>,
    running: Mutex<Option<Running>>,
    /// The config carrying the session, by name.
    active: Mutex<Option<String>>,
}

fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

fn file() -> Result<PathBuf> {
    Ok(crate::settings::sub_dir("mine")?.join("subscriptions.json"))
}

impl Mine {
    pub fn load() -> Mine {
        let saved = file()
            .ok()
            .and_then(|path| fs::read_to_string(path).ok())
            .and_then(|text| serde_json::from_str::<Saved>(&text).ok())
            .unwrap_or_default();
        Mine { saved: Mutex::new(saved), ..Mine::default() }
    }

    fn save(&self) {
        let Ok(path) = file() else { return };
        let Ok(text) = serde_json::to_string(&*self.saved.lock()) else { return };
        let temp = path.with_extension("json.tmp");
        if fs::write(&temp, text).is_ok() && fs::rename(&temp, &path).is_err() {
            let _ = fs::remove_file(&temp);
        }
    }

    fn change(&self, edit: impl FnOnce(&mut Saved)) {
        edit(&mut self.saved.lock());
        self.save();
    }

    pub fn view(&self) -> View {
        let saved = self.saved.lock().clone();
        let mut updating: Vec<String> = self.updating.lock().iter().cloned().collect();
        updating.sort();
        let mut testing: Vec<String> = self.testing.lock().iter().cloned().collect();
        testing.sort();
        View {
            configs: saved
                .configs
                .iter()
                .map(|c| ConfigView {
                    key: c.key(),
                    raw: c.raw.clone(),
                    name: c.name.clone(),
                    source: c.source.clone(),
                    delay_ms: c.delay_ms,
                    kbps: c.kbps,
                    country: names::country_of(&c.name),
                })
                .collect(),
            subscriptions: saved.subscriptions,
            selected: saved.selected,
            updating,
            testing,
        }
    }

    pub fn is_empty(&self) -> bool {
        self.saved.lock().configs.is_empty()
    }

    /// Adds whatever `text` holds: a subscription address, or one or many
    /// share links (plain lines or a base64 block). `via` is a local SOCKS
    /// port to fetch through when the bare line is filtered.
    pub async fn add(&self, text: &str, via: Option<u16>) -> Added {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return Added::Nothing;
        }
        if is_subscription_url(trimmed) {
            return self.add_subscription(trimmed, via).await;
        }
        let links = link::parse_all(trimmed);
        if links.is_empty() {
            return Added::Nothing;
        }
        let before = self.saved.lock().configs.len();
        let fresh: Vec<UserConfig> = links.iter().map(|l| UserConfig::of(l, MANUAL)).collect();
        self.change(|saved| merge(&mut saved.configs, fresh));
        Added::Configs { count: self.saved.lock().configs.len() - before }
    }

    async fn add_subscription(&self, url: &str, via: Option<u16>) -> Added {
        let existing = self.saved.lock().subscriptions.iter().find(|s| s.url == url).cloned();
        if let Some(existing) = existing {
            self.update(&existing.id, via).await;
            let count = self.count_of(&existing.id);
            return Added::Subscription { name: existing.name, count };
        }
        let id = format!("{:08x}", rand_id());
        let placeholder = Subscription {
            id: id.clone(),
            name: host_of(url),
            url: url.to_string(),
            auto_update: true,
            interval_hours: DEFAULT_INTERVAL_HOURS,
            updated_at: 0,
            usage: None,
            error: None,
        };
        self.change(|saved| saved.subscriptions.push(placeholder));
        let error = self.update(&id, via).await;
        let name = self.saved.lock().subscriptions.iter().find(|s| s.id == id).map(|s| s.name.clone()).unwrap_or_default();
        let count = self.count_of(&id);
        match error {
            Some(reason) if count == 0 => Added::Failed { reason },
            _ => Added::Subscription { name, count },
        }
    }

    fn count_of(&self, id: &str) -> usize {
        self.saved.lock().configs.iter().filter(|c| c.source == id).count()
    }

    /// Fetches one subscription again; None when it worked, else why not.
    pub async fn update(&self, id: &str, via: Option<u16>) -> Option<String> {
        let sub = self.saved.lock().subscriptions.iter().find(|s| s.id == id).cloned()?;
        self.updating.lock().insert(id.to_string());
        let result = fetch(&sub.url, via).await;
        self.updating.lock().remove(id);
        match result {
            Ok(fetched) => {
                log::info!(target: "freeport", "[+] subscription {}: {} configs", sub.name, fetched.links.len());
                let fresh: Vec<UserConfig> = fetched.links.iter().map(|l| UserConfig::of(l, id)).collect();
                self.change(|saved| {
                    let kept: Vec<UserConfig> = saved.configs.iter().filter(|c| c.source == id).cloned().collect();
                    saved.configs.retain(|c| c.source != id);
                    let mut seen: HashSet<String> = saved.configs.iter().map(UserConfig::key).collect();
                    for mut config in fresh {
                        let key = config.key();
                        if !seen.insert(key.clone()) {
                            continue;
                        }
                        if let Some(old) = kept.iter().find(|c| c.key() == key) {
                            config.delay_ms = old.delay_ms;
                            config.kbps = old.kbps;
                            config.tested_at = old.tested_at;
                        }
                        saved.configs.push(config);
                    }
                    if let Some(entry) = saved.subscriptions.iter_mut().find(|s| s.id == id) {
                        if let Some(title) = fetched.title {
                            entry.name = title;
                        }
                        entry.updated_at = now();
                        entry.usage = fetched.usage.or(entry.usage);
                        entry.interval_hours = fetched.interval_hours.unwrap_or(entry.interval_hours);
                        entry.error = None;
                    }
                    let keys: HashSet<String> = saved.configs.iter().map(UserConfig::key).collect();
                    saved.selected = saved.selected.take().filter(|key| keys.contains(key));
                });
                None
            }
            Err(e) => {
                let reason: String = format!("{e:#}").chars().take(120).collect();
                log::warn!(target: "freeport", "[-] subscription {} did not update: {reason}", sub.name);
                self.change(|saved| {
                    if let Some(entry) = saved.subscriptions.iter_mut().find(|s| s.id == id) {
                        entry.error = Some(reason.clone());
                    }
                });
                Some(reason)
            }
        }
    }

    /// Updates every subscription, or only those whose time has come.
    pub async fn update_all(&self, only_due: bool, via: Option<u16>) {
        let at = now();
        let ids: Vec<String> = self
            .saved
            .lock()
            .subscriptions
            .iter()
            .filter(|s| !only_due || s.is_due(at))
            .map(|s| s.id.clone())
            .collect();
        for id in ids {
            self.update(&id, via).await;
        }
    }

    pub fn remove_subscription(&self, id: &str) {
        self.change(|saved| {
            saved.subscriptions.retain(|s| s.id != id);
            saved.configs.retain(|c| c.source != id);
            let keys: HashSet<String> = saved.configs.iter().map(UserConfig::key).collect();
            saved.selected = saved.selected.take().filter(|key| keys.contains(key));
        });
    }

    pub fn set_auto_update(&self, id: &str, enabled: bool) {
        self.change(|saved| {
            if let Some(entry) = saved.subscriptions.iter_mut().find(|s| s.id == id) {
                entry.auto_update = enabled;
            }
        });
    }

    pub fn remove_config(&self, key: &str) {
        self.change(|saved| {
            saved.configs.retain(|c| c.key() != key);
            if saved.selected.as_deref() == Some(key) {
                saved.selected = None;
            }
        });
    }

    /// Removes every config that failed its last test.
    pub fn remove_failed(&self) {
        self.change(|saved| {
            saved.configs.retain(|c| !c.failed());
            let keys: HashSet<String> = saved.configs.iter().map(UserConfig::key).collect();
            saved.selected = saved.selected.take().filter(|key| keys.contains(key));
        });
    }

    /// Chooses the config that carries the session; None for the fastest.
    pub fn select(&self, key: Option<String>) {
        self.change(|saved| saved.selected = key);
    }

    /// The keys of a subscription's configs, or of every config for None.
    pub fn keys_of(&self, source: Option<&str>) -> Vec<String> {
        self.saved
            .lock()
            .configs
            .iter()
            .filter(|c| source.is_none_or(|s| c.source == s))
            .map(UserConfig::key)
            .collect()
    }

    /// Pings `keys` (every config when empty): a real request through each,
    /// many under one Xray. With `speed`, the quickest that answered also
    /// get a short download.
    pub async fn test(&self, keys: Vec<String>, speed: bool) {
        if !xray::is_available() {
            return;
        }
        let _test = self.test_lock.lock().await;
        let wanted: HashSet<String> = keys.into_iter().collect();
        let chosen: Vec<(String, ShareLink)> = self
            .saved
            .lock()
            .configs
            .iter()
            .filter(|c| wanted.is_empty() || wanted.contains(&c.key()))
            .filter_map(|c| c.link().map(|l| (l.key(), l)))
            .collect();
        if chosen.is_empty() {
            return;
        }
        self.testing.lock().extend(chosen.iter().map(|(key, _)| key.clone()));
        for batch in chosen.chunks(TEST_BATCH) {
            let links: Vec<ShareLink> = batch.iter().map(|(_, l)| l.clone()).collect();
            let healthy = tester::probe(&links).await;
            let delays: Vec<(String, i64)> = batch
                .iter()
                .map(|(key, _)| {
                    let delay = healthy.iter().find(|h| h.link.key() == *key).map_or(FAILED, |h| h.delay_ms as i64);
                    (key.clone(), delay)
                })
                .collect();
            self.record(&delays, &[]);
            let mut testing = self.testing.lock();
            batch.iter().for_each(|(key, _)| {
                testing.remove(key);
            });
        }
        if speed {
            let mut fastest: Vec<UserConfig> = self
                .saved
                .lock()
                .configs
                .iter()
                .filter(|c| c.works() && chosen.iter().any(|(key, _)| *key == c.key()))
                .cloned()
                .collect();
            fastest.sort_by_key(|c| c.delay_ms.unwrap_or(i64::MAX));
            let healthy: Vec<Healthy> = fastest
                .iter()
                .take(SPEED_TESTED)
                .filter_map(|c| c.link().map(|link| Healthy { link, delay_ms: c.delay_ms.unwrap_or(0).max(0) as u64, kbps: 0 }))
                .collect();
            self.testing.lock().extend(healthy.iter().map(|h| h.link.key()));
            let measured = tester::measure(healthy, SPEED_WINDOW, false).await;
            let speeds: Vec<(String, u64)> = measured.iter().map(|h| (h.link.key(), h.kbps)).collect();
            self.change(|saved| {
                for config in saved.configs.iter_mut() {
                    if let Some((_, kbps)) = speeds.iter().find(|(key, _)| *key == config.key()) {
                        config.kbps = Some(*kbps);
                    }
                }
            });
        }
        let mut testing = self.testing.lock();
        chosen.iter().for_each(|(key, _)| {
            testing.remove(key);
        });
    }

    /// Notes test results by key: a delay or [`FAILED`], and a speed where measured.
    fn record(&self, delays: &[(String, i64)], speeds: &[(String, u64)]) {
        let at = now();
        self.change(|saved| {
            for config in saved.configs.iter_mut() {
                let key = config.key();
                if let Some((_, delay)) = delays.iter().find(|(k, _)| *k == key) {
                    config.delay_ms = Some(*delay);
                    config.tested_at = at;
                    if *delay < 0 {
                        config.kbps = None;
                    }
                }
                if let Some((_, kbps)) = speeds.iter().find(|(k, _)| *k == key) {
                    config.kbps = Some(*kbps);
                }
            }
        });
    }

    /// The order to try configs in: the chosen one first, then those that
    /// answered, quickest first, then untested, failed last.
    fn candidates(&self) -> Vec<UserConfig> {
        let saved = self.saved.lock();
        let mut ranked = saved.configs.clone();
        ranked.sort_by_key(|c| {
            let rank = if c.works() { 0 } else if c.delay_ms.is_none() { 1 } else { 2 };
            (rank, c.delay_ms.filter(|d| *d >= 0).unwrap_or(i64::MAX))
        });
        let chosen = saved.selected.as_ref().and_then(|key| ranked.iter().position(|c| c.key() == *key));
        if let Some(index) = chosen {
            let first = ranked.remove(index);
            ranked.insert(0, first);
        }
        ranked
    }

    /// The quickest tested config's round trip.
    pub fn last_rtt_ms(&self) -> Option<u64> {
        self.saved.lock().configs.iter().filter_map(|c| c.delay_ms).filter(|d| *d >= 0).min().map(|d| d as u64)
    }

    /// Serves the chosen config on `port`, or the next quickest that answers.
    pub async fn start(&self, port: u16, within: Duration) -> Result<()> {
        self.stop().await;
        if !xray::is_available() {
            bail!("xray is not in this build");
        }
        let candidates = self.candidates();
        if candidates.is_empty() {
            bail!("no configs yet: add a subscription or a config on the V2Ray tab");
        }
        let chosen = self.saved.lock().selected.clone();
        let started = Instant::now();
        for config in candidates.into_iter().take(MAX_TRIES) {
            if started.elapsed() > within {
                break;
            }
            let Some(link) = config.link() else { continue };
            let running = match xray::start(&[Route { link: link.clone(), port }], "session", true).await {
                Ok(running) => running,
                Err(e) => {
                    log::warn!(target: "freeport", "[-] my configs: xray refused {}: {e:#}", config.name);
                    continue;
                }
            };
            let Some(delay) = tester::answers(port).await else {
                log::warn!(target: "freeport", "[-] my configs: {} did not answer", config.name);
                drop(running);
                self.record(&[(link.key(), FAILED)], &[]);
                continue;
            };
            self.record(&[(link.key(), delay as i64)], &[]);
            if chosen.as_ref().is_some_and(|key| *key != link.key()) {
                log::info!(target: "freeport", "[*] my configs: the chosen config did not answer, using {}", config.name);
            }
            log::info!(target: "freeport", "[+] my configs: {} answers in {delay}ms", config.name);
            *self.running.lock() = Some(running);
            *self.active.lock() = Some(config.name);
            return Ok(());
        }
        bail!("none of your configs answered on this network")
    }

    pub fn active(&self) -> Option<String> {
        self.active.lock().clone()
    }

    pub fn is_alive(&self) -> bool {
        self.running.lock().as_mut().is_some_and(Running::is_alive)
    }

    pub async fn stop(&self) {
        self.running.lock().take();
        self.active.lock().take();
    }
}

fn merge(existing: &mut Vec<UserConfig>, fresh: Vec<UserConfig>) {
    let mut keys: HashSet<String> = existing.iter().map(UserConfig::key).collect();
    existing.extend(fresh.into_iter().filter(|c| keys.insert(c.key())));
}

/// True for an address worth treating as a subscription.
pub fn is_subscription_url(text: &str) -> bool {
    let text = text.trim();
    (text.starts_with("https://") || text.starts_with("http://"))
        && !text.contains(char::is_whitespace)
        && reqwest::Url::parse(text).ok().and_then(|u| u.host_str().map(|h| !h.is_empty())).unwrap_or(false)
}

fn host_of(url: &str) -> String {
    reqwest::Url::parse(url)
        .ok()
        .and_then(|u| u.host_str().map(str::to_string))
        .unwrap_or_else(|| url.to_string())
        .chars()
        .take(40)
        .collect()
}

fn rand_id() -> u32 {
    let nanos = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
    (nanos as u32) ^ ((nanos >> 32) as u32).rotate_left(13) ^ std::process::id()
}

struct Fetched {
    links: Vec<ShareLink>,
    title: Option<String>,
    usage: Option<Usage>,
    interval_hours: Option<u32>,
}

/// One GET the way V2Ray clients do it: over the bare line first, then
/// through `via` (the running session) when the bare line is filtered.
async fn fetch(url: &str, via: Option<u16>) -> Result<Fetched> {
    let direct = get(url, None).await;
    let fetched = match (direct, via) {
        (Ok(fetched), _) => fetched,
        (Err(e), None) => return Err(e),
        (Err(_), Some(port)) => get(url, Some(port)).await?,
    };
    if fetched.links.is_empty() {
        bail!("no configs in the answer");
    }
    Ok(fetched)
}

async fn get(url: &str, socks: Option<u16>) -> Result<Fetched> {
    let mut builder = reqwest::Client::builder().timeout(FETCH_TIMEOUT).connect_timeout(FETCH_TIMEOUT).user_agent(USER_AGENT);
    builder = match socks {
        Some(port) => builder.proxy(reqwest::Proxy::all(format!("socks5h://127.0.0.1:{port}"))?),
        None => builder.no_proxy(),
    };
    let response = builder.build()?.get(url.trim()).header("Accept", "*/*").send().await?.error_for_status()?;
    let header = |name: &str| response.headers().get(name).and_then(|v| v.to_str().ok()).map(str::to_string);
    let title = header("profile-title").and_then(|value| decode_title(&value));
    let usage = header("subscription-userinfo").and_then(|value| Usage::parse(&value));
    let interval_hours = header("profile-update-interval").and_then(|v| v.trim().parse::<u32>().ok()).map(|h| h.clamp(1, 168));
    let bytes = response.bytes().await.context("the subscription did not finish downloading")?;
    let body = String::from_utf8_lossy(&bytes[..bytes.len().min(MAX_BODY)]).into_owned();
    Ok(Fetched { links: link::parse_all(&body), title, usage, interval_hours })
}

/// `profile-title` is plain, or `base64:` and the name encoded.
fn decode_title(value: &str) -> Option<String> {
    let value = value.trim();
    let decoded = match value.strip_prefix("base64:") {
        Some(encoded) => link::decode_base64(encoded.trim())?,
        None => value.to_string(),
    };
    let decoded: String = decoded.trim().chars().take(60).collect();
    (!decoded.is_empty()).then_some(decoded)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn usage_reads_any_order_and_missing_parts() {
        let usage = Usage::parse("download=2048; upload=1024; total=10737418240").unwrap();
        assert_eq!((usage.up, usage.down, usage.total, usage.expire), (1024, 2048, 10_737_418_240, 0));
        assert!(Usage::parse("nothing here").is_none());
    }

    #[test]
    fn subscription_urls_are_told_from_links() {
        assert!(is_subscription_url("https://example.com/sub/abc"));
        assert!(!is_subscription_url("vless://uuid@host:443"));
        assert!(!is_subscription_url("https://a.com/x https://b.com/y"));
    }

    #[test]
    fn titles_may_be_base64() {
        assert_eq!(decode_title("base64:TXkgUGxhbg==").as_deref(), Some("My Plan"));
        assert_eq!(decode_title("Plain").as_deref(), Some("Plain"));
    }

    #[test]
    fn the_chosen_config_goes_first_then_the_quickest() {
        let mine = Mine::default();
        let make = |host: &str, delay: Option<i64>| UserConfig {
            raw: format!("trojan://secret@{host}:443?security=tls#{host}"),
            name: host.into(),
            source: MANUAL.into(),
            delay_ms: delay,
            kbps: None,
            tested_at: 0,
        };
        let configs = vec![make("slow.example", Some(900)), make("dead.example", Some(FAILED)), make("new.example", None), make("quick.example", Some(120))];
        let chosen = configs[2].key();
        *mine.saved.lock() = Saved { subscriptions: vec![], configs, selected: Some(chosen) };
        let order: Vec<String> = mine.candidates().into_iter().map(|c| c.name).collect();
        assert_eq!(order, ["new.example", "quick.example", "slow.example", "dead.example"]);
    }
}
