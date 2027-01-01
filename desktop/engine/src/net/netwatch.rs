//! Which real network this computer is on, as a fingerprint that changes when
//! it moves (Wi-Fi to Ethernet, another Wi-Fi, a phone's hotspot).
//!
//! A WARP tunnel over UDP keeps sending from the old network after a switch
//! and sits dead until the health check gives up on it, so the session is
//! started over when this changes. Freeport's own TUN interface and other
//! virtual ones are left out, or bringing the tunnel up would count as a switch.

/// The IPv4 addresses of the real interfaces that are up, sorted; None when
/// they cannot be read, so an unreadable state never triggers a reconnect.
pub fn fingerprint() -> Option<String> {
    let mut found = platform::addresses()?;
    found.retain(|(name, ip)| is_real(name, *ip));
    found.sort();
    found.dedup();
    Some(found.iter().map(|(name, ip)| format!("{name}={ip}")).collect::<Vec<_>>().join(","))
}

/// Whether the system knows a way out at all; nothing is sent.
pub fn has_route() -> bool {
    let v4 = std::net::UdpSocket::bind("0.0.0.0:0").and_then(|socket| socket.connect("1.1.1.1:443")).is_ok();
    v4 || super::ports::has_ipv6()
}

/// A stable name for the network this computer is on: each real interface
/// with its /24, so a new address from the same router keeps the name.
/// Empty when the interfaces cannot be read.
pub fn network_id() -> String {
    let Some(mut found) = platform::addresses() else { return String::new() };
    found.retain(|(name, ip)| is_real(name, *ip));
    let mut nets: Vec<String> = found
        .iter()
        .map(|(name, ip)| {
            let o = ip.octets();
            format!("{name}@{}.{}.{}", o[0], o[1], o[2])
        })
        .collect();
    nets.sort();
    nets.dedup();
    nets.join(",")
}

/// The TUN interface Freeport starts lives in 172.19.0.0/30.
fn is_real(name: &str, ip: std::net::Ipv4Addr) -> bool {
    const VIRTUAL: [&str; 9] = ["lo", "utun", "tun", "awdl", "llw", "bridge", "anpi", "ap", "gif"];
    let octets = ip.octets();
    !ip.is_loopback()
        && !ip.is_link_local()
        && !(octets[0] == 172 && octets[1] == 19 && octets[2] == 0)
        && !VIRTUAL.iter().any(|prefix| name.starts_with(prefix))
        && !name.to_ascii_lowercase().contains("wintun")
        && !name.to_ascii_lowercase().contains("sing")
}

#[cfg(unix)]
mod platform {
    use std::ffi::CStr;
    use std::net::Ipv4Addr;

    pub fn addresses() -> Option<Vec<(String, Ipv4Addr)>> {
        let mut head: *mut libc::ifaddrs = std::ptr::null_mut();
        // SAFETY: getifaddrs fills `head` with a list freed by freeifaddrs below.
        if unsafe { libc::getifaddrs(&mut head) } != 0 {
            return None;
        }
        let mut found = Vec::new();
        let mut cursor = head;
        while !cursor.is_null() {
            // SAFETY: `cursor` walks the list getifaddrs returned, which stays valid until freed.
            let entry = unsafe { &*cursor };
            cursor = entry.ifa_next;
            let flags = entry.ifa_flags as libc::c_int;
            let up = flags & libc::IFF_UP != 0 && flags & libc::IFF_RUNNING != 0;
            if !up || entry.ifa_addr.is_null() || entry.ifa_name.is_null() {
                continue;
            }
            // SAFETY: checked non-null above; the family says how to read it.
            let family = unsafe { (*entry.ifa_addr).sa_family } as libc::c_int;
            if family != libc::AF_INET {
                continue;
            }
            // SAFETY: an AF_INET address is a sockaddr_in.
            let raw = unsafe { (*(entry.ifa_addr as *const libc::sockaddr_in)).sin_addr.s_addr };
            // SAFETY: ifa_name is a NUL-terminated C string, checked non-null above.
            let name = unsafe { CStr::from_ptr(entry.ifa_name) }.to_string_lossy().into_owned();
            found.push((name, Ipv4Addr::from(u32::from_be(raw))));
        }
        // SAFETY: frees exactly the list getifaddrs allocated.
        unsafe { libc::freeifaddrs(head) };
        Some(found)
    }
}

#[cfg(windows)]
mod platform {
    use std::net::Ipv4Addr;

    use windows_sys::Win32::NetworkManagement::IpHelper::{
        GetAdaptersAddresses, GAA_FLAG_INCLUDE_GATEWAYS, GAA_FLAG_SKIP_ANYCAST, GAA_FLAG_SKIP_DNS_SERVER,
        GAA_FLAG_SKIP_MULTICAST, IP_ADAPTER_ADDRESSES_LH,
    };
    use windows_sys::Win32::NetworkManagement::Ndis::IfOperStatusUp;
    use windows_sys::Win32::Networking::WinSock::{AF_INET, SOCKADDR_IN};

    /// Adapters that are up and have a gateway: the ones traffic can leave by.
    pub fn addresses() -> Option<Vec<(String, Ipv4Addr)>> {
        let flags = GAA_FLAG_INCLUDE_GATEWAYS | GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
        let mut size: u32 = 16 * 1024;
        let mut buffer: Vec<u64> = Vec::new();
        for _ in 0..3 {
            buffer = vec![0u64; (size as usize).div_ceil(8)];
            // SAFETY: the buffer is `size` bytes, 8-byte aligned, as the API asks.
            let result = unsafe {
                GetAdaptersAddresses(AF_INET as u32, flags, std::ptr::null(), buffer.as_mut_ptr() as *mut IP_ADAPTER_ADDRESSES_LH, &mut size)
            };
            match result {
                0 => break,
                111 => continue, // ERROR_BUFFER_OVERFLOW: `size` now holds what is needed.
                _ => return None,
            }
        }
        let mut found = Vec::new();
        let mut adapter = buffer.as_ptr() as *const IP_ADAPTER_ADDRESSES_LH;
        while !adapter.is_null() {
            // SAFETY: walks the list GetAdaptersAddresses wrote into `buffer`, alive for this loop.
            let entry = unsafe { &*adapter };
            adapter = entry.Next;
            if entry.OperStatus != IfOperStatusUp || entry.FirstGatewayAddress.is_null() {
                continue;
            }
            let name = wide(entry.FriendlyName);
            let mut unicast = entry.FirstUnicastAddress;
            while !unicast.is_null() {
                // SAFETY: part of the same list.
                let address = unsafe { &*unicast };
                unicast = address.Next;
                let raw = address.Address.lpSockaddr;
                // SAFETY: a non-null sockaddr of the AF_INET family is a SOCKADDR_IN.
                if !raw.is_null() && unsafe { (*raw).sa_family } == AF_INET {
                    let ip = unsafe { (*(raw as *const SOCKADDR_IN)).sin_addr.S_un.S_addr };
                    found.push((name.clone(), Ipv4Addr::from(u32::from_be(ip))));
                }
            }
        }
        Some(found)
    }

    fn wide(text: *const u16) -> String {
        if text.is_null() {
            return String::new();
        }
        // SAFETY: a NUL-terminated UTF-16 string from the adapter list.
        let len = (0..).take_while(|&i| unsafe { *text.add(i) } != 0).count();
        String::from_utf16_lossy(unsafe { std::slice::from_raw_parts(text, len) })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Ipv4Addr;

    #[test]
    fn freeports_own_tun_and_virtual_interfaces_are_left_out() {
        assert!(!is_real("utun4", Ipv4Addr::new(172, 19, 0, 1)));
        assert!(!is_real("en0", Ipv4Addr::new(172, 19, 0, 1)));
        assert!(!is_real("lo0", Ipv4Addr::LOCALHOST));
        assert!(!is_real("awdl0", Ipv4Addr::new(169, 254, 3, 1)));
        assert!(!is_real("wintun", Ipv4Addr::new(10, 0, 0, 2)));
        assert!(is_real("en0", Ipv4Addr::new(192, 168, 1, 23)));
        assert!(is_real("Wi-Fi", Ipv4Addr::new(10, 0, 0, 5)));
    }

    #[test]
    fn this_machine_has_a_fingerprint() {
        assert!(fingerprint().is_some());
    }
}
