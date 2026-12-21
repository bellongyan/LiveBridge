use crate::api::dlna as dlna_api;
use crate::api::rooms as rooms_api;
use crate::api::streams as streams_api;
use crate::api::ws as ws_api;
use crate::config::Config;
use crate::dlna::DlnaService;
use crate::error::{now_iso, ApiError};
use crate::rtmp::RtmpStatus;
use crate::service::{RoomService, StreamRegistry};
use crate::stream::ConsumptionTracker;
use axum::body::{Body, Bytes};
use axum::extract::{DefaultBodyLimit, State};
use axum::http::{header, HeaderName, HeaderValue, Method, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use rust_embed::RustEmbed;
use serde::de::DeserializeOwned;
use serde::Serialize;
use serde_json::json;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tower_http::cors::{Any, CorsLayer};

pub mod dlna;
pub mod rooms;
pub mod streams;
pub mod ws;

#[derive(Clone)]
pub struct AppState {
    pub config: Arc<Config>,
    pub rooms: Arc<RoomService>,
    pub streams: Arc<StreamRegistry>,
    pub consumption: Arc<ConsumptionTracker>,
    pub dlna: Arc<DlnaService>,
    pub rtmp_status: Arc<RtmpStatus>,
    pub started_at: Instant,
}

pub fn build_router(state: AppState) -> Router {
    let cors = CorsLayer::new()
        .allow_origin(Any)
        .allow_methods(Any)
        .allow_headers(Any)
        .expose_headers([
            HeaderName::from_static("x-trace-id"),
            header::CONTENT_LENGTH,
        ])
        .max_age(Duration::from_secs(3600));

    Router::new()
        .route("/api/rooms", get(rooms_api::list).post(rooms_api::create))
        .route(
            "/api/rooms/{room_id}",
            get(rooms_api::get)
                .put(rooms_api::update)
                .delete(rooms_api::delete),
        )
        .route("/live/{file}", get(streams_api::flv))
        .route("/hls/{file}", get(streams_api::hls_playlist))
        .route("/hls/{stream_key}/{file}", get(streams_api::hls_segment))
        .route("/health", get(health))
        .route("/api/dlna/devices", get(dlna_api::devices))
        .route("/api/dlna/scan", post(dlna_api::scan))
        .route("/api/dlna/cast", post(dlna_api::cast))
        .route("/api/dlna/stop", post(dlna_api::stop))
        .route("/api/dlna/info", get(dlna_api::info))
        .route("/ws/publish/{stream_key}", get(ws_api::publish))
        .fallback(static_handler)
        .layer(DefaultBodyLimit::max(1024 * 1024))
        .layer(cors)
        .with_state(state)
}

async fn health(State(state): State<AppState>) -> Response {
    let rtmp_up = state.rtmp_status.is_listening();
    let all = state.streams.all();
    let publishing = state.streams.publishing_count();
    let flv_viewers: usize = all.iter().map(|stream| stream.viewer_count()).sum();
    let video_frames: u64 = all.iter().map(|stream| stream.video_frames()).sum();
    let audio_frames: u64 = all.iter().map(|stream| stream.audio_frames()).sum();
    let bytes_in: u64 = all.iter().map(|stream| stream.bytes_in()).sum();
    let rtmp_cfg = &state.config.livebridge.rtmp;

    let body = json!({
        "status": if rtmp_up { "UP" } else { "DEGRADED" },
        "service": "livebridge",
        "version": "1.0.0",
        "timestamp": now_iso(),
        "uptimeSeconds": state.started_at.elapsed().as_secs(),
        "components": {
            "rtmp": {
                "status": if rtmp_up { "UP" } else { "DOWN" },
                "port": rtmp_cfg.port,
                "app": rtmp_cfg.app_name,
            },
            "hls": {
                "enabled": state.config.livebridge.hls.enabled,
                "targetDurationMs": state.config.livebridge.hls.target_duration_ms,
            },
            "dlna": {
                "enabled": state.config.livebridge.dlna.enabled,
                "devices": state.dlna.cached_device_count(),
                "casting": state.dlna.casting_count(),
            },
            "rooms": {
                "count": state.rooms.size(),
            },
            "streams": {
                "publishing": publishing,
                "tracked": all.len(),
                "flvViewers": flv_viewers,
                "videoFrames": video_frames,
                "audioFrames": audio_frames,
                "bytesIn": bytes_in,
            },
        },
    });
    let status = if rtmp_up {
        StatusCode::OK
    } else {
        StatusCode::SERVICE_UNAVAILABLE
    };
    (status, Json(body)).into_response()
}

pub fn parse_optional_json<T: DeserializeOwned>(body: &Bytes) -> Result<Option<T>, ApiError> {
    if body.is_empty() {
        return Ok(None);
    }
    serde_json::from_slice::<T>(body)
        .map(Some)
        .map_err(|_| ApiError::bad_request("INVALID_ARGUMENT", "请求参数不合法"))
}

pub fn parse_required_json<T: DeserializeOwned>(body: &Bytes) -> Result<T, ApiError> {
    serde_json::from_slice::<T>(body)
        .map_err(|_| ApiError::bad_request("INVALID_ARGUMENT", "请求参数不合法"))
}

#[derive(Serialize)]
struct SimpleErrorBody {
    code: &'static str,
    message: String,
}

#[derive(RustEmbed)]
#[folder = "static/"]
struct Assets;

async fn static_handler(method: Method, uri: Uri) -> Response {
    if method != Method::GET && method != Method::HEAD {
        return StatusCode::METHOD_NOT_ALLOWED.into_response();
    }
    let path = uri.path().trim_start_matches('/');
    if path.is_empty() || path.ends_with('/') || path.contains("..") {
        return not_found(uri.path());
    }
    let Some(file) = Assets::get(path) else {
        return not_found(uri.path());
    };
    let content_type = content_type_for(path);
    let body = if method == Method::HEAD {
        Body::empty()
    } else {
        Body::from(file.data.into_owned())
    };
    let mut response = Response::new(body);
    response
        .headers_mut()
        .insert(header::CONTENT_TYPE, HeaderValue::from_static(content_type));
    response
}

fn not_found(path: &str) -> Response {
    if path.starts_with("/api/") {
        return ApiError::not_found("NOT_FOUND", format!("资源不存在：{}", path)).into_response();
    }
    let body = Json(SimpleErrorBody {
        code: "NOT_FOUND",
        message: "资源不存在".to_string(),
    });
    (StatusCode::NOT_FOUND, body).into_response()
}

fn content_type_for(path: &str) -> &'static str {
    let ext = path.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
    match ext.as_str() {
        "html" => "text/html; charset=utf-8",
        "js" => "application/javascript; charset=utf-8",
        "css" => "text/css; charset=utf-8",
        "json" => "application/json; charset=utf-8",
        "svg" => "image/svg+xml",
        "png" => "image/png",
        "ico" => "image/x-icon",
        "woff2" => "font/woff2",
        _ => "application/octet-stream",
    }
}
