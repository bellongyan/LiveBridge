use crate::stream::{LiveStream, StreamLimits};
use std::collections::HashMap;
use std::sync::{Arc, RwLock};

/// 直播流注册表：`stream_key -> LiveStream`，进程内唯一，不持久化。
pub struct StreamRegistry {
    streams: RwLock<HashMap<String, Arc<LiveStream>>>,
    limits: StreamLimits,
}

impl StreamRegistry {
    pub fn new(limits: StreamLimits) -> Self {
        Self {
            streams: RwLock::new(HashMap::new()),
            limits,
        }
    }

    /// 获取流对象，不存在则创建（推流接入时调用）。
    pub fn get_or_create(&self, stream_key: &str) -> Arc<LiveStream> {
        if let Some(existing) = self.streams.read().unwrap().get(stream_key) {
            return existing.clone();
        }
        let mut streams = self.streams.write().unwrap();
        streams
            .entry(stream_key.to_string())
            .or_insert_with(|| Arc::new(LiveStream::new(stream_key, self.limits.clone())))
            .clone()
    }

    pub fn find(&self, stream_key: &str) -> Option<Arc<LiveStream>> {
        self.streams.read().unwrap().get(stream_key).cloned()
    }

    /// 移除流：先踢掉推流连接，再收尾切片与会话。
    pub fn remove(&self, stream_key: &str) {
        let stream = self.streams.write().unwrap().remove(stream_key);
        if let Some(stream) = stream {
            stream.kick_publisher();
            stream.stop_publish();
        }
    }

    pub fn all(&self) -> Vec<Arc<LiveStream>> {
        self.streams.read().unwrap().values().cloned().collect()
    }

    pub fn publishing_count(&self) -> usize {
        self.streams
            .read()
            .unwrap()
            .values()
            .filter(|stream| stream.is_publishing())
            .count()
    }

    pub fn size(&self) -> usize {
        self.streams.read().unwrap().len()
    }
}
