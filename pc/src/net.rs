//! Finding the address the phone should connect to.

use std::net::{IpAddr, Ipv4Addr, ToSocketAddrs, UdpSocket};

pub fn lan_address() -> Ipv4Addr {
    // "Connecting" a UDP socket picks the network interface without sending anything.
    let routed = UdpSocket::bind("0.0.0.0:0")
        .and_then(|socket| {
            socket.connect("10.255.255.255:1")?;
            socket.local_addr()
        })
        .ok()
        .and_then(|a| match a.ip() {
            IpAddr::V4(ip) => Some(ip),
            IpAddr::V6(_) => None,
        });
    if let Some(ip) = routed.filter(Ipv4Addr::is_private) {
        return ip;
    }
    // A VPN can own that route; the phone needs the Wi-Fi or Ethernet address instead.
    let others = (computer_name().as_str(), 0u16).to_socket_addrs().ok().and_then(|addresses| {
        addresses
            .filter_map(|a| match a.ip() {
                IpAddr::V4(ip) if ip.is_private() => Some(ip),
                _ => None,
            })
            .next()
    });
    others.or(routed).unwrap_or(Ipv4Addr::LOCALHOST)
}

pub fn computer_name() -> String {
    std::env::var("COMPUTERNAME").unwrap_or_else(|_| "My PC".to_string())
}
