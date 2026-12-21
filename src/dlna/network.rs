use std::collections::HashSet;
use std::net::IpAddr;

/// 虚拟网卡/隧道网卡名关键字（小写匹配）。
const VIRTUAL_HINTS: &[&str] = &[
    "vmware",
    "virtualbox",
    "vbox",
    "hyper-v",
    "vethernet",
    "wsl",
    "docker",
    "br-",
    "veth",
    "tap",
    "tun",
    "tailscale",
    "zerotier",
    "radmin",
    "npcap",
    "loopback",
    "bluetooth",
    "vmnet",
];

/// 按可用性排序的局域网 IPv4 地址列表（首选在前）。
pub fn lan_ipv4() -> Vec<String> {
    let ifaces = match if_addrs::get_if_addrs() {
        Ok(ifaces) => ifaces,
        Err(_) => return Vec::new(),
    };
    let mut candidates: Vec<(bool, i32, String)> = Vec::new();
    for iface in ifaces {
        if iface.is_loopback() {
            continue;
        }
        let name = iface.name.to_ascii_lowercase();
        let virtual_nic = VIRTUAL_HINTS.iter().any(|hint| name.contains(hint));
        if let IpAddr::V4(address) = iface.ip() {
            if address.is_loopback() || address.is_link_local() {
                continue;
            }
            let text = address.to_string();
            let score = score(&text);
            candidates.push((virtual_nic, score, text));
        }
    }
    candidates.sort_by(|a, b| a.0.cmp(&b.0).then(a.1.cmp(&b.1)));
    let mut seen = HashSet::new();
    candidates
        .into_iter()
        .filter(|(_, _, address)| seen.insert(address.clone()))
        .map(|(_, _, address)| address)
        .collect()
}

/// 首选局域网地址，没有则返回 `None`。
pub fn preferred() -> Option<String> {
    lan_ipv4().into_iter().next()
}

/// 是否为回环地址（不能作为 DLNA 推送地址）。
pub fn is_loopback(host: &str) -> bool {
    let normalized = host.trim().to_ascii_lowercase();
    normalized.is_empty()
        || normalized == "localhost"
        || normalized == "127.0.0.1"
        || normalized == "0.0.0.0"
        || normalized == "::1"
        || normalized == "[::1]"
}

/// 私有网段排序：192.168 > 10 > 172.16-31 > 其它。
fn score(address: &str) -> i32 {
    if address.starts_with("192.168.") {
        0
    } else if address.starts_with("10.") {
        1
    } else if address.starts_with("172.") {
        2
    } else {
        3
    }
}
