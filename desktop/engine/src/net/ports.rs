//! Local ports: finding a free one, waiting for a tunnel's proxy to carry
//! traffic, and for a listener to go.

use std::net::{Ipv4Addr, SocketAddr, TcpListener};
use std::time::Duration;

use tokio::net::TcpStream;
use tokio::time::{sleep, timeout, Instant};

use super::socks;

const SEARCH_SPAN: u16 = 40;

/// The first port from `start` nothing listens on.
///
/// Cancelling the core does not always release its listener at once, so a
/// new attempt moves on instead of waiting for a port that may stay taken.
pub fn free_from(start: u16) -> Option<u16> {
    (start..start.saturating_add(SEARCH_SPAN)).find(|port| is_free(*port))
}

pub fn is_free(port: u16) -> bool {
    TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, port))).is_ok()
}

/// Where readiness probes ask the tunnel to connect. Only the CONNECT is
/// made, so nothing is sent to it.
const PROBE_HOST: &str = "www.cloudflare.com";
const PROBE_EVERY: Duration = Duration::from_millis(500);
const PROBE_TIMEOUT: Duration = Duration::from_secs(8);

/// Whether the SOCKS5 proxy on `port` can open a connection through the
/// tunnel right now.
pub async fn carries(port: u16) -> bool {
    let attempt = async {
        let mut stream = TcpStream::connect(("127.0.0.1", port)).await?;
        socks::connect(&mut stream, PROBE_HOST, 443).await
    };
    matches!(timeout(PROBE_TIMEOUT, attempt).await, Ok(Ok(())))
}

/// Sites outside Cloudflare, each answering plain HTTP on port 80. A tunnel
/// can carry Cloudflare's own hosts (the CONNECT above, the speed test)
/// while the rest of the internet stalls behind it; then Telegram and
/// Instagram never load although the session looks healthy.
const OUTSIDE: [(&str, &str); 3] = [
    ("www.gstatic.com", "/generate_204"),
    ("telegram.org", "/"),
    ("www.instagram.com", "/"),
];
const REACH_TIMEOUT: Duration = Duration::from_secs(6);

/// Whether real data comes back from outside Cloudflare through the proxy
/// on `port`: true as soon as any of [OUTSIDE] answers with an HTTP status line.
pub async fn reaches(port: u16) -> bool {
    let mut web = false;
    for (host, path) in OUTSIDE {
        if matches!(timeout(REACH_TIMEOUT, answers(port, host, path)).await, Ok(Ok(true))) {
            web = true;
            break;
        }
    }
    web && reaches_telegram(port).await
}

/// Telegram's own data centres, by address: the app talks to these, not to
/// telegram.org, and a filter can stall them while web pages still load.
const TELEGRAM_DCS: [&str; 3] = ["149.154.167.51", "149.154.175.53", "91.108.56.130"];

/// Whether a TCP connection to a Telegram data centre completes through the
/// proxy: it grants the CONNECT only once the handshake with the DC is done.
async fn reaches_telegram(port: u16) -> bool {
    for dc in TELEGRAM_DCS {
        let attempt = async {
            let mut stream = TcpStream::connect(("127.0.0.1", port)).await?;
            socks::connect(&mut stream, dc, 443).await
        };
        if matches!(timeout(REACH_TIMEOUT, attempt).await, Ok(Ok(()))) {
            return true;
        }
    }
    false
}

async fn answers(port: u16, host: &str, path: &str) -> anyhow::Result<bool> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let mut stream = TcpStream::connect(("127.0.0.1", port)).await?;
    socks::connect(&mut stream, host, 80).await?;
    stream
        .write_all(format!("HEAD {path} HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n").as_bytes())
        .await?;
    let mut head = [0u8; 5];
    stream.read_exact(&mut head).await?;
    Ok(&head == b"HTTP/")
}

/// Waits until the proxy on `port` carries a connection, or `within` runs
/// out. The core binds its port before the tunnel is up and holds it for the
/// whole run, so a listener alone says nothing about the tunnel.
pub async fn await_carrying(port: u16, within: Duration) -> bool {
    let deadline = Instant::now() + within;
    while Instant::now() < deadline {
        if timeout(deadline - Instant::now(), carries(port)).await.unwrap_or(false) {
            return true;
        }
        sleep(PROBE_EVERY).await;
    }
    false
}

/// Waits until real data comes back from outside Cloudflare through the
/// proxy on `port`, or `within` runs out. A core that says it is up can
/// still carry nothing: Psiphon reports a tunnel to a server that then
/// stalls, a V2Ray config answers its test and drops the rest.
pub async fn await_reaching(port: u16, within: Duration) -> bool {
    let deadline = Instant::now() + within;
    while Instant::now() < deadline {
        if timeout(deadline - Instant::now(), reaches(port)).await.unwrap_or(false) {
            return true;
        }
        sleep(PROBE_EVERY).await;
    }
    false
}

/// Waits until `port` can be bound again, or `within` runs out.
pub async fn await_released(port: u16, within: Duration) -> bool {
    let deadline = Instant::now() + within;
    while Instant::now() < deadline {
        if is_free(port) {
            return true;
        }
        sleep(Duration::from_millis(150)).await;
    }
    is_free(port)
}

/// Whether this machine has a route to the IPv6 internet. Asks the system
/// for a route only: a UDP socket "connected" to a public address sends nothing.
pub fn has_ipv6() -> bool {
    std::net::UdpSocket::bind("[::]:0")
        .and_then(|socket| socket.connect("[2606:4700:4700::1111]:53"))
        .is_ok()
}

#[cfg(test)]
mod tests {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    use super::*;

    /// A SOCKS5 proxy that grants every CONNECT, or one that holds its port
    /// and closes every connection, the way the core does before its tunnel
    /// is up.
    async fn proxy(grants: bool) -> u16 {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            while let Ok((mut client, _)) = listener.accept().await {
                if !grants {
                    continue;
                }
                let mut greeting = [0u8; 3];
                client.read_exact(&mut greeting).await.unwrap();
                client.write_all(&[0x05, 0x00]).await.unwrap();
                let mut head = [0u8; 5];
                client.read_exact(&mut head).await.unwrap();
                let mut rest = vec![0u8; head[4] as usize + 2];
                client.read_exact(&mut rest).await.unwrap();
                client.write_all(&[0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await.unwrap();
            }
        });
        port
    }

    #[tokio::test]
    async fn a_proxy_carries_only_once_it_grants_a_connect() {
        assert!(carries(proxy(true).await).await);
        let holding = proxy(false).await;
        assert!(!carries(holding).await);
        assert!(!await_carrying(holding, Duration::from_secs(1)).await);
    }
}

#[cfg(test)]
mod reach_tests {
    use super::*;

    /// A proxy that takes connections and passes nothing back, like a core
    /// that reports a tunnel to a server that has stalled.
    #[tokio::test]
    async fn a_silent_proxy_does_not_count_as_reaching() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            let mut held = Vec::new();
            while let Ok((stream, _)) = listener.accept().await {
                held.push(stream);
            }
        });
        let started = Instant::now();
        assert!(!await_reaching(port, Duration::from_secs(2)).await);
        assert!(started.elapsed() < Duration::from_secs(4));
    }
}
