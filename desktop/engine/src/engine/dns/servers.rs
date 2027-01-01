//! The DNS tab's servers: the public list Freeport ships with, replaced by the
//! newest copy whenever a session is up, and those the person added.

use std::fs;
use std::path::PathBuf;
use std::time::Duration;

use parking_lot::Mutex;
use serde::{Deserialize, Serialize};

use crate::settings;

const SHIPPED: &str = include_str!("../../../../../dns/shared/dns-servers.txt");
const SOURCES: [&str; 2] = [
    "https://raw.githubusercontent.com/mhammaddawudi/freeport/main/dns/shared/dns-servers.txt",
    "https://cdn.jsdelivr.net/gh/mhammaddawudi/freeport@main/dns/shared/dns-servers.txt",
];
const FETCH_LIMIT: Duration = Duration::from_secs(20);
const MAX_LIST_BYTES: usize = 64 * 1024;
const MAX_PUBLIC: usize = 40;
const MAX_ZONE: usize = 200;
const MAX_NAME: usize = 60;
const KEY_BYTES: usize = 32;

/// A server that carries connections inside DNS: the zone it answers for, and
/// the key that proves an answer is its own.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Server {
    pub zone: String,
    pub key: String,
    pub name: String,
}

impl Server {
    /// The one-line form the list file and the client share.
    pub fn line(&self) -> String {
        format!("{} {} {}", self.zone, self.key, self.name)
    }
}

/// Every server in `text`: soar:// links anywhere in it, and lines of "domain key name".
pub fn parse_all(text: &str) -> Vec<Server> {
    let linked = text.split(|c: char| c.is_whitespace() || matches!(c, '"' | '<' | '>')).filter_map(from_link);
    let written = text.lines().filter(|line| !line.trim_start().starts_with('#') && !line.contains("://")).filter_map(from_line);
    distinct(linked.chain(written))
}

fn distinct(servers: impl Iterator<Item = Server>) -> Vec<Server> {
    let mut seen = std::collections::HashSet::new();
    servers.filter(|server| seen.insert(server.zone.clone())).collect()
}

fn from_line(line: &str) -> Option<Server> {
    let mut parts = line.split_whitespace();
    let (zone, key) = (parts.next()?, parts.next()?);
    server(zone, key, &parts.collect::<Vec<_>>().join(" "))
}

fn from_link(word: &str) -> Option<Server> {
    let head = word.get(..7).filter(|head| head.eq_ignore_ascii_case("soar://"))?;
    let body = word[head.len()..].split('#').next()?;
    let shared: serde_json::Value = serde_json::from_slice(&decode_base64(body)?).ok()?;
    let profile = &shared["profile"];
    let text = |value: &serde_json::Value| value.as_str().map(str::to_owned);
    server(
        &text(&profile["server"]["domain"])?,
        &text(&profile["server"]["public_key"])?,
        &text(&profile["name"]).unwrap_or_default(),
    )
}

fn server(zone: &str, key: &str, name: &str) -> Option<Server> {
    let zone = zone.trim().trim_end_matches('.').to_ascii_lowercase();
    if !is_domain(&zone) || decode_base64(key)?.len() != KEY_BYTES {
        return None;
    }
    let name: String = name.chars().filter(|c| !c.is_control()).collect::<String>().trim().chars().take(MAX_NAME).collect();
    let name = if name.is_empty() { zone.clone() } else { name };
    Some(Server { zone, key: key.trim().to_string(), name })
}

fn is_domain(zone: &str) -> bool {
    let labels: Vec<&str> = zone.split('.').collect();
    zone.len() <= MAX_ZONE
        && labels.len() >= 2
        && labels.iter().all(|label| {
            (1..=63).contains(&label.len())
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
        })
}

/// Both alphabets, padded or not: links are copied out of all sorts of apps.
fn decode_base64(text: &str) -> Option<Vec<u8>> {
    let text = text.trim().trim_end_matches('=');
    if text.len() % 4 == 1 {
        return None;
    }
    let mut out = Vec::with_capacity(text.len() * 3 / 4);
    let (mut held, mut bits) = (0u32, 0u32);
    for byte in text.bytes() {
        let value = match byte {
            b'A'..=b'Z' => byte - b'A',
            b'a'..=b'z' => byte - b'a' + 26,
            b'0'..=b'9' => byte - b'0' + 52,
            b'+' | b'-' => 62,
            b'/' | b'_' => 63,
            _ => return None,
        };
        held = held << 6 | u32::from(value);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((held >> bits) as u8);
            held &= (1 << bits) - 1;
        }
    }
    Some(out)
}

/// What the tab shows. `selected` is a server's zone, or none for the first that answers.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Listed {
    pub public: Vec<Server>,
    pub own: Vec<Server>,
    pub selected: Option<String>,
}

impl Listed {
    /// The person's own before the public ones.
    pub fn all(&self) -> Vec<Server> {
        distinct(self.own.iter().chain(&self.public).cloned())
    }

    /// The servers to connect to: the chosen one, else all of them.
    pub fn to_try(&self) -> Vec<Server> {
        let all = self.all();
        let chosen: Vec<Server> = all.iter().filter(|server| Some(&server.zone) == self.selected.as_ref()).cloned().collect();
        if chosen.is_empty() { all } else { chosen }
    }

    /// A list fetched by an older version must not hide servers this one ships.
    fn with_shipped(self) -> Listed {
        let public = distinct(self.public.into_iter().chain(parse_all(SHIPPED))).into_iter().take(MAX_PUBLIC).collect();
        Listed { public, ..self }
    }
}

pub struct Servers {
    listed: Mutex<Listed>,
    /// None keeps everything in memory, for tests.
    file: Option<PathBuf>,
}

impl Servers {
    pub fn load() -> Servers {
        let file = if cfg!(test) { None } else { settings::sub_dir("dns").ok().map(|dir| dir.join("servers.json")) };
        let saved: Listed = file
            .as_ref()
            .and_then(|path| fs::read(path).ok())
            .and_then(|raw| serde_json::from_slice(&raw).ok())
            .unwrap_or_default();
        Servers { listed: Mutex::new(saved.with_shipped()), file }
    }

    pub fn listed(&self) -> Listed {
        self.listed.lock().clone()
    }

    /// Adds every new server in `text`; answers how many there were.
    pub fn add(&self, text: &str) -> usize {
        let mut now = self.listed.lock();
        let fresh: Vec<Server> = parse_all(text).into_iter().filter(|new| now.own.iter().all(|had| had.zone != new.zone)).collect();
        let count = fresh.len();
        if count > 0 {
            let own = now.own.iter().cloned().chain(fresh).collect();
            *now = self.saved(Listed { own, ..now.clone() });
        }
        count
    }

    pub fn remove(&self, zone: &str) {
        let mut now = self.listed.lock();
        let own = now.own.iter().filter(|server| server.zone != zone).cloned().collect();
        let selected = now.selected.clone().filter(|chosen| chosen != zone);
        *now = self.saved(Listed { own, selected, ..now.clone() });
    }

    pub fn select(&self, zone: Option<String>) {
        let mut now = self.listed.lock();
        *now = self.saved(Listed { selected: zone, ..now.clone() });
    }

    /// Fetches the public list through the session on `port`. A failure keeps the list there is.
    pub async fn refresh(&self, port: u16) {
        for url in SOURCES {
            let Some(public) = fetch(url, port).await.filter(|found| !found.is_empty()) else { continue };
            let public: Vec<Server> = public.into_iter().take(MAX_PUBLIC).collect();
            let mut now = self.listed.lock();
            if now.public != public {
                log::info!(target: "freeport", "[*] dns: the public list has {} servers", public.len());
                *now = self.saved(Listed { public, ..now.clone() });
            }
            return;
        }
    }

    fn saved(&self, next: Listed) -> Listed {
        if let Some(path) = &self.file {
            let written = serde_json::to_vec_pretty(&next).map_err(anyhow::Error::from).and_then(|raw| Ok(fs::write(path, raw)?));
            if let Err(error) = written {
                log::warn!(target: "freeport", "[-] dns: the servers could not be saved: {error:#}");
            }
        }
        next
    }
}

async fn fetch(url: &str, port: u16) -> Option<Vec<Server>> {
    let client = super::super::board::client(Some(port), FETCH_LIMIT).ok()?;
    let body = client.get(url).send().await.ok()?.error_for_status().ok()?.bytes().await.ok()?;
    (body.len() <= MAX_LIST_BYTES).then(|| parse_all(&String::from_utf8_lossy(&body)))
}

#[cfg(test)]
mod tests {
    use super::*;

    const KEY: &str = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
    // {"profile":{"name":"Mine","server":{"domain":"T.Example.com","public_key":"<KEY>"}}}
    const LINK: &str = "soar://eyJwcm9maWxlIjp7Im5hbWUiOiJNaW5lIiwic2VydmVyIjp7ImRvbWFpbiI6IlQuRXhhbXBsZS5jb20iLCJwdWJsaWNfa2V5IjoiQUFFQ0F3UUZCZ2NJQ1FvTERBME9EeEFSRWhNVUZSWVhHQmthR3h3ZEhoOD0ifX19";

    #[test]
    fn the_shipped_list_is_readable() {
        assert!(!parse_all(SHIPPED).is_empty());
    }

    #[test]
    fn reads_links_and_lines_and_drops_what_is_damaged() {
        let text = format!("# note\nhello {LINK} there\nb.example.org {KEY} Second one\nb.example.org {KEY} Again\nbad {KEY}\nc.example.org AAAA short\nsoar://%%%");
        let found = parse_all(&text);
        let names: Vec<_> = found.iter().map(|server| (server.zone.as_str(), server.name.as_str())).collect();
        assert_eq!(names, [("t.example.com", "Mine"), ("b.example.org", "Second one")]);
    }

    #[test]
    fn both_base64_alphabets_read_the_same() {
        assert_eq!(decode_base64("-_-_"), decode_base64("+/+/"));
        assert_eq!(decode_base64("aGk="), Some(b"hi".to_vec()));
        assert_eq!(decode_base64("a"), None);
    }

    #[test]
    fn adding_choosing_and_removing() {
        let servers = Servers::load();
        let shipped = servers.listed().public.len();
        assert_eq!(servers.add(LINK), 1);
        assert_eq!(servers.add(LINK), 0);
        assert_eq!(servers.listed().to_try().len(), shipped + 1);
        assert_eq!(servers.listed().to_try()[0].name, "Mine");
        servers.select(Some("t.example.com".into()));
        assert_eq!(servers.listed().to_try().len(), 1);
        servers.remove("t.example.com");
        assert_eq!(servers.listed().selected, None);
        assert_eq!(servers.listed().to_try().len(), shipped);
    }
}
