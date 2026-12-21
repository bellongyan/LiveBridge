use crate::domain::Room;
use crate::error::ApiError;
use crate::service::registry::StreamRegistry;
use chrono::Utc;
use rand::Rng;
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use tracing::info;
use uuid::Uuid;

const KEY_ALPHABET: &str = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
const KEY_LENGTH: usize = 16;
const INVALID_KEY_MESSAGE: &str = "stream_key 只能包含字母、数字、下划线和连字符，长度 4~64";

struct RoomStore {
    by_id: HashMap<String, Room>,
    by_key: HashMap<String, Room>,
}

/// 房间管理（纯内存，进程退出即清空）。
/// 四个写操作统一用一把锁串行化，保证 `roomId -> Room` 与 `streamKey -> Room`
/// 两张索引永远一致。
pub struct RoomService {
    inner: Mutex<RoomStore>,
    stream_registry: Arc<StreamRegistry>,
}

impl RoomService {
    pub fn new(stream_registry: Arc<StreamRegistry>) -> Self {
        Self {
            inner: Mutex::new(RoomStore {
                by_id: HashMap::new(),
                by_key: HashMap::new(),
            }),
            stream_registry,
        }
    }

    /// 创建直播间。`name` 可为空（自动生成）；`requested_stream_key` 为空则随机生成。
    pub fn create(
        &self,
        name: Option<&str>,
        requested_stream_key: Option<&str>,
    ) -> Result<Room, ApiError> {
        let mut store = self.inner.lock().unwrap();
        let stream_key = match requested_stream_key {
            None => generate_stream_key(),
            Some(raw) if raw.trim().is_empty() => generate_stream_key(),
            Some(raw) => {
                let candidate = raw.trim();
                if !is_valid_stream_key(candidate) {
                    return Err(ApiError::bad_request(
                        "INVALID_STREAM_KEY",
                        INVALID_KEY_MESSAGE,
                    ));
                }
                if store.by_key.contains_key(candidate) {
                    return Err(ApiError::conflict(
                        "STREAM_KEY_EXISTS",
                        format!("stream_key 已被占用：{}", candidate),
                    ));
                }
                candidate.to_string()
            }
        };

        let room_name = match name {
            Some(n) if !n.trim().is_empty() => truncate_chars(n.trim(), 64),
            _ => format!("直播间-{}", &stream_key[..6]),
        };
        let room = Room {
            room_id: new_room_id(),
            name: room_name,
            stream_key,
            created_at: Utc::now(),
            auto_created: false,
        };
        store.by_id.insert(room.room_id.clone(), room.clone());
        store.by_key.insert(room.stream_key.clone(), room.clone());
        info!(
            "【房间】创建成功 roomId={} name={} streamKey={}",
            room.room_id, room.name, room.stream_key
        );
        Ok(room)
    }

    /// 推流端带着未注册的 stream_key 推流时自动建房。
    pub fn ensure_room_for_stream(&self, stream_key: &str) -> Result<Room, ApiError> {
        let mut store = self.inner.lock().unwrap();
        if !is_valid_stream_key(stream_key) {
            return Err(ApiError::bad_request(
                "INVALID_STREAM_KEY",
                INVALID_KEY_MESSAGE,
            ));
        }
        if let Some(existing) = store.by_key.get(stream_key) {
            return Ok(existing.clone());
        }
        let room = Room {
            room_id: new_room_id(),
            name: truncate_chars(&format!("auto-{}", stream_key), 64),
            stream_key: stream_key.to_string(),
            created_at: Utc::now(),
            auto_created: true,
        };
        store.by_id.insert(room.room_id.clone(), room.clone());
        store.by_key.insert(stream_key.to_string(), room.clone());
        info!(
            "【房间】推流端自动创建 roomId={} streamKey={}",
            room.room_id, stream_key
        );
        Ok(room)
    }

    pub fn find_by_id(&self, room_id: &str) -> Option<Room> {
        self.inner.lock().unwrap().by_id.get(room_id).cloned()
    }

    pub fn find_by_stream_key(&self, stream_key: &str) -> Option<Room> {
        self.inner.lock().unwrap().by_key.get(stream_key).cloned()
    }

    pub fn list(&self) -> Vec<Room> {
        let store = self.inner.lock().unwrap();
        let mut rooms: Vec<Room> = store.by_id.values().cloned().collect();
        rooms.sort_by_key(|room| room.created_at);
        rooms
    }

    /// 修改直播间：改名称，和/或改推流密钥。直播中禁止换 key。
    pub fn update(
        &self,
        room_id: &str,
        name: Option<&str>,
        requested_stream_key: Option<&str>,
    ) -> Result<Room, ApiError> {
        let mut store = self.inner.lock().unwrap();
        let current = store.by_id.get(room_id).cloned().ok_or_else(|| {
            ApiError::not_found("ROOM_NOT_FOUND", format!("房间不存在：{}", room_id))
        })?;

        let mut new_name = current.name.clone();
        if let Some(n) = name {
            if !n.trim().is_empty() {
                new_name = truncate_chars(n.trim(), 64);
            }
        }

        let mut new_key = current.stream_key.clone();
        let key_changed = match requested_stream_key {
            Some(raw) if !raw.trim().is_empty() && raw.trim() != current.stream_key => {
                let candidate = raw.trim();
                if !is_valid_stream_key(candidate) {
                    return Err(ApiError::bad_request(
                        "INVALID_STREAM_KEY",
                        INVALID_KEY_MESSAGE,
                    ));
                }
                if store.by_key.contains_key(candidate) {
                    return Err(ApiError::conflict(
                        "STREAM_KEY_EXISTS",
                        format!("stream_key 已被占用：{}", candidate),
                    ));
                }
                let publishing = self
                    .stream_registry
                    .find(&current.stream_key)
                    .map(|stream| stream.is_publishing())
                    .unwrap_or(false);
                if publishing {
                    return Err(ApiError::conflict(
                        "ROOM_LIVE",
                        "房间正在直播，停止推流后才能修改 stream_key",
                    ));
                }
                new_key = candidate.to_string();
                true
            }
            _ => false,
        };

        if new_name == current.name && new_key == current.stream_key {
            return Ok(current);
        }

        let updated = Room {
            room_id: current.room_id.clone(),
            name: new_name,
            stream_key: new_key.clone(),
            created_at: current.created_at,
            auto_created: current.auto_created,
        };
        store.by_id.insert(updated.room_id.clone(), updated.clone());
        if key_changed {
            store.by_key.remove(&current.stream_key);
            self.stream_registry.remove(&current.stream_key);
            store.by_key.insert(new_key.clone(), updated.clone());
        } else {
            store.by_key.insert(new_key.clone(), updated.clone());
        }
        info!(
            "【房间】已修改 roomId={} name={} streamKey={}->{}",
            room_id, updated.name, current.stream_key, new_key
        );
        Ok(updated)
    }

    /// 删除房间：踢掉推流、收尾切片、清空索引。
    pub fn delete(&self, room_id: &str) -> Result<(), ApiError> {
        let mut store = self.inner.lock().unwrap();
        let room = store.by_id.remove(room_id).ok_or_else(|| {
            ApiError::not_found("ROOM_NOT_FOUND", format!("房间不存在：{}", room_id))
        })?;
        store.by_key.remove(&room.stream_key);
        self.stream_registry.remove(&room.stream_key);
        info!(
            "【房间】已删除 roomId={} streamKey={}",
            room.room_id, room.stream_key
        );
        Ok(())
    }

    pub fn size(&self) -> usize {
        self.inner.lock().unwrap().by_id.len()
    }
}

pub fn is_valid_stream_key(key: &str) -> bool {
    let len = key.len();
    (4..=64).contains(&len)
        && key
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

fn new_room_id() -> String {
    Uuid::new_v4().simple().to_string()[..12].to_string()
}

fn generate_stream_key() -> String {
    let mut rng = rand::thread_rng();
    let bytes = KEY_ALPHABET.as_bytes();
    (0..KEY_LENGTH)
        .map(|_| bytes[rng.gen_range(0..bytes.len())] as char)
        .collect()
}

fn truncate_chars(value: &str, max: usize) -> String {
    if value.chars().count() > max {
        value.chars().take(max).collect()
    } else {
        value.to_string()
    }
}
