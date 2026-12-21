use crate::service::registry::StreamRegistry;
use crate::service::room::RoomService;
use tracing::{debug, info, warn};

/// 扫描一轮并删除超时的自动房间，返回本轮删除的房间数。
pub fn sweep(
    room_service: &RoomService,
    stream_registry: &StreamRegistry,
    idle_threshold_ms: i64,
    now: i64,
) -> usize {
    if idle_threshold_ms <= 0 {
        return 0;
    }
    let mut removed = 0;
    for room in room_service.list() {
        if !room.auto_created {
            continue;
        }
        let stream = stream_registry.find(&room.stream_key);
        if let Some(stream) = &stream {
            if stream.is_publishing() {
                continue;
            }
        }
        let mut last_active_at = stream
            .as_ref()
            .map(|stream| stream.publish_ended_at())
            .unwrap_or(0);
        if last_active_at <= 0 {
            last_active_at = room.created_at.timestamp_millis();
        }
        if now - last_active_at < idle_threshold_ms {
            continue;
        }
        match room_service.delete(&room.room_id) {
            Ok(()) => {
                removed += 1;
                info!(
                    "【房间】空闲回收 roomId={} streamKey={} 空闲={}ms",
                    room.room_id,
                    room.stream_key,
                    now - last_active_at
                );
            }
            Err(err) if err.code == "ROOM_NOT_FOUND" => {
                debug!("【房间】回收时房间已不存在 roomId={}", room.room_id);
            }
            Err(err) => {
                warn!(
                    "【房间】回收失败 roomId={} error={}",
                    room.room_id, err.message
                );
            }
        }
    }
    removed
}
