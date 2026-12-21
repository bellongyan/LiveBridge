use chrono::{DateTime, Utc};

/// 直播间（内存对象）。只保存业务属性，不保存媒体数据；
/// 在线状态由 `LiveStream` 决定。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Room {
    pub room_id: String,
    pub name: String,
    pub stream_key: String,
    pub created_at: DateTime<Utc>,
    /// 是否为推流端自动创建（而非通过 API 创建）。
    pub auto_created: bool,
}
