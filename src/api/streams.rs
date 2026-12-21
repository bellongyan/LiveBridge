use crate::api::AppState;
use crate::error::ApiError;
use axum::body::Body;
use axum::extract::{ConnectInfo, Path, State};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use std::net::SocketAddr;
use std::sync::Arc;
use tracing::info;

fn remote_host(connect_info: &ConnectInfo<SocketAddr>) -> Option<String> {
    Some(connect_info.0.ip().to_string())
}

fn require_hls_by_key(
    state: &AppState,
    stream_key: &str,
) -> Result<Arc<crate::stream::HlsStream>, ApiError> {
    state
        .streams
        .find(stream_key)
        .and_then(|stream| stream.hls())
        .ok_or_else(|| {
            ApiError::not_found(
                "HLS_NOT_FOUND",
                format!("HLS 不可用：{}（直播未开始或已关闭 HLS）", stream_key),
            )
        })
}

fn require_hls(
    state: &AppState,
    stream_key: &str,
) -> Result<Arc<crate::stream::HlsStream>, ApiError> {
    let hls = require_hls_by_key(state, stream_key)?;
    if hls.ended() && hls.segment_count() == 0 {
        return Err(ApiError::not_found(
            "HLS_NOT_READY",
            format!("HLS 切片尚未就绪：{}", stream_key),
        ));
    }
    Ok(hls)
}

/// HTTP-FLV 拉流：`/live/{stream_key}.flv`
pub async fn flv(
    State(state): State<AppState>,
    Path(file): Path<String>,
    connect_info: ConnectInfo<SocketAddr>,
) -> Result<Response, ApiError> {
    let Some(stream_key) = file.strip_suffix(".flv") else {
        return Err(ApiError::not_found("NOT_FOUND", "资源不存在"));
    };
    let stream = state
        .streams
        .find(stream_key)
        .filter(|stream| stream.is_publishing())
        .ok_or_else(|| {
            ApiError::not_found(
                "STREAM_OFFLINE",
                format!("直播流不在线：{}（请确认推流端已开始推流）", stream_key),
            )
        })?;
    let client = remote_host(&connect_info);
    info!(
        "【FLV】观众开始拉流 streamKey={} client={} 当前观众={}",
        stream_key,
        client.as_deref().unwrap_or("-"),
        stream.viewer_count() + 1
    );
    let body_stream = stream.flv_subscribe(client);
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "video/x-flv")
        .header(header::CACHE_CONTROL, "no-store")
        .header(header::PRAGMA, "no-cache")
        .header("X-Accel-Buffering", "no")
        .body(Body::from_stream(body_stream))
        .map_err(|_| {
            ApiError::new(
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                "服务内部错误，请查看服务端日志",
            )
        })
}

/// HLS 播放列表：`/hls/{stream_key}.m3u8`
pub async fn hls_playlist(
    State(state): State<AppState>,
    Path(file): Path<String>,
    connect_info: ConnectInfo<SocketAddr>,
) -> Result<Response, ApiError> {
    let Some(stream_key) = file.strip_suffix(".m3u8") else {
        return Err(ApiError::not_found("NOT_FOUND", "资源不存在"));
    };
    let hls = require_hls(&state, stream_key)?;
    let remote = remote_host(&connect_info);
    state
        .consumption
        .record_hls_access(Some(stream_key), remote.as_deref());
    Ok((
        [
            (header::CONTENT_TYPE, "application/vnd.apple.mpegurl"),
            (header::CACHE_CONTROL, "no-cache"),
        ],
        hls.playlist(),
    )
        .into_response())
}

/// HLS 切片：`/hls/{stream_key}/{seq}.ts`
pub async fn hls_segment(
    State(state): State<AppState>,
    Path((stream_key, file)): Path<(String, String)>,
    connect_info: ConnectInfo<SocketAddr>,
) -> Result<Response, ApiError> {
    let Some(number) = file.strip_suffix(".ts") else {
        return Err(ApiError::not_found(
            "SEGMENT_NOT_FOUND",
            format!("切片不存在：{}", file),
        ));
    };
    let sequence: i64 = number
        .parse()
        .map_err(|_| ApiError::bad_request("INVALID_SEGMENT", format!("切片序号非法：{}", file)))?;
    let hls = require_hls_by_key(&state, &stream_key)?;
    let Some(data) = hls.segment(sequence) else {
        return Err(ApiError::not_found(
            "SEGMENT_NOT_FOUND",
            format!("切片不存在或已过期：{}", file),
        ));
    };
    let remote = remote_host(&connect_info);
    state
        .consumption
        .record_hls_access(Some(&stream_key), remote.as_deref());
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "video/mp2t")
        .header(header::CACHE_CONTROL, "public, max-age=30")
        .body(Body::from(data))
        .map_err(|_| {
            ApiError::new(
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                "服务内部错误，请查看服务端日志",
            )
        })
}
