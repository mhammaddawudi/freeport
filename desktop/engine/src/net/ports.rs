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
const PROBE_EVERY: Duration = Duration::from_millis(200);
const PROBE_TIMEOUT: Duration = Duration::from_secs(8);

/// Whether the SOCKS5 proxy on `port` can open a connection through the
/// tunnel right now.
pub async fn carries(port: u16) -> bool {
    matches!(timeout(PROBE_TIMEOUT, grants(port, PROBE_HOST)).await, Ok(Ok(())))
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
const REACH_TIMEOUT: Duration = Duration::from_secs(7);
/// A single answer starts with one site and one data centre; the others join when those are slow.
const SECOND_WAVE: Duration = Duration::from_millis(1_500);
/// How many new connections must open before Automatic trusts a tunnel, of the four it tries.
pub const OPENS_NEEDED: usize = 3;

/// Telegram's own data centres, by address: the app talks to these, not to
/// telegram.org, and a filter can stall them while web pages still load.
const TELEGRAM_DCS: [&str; 3] = ["149.154.167.51", "149.154.175.53", "91.108.56.130"];

/// Whether real data comes back from outside Cloudflare through the proxy on `port`.
pub async fn reaches(port: u16) -> bool {
    healthy(port, 1).await
}

/// Whether `opens` new connections to [OUTSIDE] answered, and one of
/// Telegram's data centres. More than one is asked for before Automatic
/// hands a tunnel over: one filtered in bursts lets a connection through and
/// drops most others. A good tunnel costs a round trip, a dead one [REACH_TIMEOUT].
pub async fn healthy(port: u16, opens: usize) -> bool {
    use futures::stream::{FuturesUnordered, StreamExt};
    let hold_back = if opens > 1 { Duration::ZERO } else { SECOND_WAVE };
    let wait = move |index: usize| if index > 0 { hold_back } else { Duration::ZERO };
    let mut hosts = OUTSIDE.to_vec();
    if opens > 1 {
        hosts.push(OUTSIDE[0]);
    }
    let mut sites: FuturesUnordered<_> = hosts
        .into_iter()
        .enumerate()
        .map(|(index, (host, path))| async move {
            sleep(wait(index)).await;
            matches!(answers(port, host, path).await, Ok(true))
        })
        .collect();
    let mut centres: FuturesUnordered<_> = TELEGRAM_DCS
        .into_iter()
        .enumerate()
        .map(|(index, dc)| async move {
            sleep(wait(index)).await;
            grants(port, dc).await.is_ok()
        })
        .collect();
    let web = async {
        let mut answered = 0;
        while let Some(ok) = sites.next().await {
            answered += usize::from(ok);
            if answered >= opens {
                return true;
            }
        }
        false
    };
    let telegram = async {
        while let Some(ok) = centres.next().await {
            if ok {
                return true;
            }
        }
        false
    };
    let both = async { tokio::try_join!(async { web.await.then_some(()).ok_or(()) }, async { telegram.await.then_some(()).ok_or(()) }).is_ok() };
    timeout(REACH_TIMEOUT, both).await.unwrap_or(false)
}

/// The proxy grants a CONNECT only once the TCP handshake with the far end is done.
async fn grants(port: u16, host: &str) -> anyhow::Result<()> {
    let mut stream = TcpStream::connect(("127.0.0.1", port)).await?;
    socks::connect(&mut stream, host, 443).await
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

    /// A proxy behind which every site answers and the first `dead` connections stall.
    async fn answering(dead: usize) -> u16 {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            let mut held = Vec::new();
            for index in 0.. {
                let (mut client, _) = listener.accept().await.unwrap();
                if index < dead {
                    held.push(client);
                    continue;
                }
                tokio::spawn(async move {
                    let mut buffer = [0u8; 512];
                    let _ = client.read(&mut buffer).await;
                    let _ = client.write_all(&[0x05, 0x00]).await;
                    let _ = client.read(&mut buffer).await;
                    let _ = client.write_all(&[0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await;
                    if client.read(&mut buffer).await.is_ok_and(|n| n > 0) {
                        let _ = client.write_all(b"HTTP/1.1 204 No Content\r\n\r\n").await;
                    }
                });
            }
        });
        port
    }

    #[tokio::test]
    async fn a_good_tunnel_is_known_at_once_and_a_stalled_first_try_is_not_waited_for() {
        let started = Instant::now();
        assert!(healthy(answering(0).await, OPENS_NEEDED).await);
        assert!(started.elapsed() < Duration::from_secs(1));
        let started = Instant::now();
        assert!(healthy(answering(2).await, 1).await);
        assert!(started.elapsed() < Duration::from_secs(4));
    }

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
