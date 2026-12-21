use crate::api::{parse_optional_json, AppState};
use crate::domain::Room;
use crate::error::{iso_from_millis, ApiError};
use crate::service::room::is_valid_stream_key;
use axum::body::Bytes;
use axum::extract::{Path, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use chrono::SecondsFormat;
use serde::{Deserialize, Serialize};
use tracing::info;
use uuid::Uuid;

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
pub struct RoomRequest {
    pub name: Option<String>,
    #[serde(rename = "streamKey", alias = "stream_key")]
    pub stream_key: Option<String>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RoomView {
    pub room_id: String,
    pub name: String,
    pub stream_key: String,
    pub online: bool,
    pub viewer_count: usize,
    pub created_at: String,
    pub publish_started_at: Option<String>,
    pub uptime_ms: i64,
    pub rtmp_url: String,
    pub flv_url: String,
    pub hls_url: String,
}

#[derive(Debug, Serialize)]
pub struct RoomList {
    total: usize,
    rooms: Vec<RoomView>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RoomDeleted {
    deleted: bool,
    room_id: String,
}

fn validate_request(request: Option<&RoomRequest>) -> Result<(), ApiError> {
    if let Some(request) = request {
        if let Some(name) = &request.name {
            if name.chars().count() > 64 {
                return Err(ApiError::bad_request(
                    "INVALID_ARGUMENT",
                    "name: 房间名称最长 64 个字符",
                ));
            }
        }
        if let Some(key) = &request.stream_key {
            if !is_valid_stream_key(key) {
                return Err(ApiError::bad_request(
                    "INVALID_ARGUMENT",
                    "streamKey: stream_key 只能包含字母、数字、下划线和连字符，长度 4~64",
                ));
            }
        }
    }
    Ok(())
}

/// 创建直播间，返回 room_id 与 stream_key。
pub async fn create(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: Bytes,
) -> Result<Response, ApiError> {
    let request = parse_optional_json::<RoomRequest>(&body)?;
    validate_request(request.as_ref())?;
    let trace_id = Uuid::new_v4().simple().to_string()[..8].to_string();
    let room = state.rooms.create(
        request.as_ref().and_then(|r| r.name.as_deref()),
        request.as_ref().and_then(|r| r.stream_key.as_deref()),
    )?;
    info!(
        "创建直播间 traceId={} roomId={} streamKey={}",
        trace_id, room.room_id, room.stream_key
    );
    let view = room_view(&state, &room, &headers);
    let mut response = Json(view).into_response();
    *response.status_mut() = StatusCode::CREATED;
    if let Ok(value) = HeaderValue::from_str(&trace_id) {
        response.headers_mut().insert("x-trace-id", value);
    }
    if let Ok(value) = HeaderValue::from_str(&format!("/api/rooms/{}", room.room_id)) {
        response.headers_mut().insert(header::LOCATION, value);
    }
    Ok(response)
}

/// 查询单个直播间状态。
pub async fn get(
    State(state): State<AppState>,
    Path(room_id): Path<String>,
    headers: HeaderMap,
) -> Result<Json<RoomView>, ApiError> {
    let room = state
        .rooms
        .find_by_id(&room_id)
        .ok_or_else(|| ApiError::not_found("ROOM_NOT_FOUND", format!("房间不存在：{}", room_id)))?;
    Ok(Json(room_view(&state, &room, &headers)))
}

/// 获取全部直播间。
pub async fn list(State(state): State<AppState>, headers: HeaderMap) -> Json<RoomList> {
    let rooms: Vec<RoomView> = state
        .rooms
        .list()
        .iter()
        .map(|room| room_view(&state, room, &headers))
        .collect();
    Json(RoomList {
        total: rooms.len(),
        rooms,
    })
}

/// 修改直播间（改名 / 换 stream_key）。
pub async fn update(
    State(state): State<AppState>,
    Path(room_id): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> Result<Json<RoomView>, ApiError> {
    let request = parse_optional_json::<RoomRequest>(&body)?;
    validate_request(request.as_ref())?;
    let room = state.rooms.update(
        &room_id,
        request.as_ref().and_then(|r| r.name.as_deref()),
        request.as_ref().and_then(|r| r.stream_key.as_deref()),
    )?;
    Ok(Json(room_view(&state, &room, &headers)))
}

/// 关闭直播间（同时踢掉推流、释放流资源）。
pub async fn delete(
    State(state): State<AppState>,
    Path(room_id): Path<String>,
) -> Result<Json<RoomDeleted>, ApiError> {
    state.rooms.delete(&room_id)?;
    Ok(Json(RoomDeleted {
        deleted: true,
        room_id,
    }))
}

fn room_view(state: &AppState, room: &Room, headers: &HeaderMap) -> RoomView {
    let stream = state.streams.find(&room.stream_key);
    let online = stream
        .as_ref()
        .map(|stream| stream.is_publishing())
        .unwrap_or(false);
    let viewer_count = stream.as_ref().map(|s| s.viewer_count()).unwrap_or(0);
    let started_at = stream.as_ref().map(|s| s.publish_started_at()).unwrap_or(0);
    let uptime_ms = stream.as_ref().map(|s| s.uptime_ms()).unwrap_or(0);
    let http_base = http_base(state, headers);
    let rtmp_base = rtmp_base(state, headers);
    RoomView {
        room_id: room.room_id.clone(),
        name: room.name.clone(),
        stream_key: room.stream_key.clone(),
        online,
        viewer_count,
        created_at: room.created_at.to_rfc3339_opts(SecondsFormat::Millis, true),
        publish_started_at: if started_at > 0 {
            Some(iso_from_millis(started_at))
        } else {
            None
        },
        uptime_ms,
        rtmp_url: format!("{}/{}", rtmp_base, room.stream_key),
        flv_url: format!("{}/live/{}.flv", http_base, room.stream_key),
        hls_url: format!("{}/hls/{}.m3u8", http_base, room.stream_key),
    }
}

/// 对外 HTTP 基地址：优先使用配置，其次依据请求 Host 推断。
fn http_base(state: &AppState, headers: &HeaderMap) -> String {
    let configured = state.config.livebridge.http.public_base_url.trim();
    if !configured.is_empty() {
        return configured.trim_end_matches('/').to_string();
    }
    format!("http://{}", host_with_port(state, headers))
}

/// RTMP 推流基地址：主机沿用请求 Host，端口固定为 RTMP 配置端口。
fn rtmp_base(state: &AppState, headers: &HeaderMap) -> String {
    let mut host = host_with_port(state, headers);
    if let Some(colon) = host.rfind(':') {
        let bracket = host.find(']');
        if colon > 0 && bracket.map(|index| index < colon).unwrap_or(true) {
            host.truncate(colon);
        }
    }
    let rtmp_cfg = &state.config.livebridge.rtmp;
    format!("rtmp://{}:{}/{}", host, rtmp_cfg.port, rtmp_cfg.app_name)
}

fn host_with_port(state: &AppState, headers: &HeaderMap) -> String {
    if let Some(host) = headers.get(header::HOST) {
        if let Ok(value) = host.to_str() {
            let trimmed = value.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
    }
    format!("localhost:{}", state.config.server.port)
}
