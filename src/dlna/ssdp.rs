use socket2::{Domain, Protocol, Socket, Type};
use std::collections::HashSet;
use std::io;
use std::net::{IpAddr, Ipv4Addr, SocketAddr, UdpSocket};
use std::time::{Duration, Instant};

const SSDP_ADDRESS: Ipv4Addr = Ipv4Addr::new(239, 255, 255, 250);
const SSDP_PORT: u16 = 1900;
const MX_SECONDS: u32 = 2;

#[derive(Debug, Clone, PartialEq)]
pub struct Response {
    pub location: Option<String>,
    pub usn: Option<String>,
    pub st: Option<String>,
    pub server: Option<String>,
}

/// 解析 SSDP 响应文本（HTTP 风格头）。
pub fn parse(text: &str) -> Option<Response> {
    let mut location = None;
    let mut usn = None;
    let mut st = None;
    let mut server = None;
    for raw_line in text.split("\r\n") {
        let Some(colon) = raw_line.find(':') else {
            continue;
        };
        if colon == 0 {
            continue;
        }
        let name = raw_line[..colon].trim().to_ascii_uppercase();
        let value = raw_line[colon + 1..].trim().to_string();
        match name.as_str() {
            "LOCATION" => location = Some(value),
            "USN" => usn = Some(value),
            "ST" => st = Some(value),
            "SERVER" => server = Some(value),
            _ => {}
        }
    }
    location.as_ref()?;
    Some(Response {
        location,
        usn,
        st,
        server,
    })
}

fn build_search_request(search_target: &str) -> String {
    format!(
        "M-SEARCH * HTTP/1.1\r\nHOST: {}:{}\r\nMAN: \"ssdp:discover\"\r\nMX: {}\r\nST: {}\r\nUSER-AGENT: LiveBridge/1.0 UPnP/1.1\r\n\r\n",
        SSDP_ADDRESS, SSDP_PORT, MX_SECONDS, search_target
    )
}

/// 搜索局域网内的 UPnP 设备（阻塞执行，调用方应放到阻塞任务里）。
/// 返回按 LOCATION 去重后的响应列表。
pub fn discover(timeout_ms: i64) -> Vec<Response> {
    let interfaces = candidate_interfaces();
    let search_targets = ["urn:schemas-upnp-org:device:MediaRenderer:1", "ssdp:all"];

    let socket = match Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP)) {
        Ok(socket) => socket,
        Err(_) => return Vec::new(),
    };
    let _ = socket.set_multicast_ttl_v4(4);
    let bind_addr: SocketAddr = SocketAddr::from(([0, 0, 0, 0], 0));
    if socket.bind(&bind_addr.into()).is_err() {
        return Vec::new();
    }
    let group: SocketAddr = SocketAddr::new(IpAddr::V4(SSDP_ADDRESS), SSDP_PORT);

    // 连发 2 轮，降低 UDP 丢包影响
    for _round in 0..2 {
        for target in search_targets {
            let payload = build_search_request(target);
            let bytes = payload.as_bytes();
            if interfaces.is_empty() {
                let _ = socket.send_to(bytes, &group.into());
            } else {
                for ip in &interfaces {
                    if socket.set_multicast_if_v4(ip).is_ok() {
                        let _ = socket.send_to(bytes, &group.into());
                    }
                }
            }
        }
    }

    let udp: UdpSocket = socket.into();
    let _ = udp.set_read_timeout(Some(Duration::from_millis(300)));
    let deadline = Instant::now() + Duration::from_millis(timeout_ms.max(500) as u64);
    let mut received: Vec<Response> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    let mut buffer = [0u8; 4096];
    while Instant::now() < deadline {
        match udp.recv_from(&mut buffer) {
            Ok((len, _)) => {
                let text = String::from_utf8_lossy(&buffer[..len]);
                if let Some(response) = parse(&text) {
                    if let Some(location) = &response.location {
                        if seen.insert(location.clone()) {
                            received.push(response);
                        }
                    }
                }
            }
            Err(err)
                if err.kind() == io::ErrorKind::WouldBlock
                    || err.kind() == io::ErrorKind::TimedOut =>
            {
                continue;
            }
            Err(_) => break,
        }
    }
    received
}

/// 参与组播的网卡 IPv4 地址（已启用、非回环、非链路本地）。
fn candidate_interfaces() -> Vec<Ipv4Addr> {
    let mut result = Vec::new();
    let mut seen = HashSet::new();
    if let Ok(ifaces) = if_addrs::get_if_addrs() {
        for iface in ifaces {
            if iface.is_loopback() {
                continue;
            }
            if let IpAddr::V4(ip) = iface.ip() {
                if ip.is_loopback() || ip.is_link_local() {
                    continue;
                }
                if seen.insert(ip) {
                    result.push(ip);
                }
            }
        }
    }
    result
}
