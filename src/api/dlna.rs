use crate::api::{parse_optional_json, parse_required_json, AppState};
use crate::dlna::{DeviceView, DlnaInfo, ScanResult};
use crate::error::ApiError;
use axum::body::Bytes;
use axum::extract::State;
use axum::Json;
use serde::{Deserialize, Serialize};

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
struct CastRequest {
    udn: Option<String>,
    #[serde(rename = "streamKey", alias = "stream_key")]
    stream_key: Option<String>,
    format: Option<String>,
    host: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
struct StopRequest {
    udn: Option<String>,
}

#[derive(Debug, Serialize)]
pub struct StopResult {
    stopped: bool,
    udn: String,
}

pub async fn devices(State(state): State<AppState>) -> Json<Vec<DeviceView>> {
    Json(state.dlna.devices())
}

pub async fn scan(State(state): State<AppState>) -> Result<Json<ScanResult>, ApiError> {
    Ok(Json(state.dlna.scan().await?))
}

pub async fn cast(
    State(state): State<AppState>,
    body: Bytes,
) -> Result<Json<DeviceView>, ApiError> {
    let request: CastRequest = parse_required_json(&body)?;
    let udn = request.udn.as_deref().unwrap_or("").trim();
    if udn.is_empty() {
        return Err(ApiError::bad_request(
            "INVALID_ARGUMENT",
            "udn: udn 不能为空",
        ));
    }
    let stream_key = request.stream_key.as_deref().unwrap_or("").trim();
    if stream_key.is_empty() {
        return Err(ApiError::bad_request(
            "INVALID_ARGUMENT",
            "streamKey: streamKey 不能为空",
        ));
    }
    let view = state
        .dlna
        .cast(
            udn,
            stream_key,
            request.format.as_deref(),
            request.host.as_deref(),
        )
        .await?;
    Ok(Json(view))
}

pub async fn stop(
    State(state): State<AppState>,
    body: Bytes,
) -> Result<Json<StopResult>, ApiError> {
    let request = parse_optional_json::<StopRequest>(&body)?;
    let udn = request
        .as_ref()
        .and_then(|r| r.udn.as_deref())
        .unwrap_or("")
        .trim()
        .to_string();
    if udn.is_empty() {
        return Err(ApiError::bad_request("INVALID_ARGUMENT", "udn 不能为空"));
    }
    state.dlna.stop(&udn).await;
    Ok(Json(StopResult { stopped: true, udn }))
}

pub async fn info(State(state): State<AppState>) -> Json<DlnaInfo> {
    Json(state.dlna.info())
}
