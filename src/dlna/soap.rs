use crate::dlna::xml::escape_xml;
use std::fmt;
use std::time::Duration;

const AV_TRANSPORT_TYPE: &str = "urn:schemas-upnp-org:service:AVTransport:1";

#[derive(Debug, Clone)]
pub struct DlnaError {
    pub message: String,
}

impl DlnaError {
    pub fn new(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
        }
    }
}

impl fmt::Display for DlnaError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for DlnaError {}

/// UPnP AVTransport 的 SOAP 客户端。
pub struct SoapClient {
    http: reqwest::Client,
}

impl SoapClient {
    pub fn new(http: reqwest::Client) -> Self {
        Self { http }
    }

    pub async fn set_av_transport_uri(
        &self,
        control_url: &str,
        media_url: &str,
        metadata: &str,
    ) -> Result<(), DlnaError> {
        let args = [
            ("InstanceID", "0"),
            ("CurrentURI", media_url),
            ("CurrentURIMetaData", metadata),
        ];
        self.invoke(control_url, "SetAVTransportURI", &args).await?;
        Ok(())
    }

    pub async fn play(&self, control_url: &str) -> Result<(), DlnaError> {
        let args = [("InstanceID", "0"), ("Speed", "1")];
        self.invoke(control_url, "Play", &args).await?;
        Ok(())
    }

    pub async fn stop(&self, control_url: &str) -> Result<(), DlnaError> {
        let args = [("InstanceID", "0")];
        self.invoke(control_url, "Stop", &args).await?;
        Ok(())
    }

    pub async fn get_transport_state(
        &self,
        control_url: &str,
    ) -> Result<Option<String>, DlnaError> {
        let args = [("InstanceID", "0")];
        let body = self.invoke(control_url, "GetTransportInfo", &args).await?;
        Ok(extract_tag(&body, "CurrentTransportState"))
    }

    async fn invoke(
        &self,
        control_url: &str,
        action: &str,
        arguments: &[(&str, &str)],
    ) -> Result<String, DlnaError> {
        let body = build_envelope(action, arguments);
        let response = self
            .http
            .post(control_url)
            .timeout(Duration::from_secs(6))
            .header("Content-Type", "text/xml; charset=\"utf-8\"")
            .header(
                "SOAPACTION",
                format!("\"{}#{}\"", AV_TRANSPORT_TYPE, action),
            )
            .body(body)
            .send()
            .await
            .map_err(|err| {
                DlnaError::new(format!("无法连接设备控制地址 {}：{}", control_url, err))
            })?;
        let status = response.status();
        let text = response.text().await.unwrap_or_default();
        if status.is_success() {
            return Ok(text);
        }
        let code = extract_tag(&text, "errorCode").unwrap_or_else(|| status.as_u16().to_string());
        let description = extract_tag(&text, "errorDescription")
            .unwrap_or_else(|| format!("设备拒绝执行 {}", action));
        Err(DlnaError::new(format!(
            "UPnP 错误 {}：{}（{}）",
            code, description, action
        )))
    }
}

/// 组装 SOAP 1.1 信封。
pub fn build_envelope(action: &str, arguments: &[(&str, &str)]) -> String {
    let mut body = String::with_capacity(512);
    body.push_str("<?xml version=\"1.0\" encoding=\"utf-8\"?>");
    body.push_str("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"");
    body.push_str(" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">");
    body.push_str("<s:Body>");
    body.push_str("<u:");
    body.push_str(action);
    body.push_str(" xmlns:u=\"");
    body.push_str(AV_TRANSPORT_TYPE);
    body.push_str("\">");
    for (name, value) in arguments {
        body.push('<');
        body.push_str(name);
        body.push('>');
        body.push_str(&escape_xml(value));
        body.push_str("</");
        body.push_str(name);
        body.push('>');
    }
    body.push_str("</u:");
    body.push_str(action);
    body.push_str("></s:Body></s:Envelope>");
    body
}

pub fn extract_tag(text: &str, tag: &str) -> Option<String> {
    let open = format!("<{}>", tag);
    let close = format!("</{}>", tag);
    let start = text.find(&open)? + open.len();
    let end = text[start..].find(&close)? + start;
    Some(text[start..end].trim().to_string())
}
