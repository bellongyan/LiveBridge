use axum::body::Bytes;
use axum::extract::State;
use axum::http::HeaderMap;
use axum::routing::any;
use axum::{Json, Router};
use livebridge::dlna::description::DeviceDescription;
use livebridge::dlna::didl;
use livebridge::dlna::soap::SoapClient;
use livebridge::dlna::ssdp;
use std::sync::{Arc, Mutex};
use tokio::net::TcpListener;
use tokio::task::JoinHandle;
use url::Url;

const DEVICE_XML: &str = r#"<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
    <friendlyName>NAS</friendlyName>
    <UDN>uuid:server-1</UDN>
    <deviceList>
      <device>
        <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
        <friendlyName>客厅电视</friendlyName>
        <manufacturer>Samsung</manufacturer>
        <modelName>Q80</modelName>
        <UDN>uuid:renderer-1</UDN>
        <serviceList>
          <service>
            <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
            <controlURL>/upnp/control/cm</controlURL>
          </service>
          <service>
            <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
            <controlURL>/upnp/control/AVTransport1</controlURL>
          </service>
        </serviceList>
      </device>
    </deviceList>
  </device>
</root>
"#;

#[test]
fn parses_nested_renderer_and_resolves_control_url() {
    let location = Url::parse("http://192.168.1.20:9197/dmr.xml").unwrap();
    let device = DeviceDescription::parse(DEVICE_XML, &location).expect("应解析出 MediaRenderer");

    assert_eq!(device.udn, "uuid:renderer-1");
    assert_eq!(device.friendly_name, "客厅电视");
    assert_eq!(device.manufacturer, "Samsung");
    assert_eq!(device.model_name, "Q80");
    assert!(device.is_media_renderer());
    assert_eq!(
        device.control_url.as_str(),
        "http://192.168.1.20:9197/upnp/control/AVTransport1"
    );
}

#[test]
fn relative_control_url_is_resolved_against_description_directory() {
    let xml = DEVICE_XML.replace("/upnp/control/AVTransport1", "control/avt");
    let location = Url::parse("http://192.168.1.20:9197/desc/dmr.xml").unwrap();
    let device = DeviceDescription::parse(&xml, &location).unwrap();
    assert_eq!(
        device.control_url.as_str(),
        "http://192.168.1.20:9197/desc/control/avt"
    );
}

#[test]
fn non_renderer_device_is_ignored() {
    let xml = DEVICE_XML.replace(
        "urn:schemas-upnp-org:device:MediaRenderer:1",
        "urn:schemas-upnp-org:device:MediaServer:1",
    );
    let location = Url::parse("http://192.168.1.20/dmr.xml").unwrap();
    assert!(DeviceDescription::parse(&xml, &location).is_none());
}

#[test]
fn doctype_document_is_rejected_to_prevent_xxe() {
    let xml =
        "<?xml version=\"1.0\"?><!DOCTYPE root [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>\
<root><device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>\
<UDN>&xxe;</UDN></device></root>";
    let location = Url::parse("http://192.168.1.20/dmr.xml").unwrap();
    assert!(DeviceDescription::parse(xml, &location).is_none());
}

#[test]
fn didl_escapes_and_carries_protocol_info() {
    let didl = didl::video_item(
        "客厅 & 厨房",
        "http://192.168.1.5:8080/hls/a?x=1&y=2",
        "application/vnd.apple.mpegurl",
    );
    assert!(didl.contains("<dc:title>客厅 &amp; 厨房</dc:title>"));
    assert!(didl.contains("protocolInfo=\"http-get:*:application/vnd.apple.mpegurl:*\""));
    assert!(didl.contains("x=1&amp;y=2"), "URL 中的 & 必须转义");
    assert!(didl.contains("object.item.videoItem"));
}

#[test]
fn ssdp_response_parses_location() {
    let response = "HTTP/1.1 200 OK\r\n\
CACHE-CONTROL: max-age=1800\r\n\
LOCATION: http://192.168.1.20:9197/dmr.xml\r\n\
SERVER: Linux/4.4 UPnP/1.0 Samsung/1.0\r\n\
ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\
USN: uuid:renderer-1::urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n";
    let parsed = ssdp::parse(response).expect("应能解析");
    assert_eq!(
        parsed.location.as_deref(),
        Some("http://192.168.1.20:9197/dmr.xml")
    );
    assert_eq!(
        parsed.usn.as_deref(),
        Some("uuid:renderer-1::urn:schemas-upnp-org:device:MediaRenderer:1")
    );
}

#[derive(Clone)]
struct Capture {
    bodies: Arc<Mutex<Vec<String>>>,
    actions: Arc<Mutex<Vec<String>>>,
}

async fn control_handler(
    State(capture): State<Capture>,
    headers: HeaderMap,
    body: Bytes,
) -> Json<&'static str> {
    capture
        .bodies
        .lock()
        .unwrap()
        .push(String::from_utf8_lossy(&body).into_owned());
    capture.actions.lock().unwrap().push(
        headers
            .get("SOAPACTION")
            .and_then(|value| value.to_str().ok())
            .unwrap_or("")
            .to_string(),
    );
    Json("<s:Envelope><s:Body><u:PlayResponse xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"/></s:Body></s:Envelope>")
}

async fn reject_handler() -> (axum::http::StatusCode, Json<&'static str>) {
    (
        axum::http::StatusCode::INTERNAL_SERVER_ERROR,
        Json(
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>\
<s:Fault><faultcode>s:Client</faultcode><detail><UPnPError>\
<errorCode>701</errorCode><errorDescription>Transition not available</errorDescription>\
</UPnPError></detail></s:Fault></s:Body></s:Envelope>",
        ),
    )
}

async fn state_handler() -> Json<&'static str> {
    Json(
        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>\
<u:GetTransportInfoResponse xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">\
<CurrentTransportState>STOPPED</CurrentTransportState>\
<CurrentTransportStatus>OK</CurrentTransportStatus>\
</u:GetTransportInfoResponse></s:Body></s:Envelope>",
    )
}

async fn start_fake_device() -> (String, Capture, JoinHandle<()>) {
    let capture = Capture {
        bodies: Arc::new(Mutex::new(Vec::new())),
        actions: Arc::new(Mutex::new(Vec::new())),
    };
    let router = Router::new()
        .route("/control", any(control_handler))
        .route("/reject", any(reject_handler))
        .route("/state", any(state_handler))
        .with_state(capture.clone());
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let handle = tokio::spawn(async move {
        let _ = axum::serve(listener, router).await;
    });
    (format!("http://127.0.0.1:{}", addr.port()), capture, handle)
}

#[tokio::test]
async fn casting_sends_set_av_transport_uri_play_and_stop() {
    let (base_url, capture, handle) = start_fake_device().await;
    let client = SoapClient::new(reqwest::Client::new());
    let control_url = format!("{}/control", base_url);
    let media_url = "http://192.168.1.5:8080/hls/testkey01.m3u8";

    client
        .set_av_transport_uri(
            &control_url,
            media_url,
            &didl::video_item("测试", media_url, "application/vnd.apple.mpegurl"),
        )
        .await
        .unwrap();
    client.play(&control_url).await.unwrap();
    client.stop(&control_url).await.unwrap();

    let bodies = capture.bodies.lock().unwrap();
    let actions = capture.actions.lock().unwrap();
    assert_eq!(
        bodies.len(),
        3,
        "应依次发送 SetAVTransportURI / Play / Stop"
    );
    assert!(actions[0].contains("#SetAVTransportURI"));
    assert!(actions[1].contains("#Play"));
    assert!(actions[2].contains("#Stop"));
    let set_uri_body = &bodies[0];
    assert!(set_uri_body.contains("<InstanceID>0</InstanceID>"));
    assert!(set_uri_body.contains(&format!("<CurrentURI>{}</CurrentURI>", media_url)));
    assert!(
        set_uri_body.contains("&lt;DIDL-Lite"),
        "DIDL 元数据必须作为转义后的字符串放在元素里"
    );
    assert!(set_uri_body.contains("urn:schemas-upnp-org:service:AVTransport:1"));
    handle.abort();
}

#[tokio::test]
async fn transport_state_parsing_and_missing_state() {
    let (base_url, _capture, handle) = start_fake_device().await;
    let client = SoapClient::new(reqwest::Client::new());
    assert_eq!(
        client
            .get_transport_state(&format!("{}/state", base_url))
            .await
            .unwrap()
            .as_deref(),
        Some("STOPPED")
    );
    assert_eq!(
        client
            .get_transport_state(&format!("{}/control", base_url))
            .await
            .unwrap(),
        None,
        "只有 PlayResponse 没有 CurrentTransportState，应返回 None"
    );
    handle.abort();
}

#[tokio::test]
async fn upnp_error_includes_error_code() {
    let (base_url, _capture, handle) = start_fake_device().await;
    let client = SoapClient::new(reqwest::Client::new());
    let err = client
        .play(&format!("{}/reject", base_url))
        .await
        .unwrap_err();
    assert!(
        err.message.contains("701"),
        "错误信息应包含 UPnP 错误码：{}",
        err.message
    );
    assert!(err.message.contains("Transition not available"));
    handle.abort();
}
