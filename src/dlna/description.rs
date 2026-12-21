use url::Url;

pub const MEDIA_RENDERER: &str = "urn:schemas-upnp-org:device:MediaRenderer";
pub const AV_TRANSPORT: &str = "urn:schemas-upnp-org:service:AVTransport";

/// UPnP 设备描述解析结果。
#[derive(Debug, Clone, PartialEq)]
pub struct DeviceDescription {
    pub udn: String,
    pub friendly_name: String,
    pub model_name: String,
    pub manufacturer: String,
    pub device_type: String,
    pub control_url: Url,
}

impl DeviceDescription {
    pub fn is_media_renderer(&self) -> bool {
        self.device_type.starts_with(MEDIA_RENDERER)
    }

    /// 解析设备描述 XML。找不到 MediaRenderer 设备或缺少 AVTransport 控制地址时返回 `None`。
    pub fn parse(xml: &str, location: &Url) -> Option<Self> {
        // 设备描述来自网络，必须禁用 DTD / 外部实体，避免 XXE
        if xml.to_ascii_lowercase().contains("<!doctype") {
            return None;
        }
        let document = roxmltree::Document::parse(xml).ok()?;
        for device in document
            .descendants()
            .filter(|node| node.is_element() && node.tag_name().name() == "device")
        {
            let Some(device_type) = child_text(device, "deviceType") else {
                continue;
            };
            if !device_type.starts_with(MEDIA_RENDERER) {
                continue;
            }
            let Some(control_url) = find_av_transport_control_url(device, location) else {
                continue;
            };
            let Some(udn) = child_text(device, "UDN") else {
                continue;
            };
            let udn = udn.trim().to_string();
            if udn.is_empty() {
                continue;
            }
            let friendly_name = fallback(child_text(device, "friendlyName"), udn.as_str());
            let model_name = fallback(child_text(device, "modelName"), "-");
            let manufacturer = fallback(child_text(device, "manufacturer"), "-");
            return Some(Self {
                udn,
                friendly_name,
                model_name,
                manufacturer,
                device_type: device_type.trim().to_string(),
                control_url,
            });
        }
        None
    }
}

fn find_av_transport_control_url(device: roxmltree::Node, location: &Url) -> Option<Url> {
    for service_list in device
        .children()
        .filter(|child| child.is_element() && child.tag_name().name() == "serviceList")
    {
        for service in service_list
            .children()
            .filter(|child| child.is_element() && child.tag_name().name() == "service")
        {
            let service_type = child_text(service, "serviceType");
            let control_url = child_text(service, "controlURL");
            if let (Some(service_type), Some(control_url)) = (service_type, control_url) {
                if service_type.starts_with(AV_TRANSPORT) && !control_url.trim().is_empty() {
                    let resolved = location.join(control_url.trim()).ok()?;
                    if resolved.scheme().is_empty() || resolved.host_str().is_none() {
                        return None;
                    }
                    return Some(resolved);
                }
            }
        }
    }
    None
}

fn child_text(parent: roxmltree::Node, tag_name: &str) -> Option<String> {
    parent
        .children()
        .find(|child| child.is_element() && child.tag_name().name() == tag_name)
        .map(|element| {
            element
                .children()
                .filter(|child| child.is_text())
                .filter_map(|child| child.text())
                .collect::<String>()
                .trim()
                .to_string()
        })
}

fn fallback(value: Option<String>, default: &str) -> String {
    match value {
        Some(text) if !text.trim().is_empty() => text,
        _ => default.to_string(),
    }
}
