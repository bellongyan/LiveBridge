use std::sync::Mutex;

/// 投屏当前处于什么阶段。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CastStatus {
    Connecting,
    Playing,
    Stalled,
    WaitingDevice,
    Recovering,
    Failed,
}

impl CastStatus {
    pub fn as_str(&self) -> &'static str {
        match self {
            CastStatus::Connecting => "CONNECTING",
            CastStatus::Playing => "PLAYING",
            CastStatus::Stalled => "STALLED",
            CastStatus::WaitingDevice => "WAITING_DEVICE",
            CastStatus::Recovering => "RECOVERING",
            CastStatus::Failed => "FAILED",
        }
    }
}

struct SessionInner {
    status: CastStatus,
    last_consumed_epoch_ms: i64,
    stalled_since: i64,
    next_attempt_at: i64,
    attempts: i32,
    last_error: Option<String>,
}

/// 一次投屏会话：哪个流被推到了哪台设备，以及运行中的健康状态。
pub struct CastSession {
    pub udn: String,
    pub stream_key: String,
    pub room_id: String,
    pub room_name: String,
    pub format: String,
    pub media_url: String,
    pub casted_at_ms: i64,
    inner: Mutex<SessionInner>,
}

impl CastSession {
    pub fn new(
        udn: String,
        stream_key: String,
        room_id: String,
        room_name: String,
        format: String,
        media_url: String,
        casted_at_ms: i64,
    ) -> Self {
        Self {
            udn,
            stream_key,
            room_id,
            room_name,
            format,
            media_url,
            casted_at_ms,
            inner: Mutex::new(SessionInner {
                status: CastStatus::Connecting,
                last_consumed_epoch_ms: 0,
                stalled_since: 0,
                next_attempt_at: 0,
                attempts: 0,
                last_error: None,
            }),
        }
    }

    pub fn status(&self) -> CastStatus {
        self.inner.lock().unwrap().status
    }

    pub fn attempts(&self) -> i32 {
        self.inner.lock().unwrap().attempts
    }

    pub fn last_error(&self) -> Option<String> {
        self.inner.lock().unwrap().last_error.clone()
    }

    pub fn last_consumed_at_ms(&self) -> i64 {
        self.inner.lock().unwrap().last_consumed_epoch_ms
    }

    pub fn stalled_since(&self) -> i64 {
        self.inner.lock().unwrap().stalled_since
    }

    pub fn next_attempt_at(&self) -> i64 {
        self.inner.lock().unwrap().next_attempt_at
    }

    pub fn on_consumed(&self, now: i64) {
        let mut inner = self.inner.lock().unwrap();
        inner.last_consumed_epoch_ms = now;
        inner.stalled_since = 0;
        inner.next_attempt_at = 0;
        inner.attempts = 0;
        inner.last_error = None;
        inner.status = CastStatus::Playing;
    }

    pub fn on_not_consumed(&self, now: i64) {
        let mut inner = self.inner.lock().unwrap();
        if inner.stalled_since == 0 {
            inner.stalled_since = now;
        }
    }

    pub fn on_grace_expired(&self) {
        let mut inner = self.inner.lock().unwrap();
        if inner.status != CastStatus::WaitingDevice && inner.status != CastStatus::Failed {
            inner.status = CastStatus::Stalled;
        }
    }

    pub fn waiting_device(&self, error: String, next_attempt_at: i64) {
        let mut inner = self.inner.lock().unwrap();
        inner.status = CastStatus::WaitingDevice;
        inner.last_error = Some(error);
        inner.next_attempt_at = next_attempt_at;
    }

    pub fn defer(&self, next_attempt_at: i64) {
        self.inner.lock().unwrap().next_attempt_at = next_attempt_at;
    }

    pub fn begin_recovery(&self, next_attempt_at: i64) {
        let mut inner = self.inner.lock().unwrap();
        inner.attempts += 1;
        inner.status = CastStatus::Recovering;
        inner.last_error = None;
        inner.next_attempt_at = next_attempt_at;
    }

    pub fn recovered(&self) {
        let mut inner = self.inner.lock().unwrap();
        inner.stalled_since = 0;
        inner.last_error = None;
        inner.status = CastStatus::Connecting;
    }

    pub fn recovery_failed(&self, error: String, next_attempt_at: i64) {
        let mut inner = self.inner.lock().unwrap();
        inner.status = CastStatus::Recovering;
        inner.last_error = Some(error);
        inner.next_attempt_at = next_attempt_at;
    }

    pub fn gave_up(&self, error: Option<String>) {
        let mut inner = self.inner.lock().unwrap();
        inner.status = CastStatus::Failed;
        inner.last_error = error;
    }
}
