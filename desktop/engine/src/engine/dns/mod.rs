//! Connections carried inside DNS questions, for when the internet is cut and
//! resolvers inside the country still pass questions on.
//!
//! The client is Freeport's own (`dns/`), over Lantern's Soar: it looks for
//! resolvers that carry it, races the servers and serves SOCKS5. It runs as a
//! child process and ends when its input closes.

pub mod servers;

use std::fs;
use std::path::PathBuf;
use std::process::Stdio;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use anyhow::{anyhow, bail, Context, Result};
use parking_lot::Mutex;
use serde::Serialize;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader, Lines};
use tokio::process::{Child, ChildStdin, ChildStdout, Command};
use tokio::sync::oneshot;

use crate::settings;
use servers::{Server, Servers};

static CLIENT: &[u8] = include_bytes!(env!("FREEPORT_DNS"));
const EXT: &str = if cfg!(windows) { ".exe" } else { "" };
/// Most people who need this are in Iran; the client carries that country's resolvers.
const COUNTRY: &str = "ir";

pub fn is_available() -> bool {
    !CLIENT.is_empty()
}

/// How far a scan of the resolvers is, or how the last one ended.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub struct Scan {
    pub done: u32,
    pub total: u32,
    pub found: u32,
    pub running: bool,
    /// It ended without a result.
    pub failed: bool,
}

struct Running {
    child: Child,
    /// Kept open for as long as the client should run.
    _input: ChildStdin,
}

pub struct Dns {
    pub servers: Servers,
    running: Mutex<Option<Running>>,
    /// The server in use.
    active: Arc<Mutex<Option<String>>>,
    scan: Mutex<Option<Scan>>,
    /// Counts scans, so one that was stopped never reports over a later one.
    scan_turn: AtomicU64,
}

impl Default for Dns {
    fn default() -> Self {
        Dns {
            servers: Servers::load(),
            running: Mutex::default(),
            active: Arc::default(),
            scan: Mutex::default(),
            scan_turn: AtomicU64::new(0),
        }
    }
}

impl Dns {
    /// Starts the client serving SOCKS5 on `port` and waits until a server carries real data.
    pub async fn start(&self, port: u16, within: Duration) -> Result<()> {
        self.stop().await;
        let to_try = self.servers.listed().to_try();
        log::info!(target: "freeport", "[*] dns: looking for a way through {} servers", to_try.len());
        let (running, lines) = launch(&to_try, port, false).await?;
        *self.running.lock() = Some(running);
        let (ready, came_up) = oneshot::channel();
        tokio::spawn(follow(lines, ready, self.active.clone()));

        let failed = match tokio::time::timeout(within, came_up).await {
            Ok(Ok(Ok(()))) => return Ok(()),
            Ok(Ok(Err(reason))) => anyhow!(reason),
            Ok(Err(_)) => anyhow!("the dns client ended"),
            Err(_) => anyhow!("nothing answered within {}s", within.as_secs()),
        };
        self.stop().await;
        Err(failed)
    }

    pub async fn stop(&self) {
        let running = self.running.lock().take();
        *self.active.lock() = None;
        if let Some(Running { mut child, _input }) = running {
            drop(_input);
            if tokio::time::timeout(Duration::from_secs(1), child.wait()).await.is_err() {
                let _ = child.start_kill();
                let _ = tokio::time::timeout(Duration::from_secs(1), child.wait()).await;
            }
        }
    }

    pub fn is_alive(&self) -> bool {
        self.running.lock().as_mut().is_some_and(|running| matches!(running.child.try_wait(), Ok(None)))
    }

    pub fn active(&self) -> Option<String> {
        self.active.lock().clone()
    }

    /// The running scan, or the last one's result; none before the first.
    pub fn last_scan(&self) -> Option<Scan> {
        *self.scan.lock()
    }

    /// Goes through every resolver there is and keeps those that carry the
    /// tunnel on this network; the next connection starts with them.
    pub async fn scan(&self) {
        let turn = self.scan_turn.fetch_add(1, Ordering::SeqCst) + 1;
        let report = |scan: Scan| {
            let mut last = self.scan.lock();
            if self.scan_turn.load(Ordering::SeqCst) == turn {
                *last = Some(scan);
            }
        };
        let start = Scan { done: 0, total: 0, found: 0, running: true, failed: false };
        report(start);
        match self.run_scan(turn, |step| report(step)).await {
            Ok(found) => {
                log::info!(target: "freeport", "[*] dns: {found} resolvers carry the tunnel on this network");
                report(Scan { done: 1, total: 1, found, running: false, failed: false });
            }
            Err(error) => {
                log::warn!(target: "freeport", "[-] dns: the scan stopped: {error:#}");
                report(Scan { running: false, failed: true, ..start });
            }
        }
    }

    pub fn stop_scan(&self) {
        let mut last = self.scan.lock();
        self.scan_turn.fetch_add(1, Ordering::SeqCst);
        *last = None;
    }

    async fn run_scan(&self, turn: u64, report: impl Fn(Scan)) -> Result<u32> {
        // Dropping `_running` ends the client, however this returns.
        let (_running, mut lines) = launch(&self.servers.listed().all(), 0, true).await?;
        while let Some(line) = lines.next_line().await? {
            if self.scan_turn.load(Ordering::SeqCst) != turn {
                bail!("it was cancelled");
            }
            if let Some(step) = parse_scan(&line) {
                report(step);
            } else if let Some(found) = line.strip_prefix("scanned ").and_then(|count| count.trim().parse().ok()) {
                return Ok(found);
            } else if let Some(reason) = line.strip_prefix("[-] dns: ") {
                bail!("{reason}");
            }
        }
        bail!("the dns client ended")
    }
}

/// "scan done total found"
fn parse_scan(line: &str) -> Option<Scan> {
    let numbers: Vec<u32> = line.strip_prefix("scan ")?.split(' ').map(|n| n.parse().ok()).collect::<Option<_>>()?;
    match numbers[..] {
        [done, total, found] => Some(Scan { done, total, found, running: true, failed: false }),
        _ => None,
    }
}

async fn launch(servers: &[Server], port: u16, scan: bool) -> Result<(Running, Lines<BufReader<ChildStdout>>)> {
    if !is_available() {
        bail!("the dns tunnel is not in this build");
    }
    if servers.is_empty() {
        bail!("there is no dns server to use");
    }
    let data = settings::sub_dir("dns")?;
    let mut command = Command::new(install()?);
    #[cfg(windows)]
    command.creation_flags(0x0800_0000);
    let mut child = command
        .current_dir(&data)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()
        .context("the dns client did not start")?;
    crate::net::children::bind(&child, "dns");
    let mut input = child.stdin.take().context("the dns client has no input")?;
    let output = child.stdout.take().context("the dns client has no output")?;
    let settings = serde_json::json!({
        "scan": scan,
        "listen": format!("127.0.0.1:{port}"),
        "links": servers.iter().map(Server::line).collect::<Vec<_>>(),
        "country": COUNTRY,
        "cache_dir": data,
    });
    input.write_all(format!("{settings}\n").as_bytes()).await.context("the dns client ended at once")?;
    input.flush().await?;
    Ok((Running { child, _input: input }, BufReader::new(output).lines()))
}

async fn follow(
    mut lines: Lines<BufReader<ChildStdout>>,
    ready: oneshot::Sender<Result<(), String>>,
    active: Arc<Mutex<Option<String>>>,
) {
    let mut ready = Some(ready);
    let mut last = String::from("the dns client ended");
    while let Ok(Some(line)) = lines.next_line().await {
        let shown: String = line.chars().take(200).collect();
        if let Some(name) = line.strip_prefix("ready ") {
            log::info!(target: "freeport", "[+] dns: connected through {name}");
            *active.lock() = Some(name.to_string());
            if let Some(ready) = ready.take() {
                let _ = ready.send(Ok(()));
            }
        } else if let Some(reason) = shown.strip_prefix("[-] dns: ") {
            log::warn!(target: "freeport", "{shown}");
            last = reason.to_string();
        } else if shown.starts_with('[') {
            log::info!(target: "freeport", "{shown}");
        } else if !shown.trim().is_empty() {
            log::info!(target: "freeport", "[*] dns: {shown}");
        }
    }
    if let Some(ready) = ready {
        let _ = ready.send(Err(last));
    }
}

/// Writes the client out once per build, executable.
fn install() -> Result<PathBuf> {
    let path = settings::sub_dir("bin")?.join(format!("freeport-dns{EXT}"));
    if fs::read(&path).is_ok_and(|current| current == CLIENT) {
        return Ok(path);
    }
    let staging = path.with_extension("new");
    fs::write(&staging, CLIENT).context("could not write the dns client")?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(&staging, fs::Permissions::from_mode(0o755))?;
    }
    let _ = fs::remove_file(&path);
    fs::rename(&staging, &path).context("could not install the dns client")?;
    Ok(path)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scan_lines_are_told_from_the_rest() {
        let step = parse_scan("scan 50 200 7").unwrap();
        assert_eq!((step.done, step.total, step.found, step.running), (50, 200, 7, true));
        assert_eq!(parse_scan("scanned 7"), None);
        assert_eq!(parse_scan("scan 1 2"), None);
        assert_eq!(parse_scan("scan a b c"), None);
    }
}
