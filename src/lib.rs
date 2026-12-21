pub mod api;
pub mod config;
pub mod dlna;
pub mod domain;
pub mod error;
pub mod rtmp;
pub mod service;
pub mod stream;

use crate::api::AppState;
use crate::config::Config;
use crate::dlna::DlnaService;
use crate::rtmp::{RtmpContext, RtmpStatus};
use crate::service::{RoomService, StreamRegistry};
use crate::stream::{ConsumptionTracker, StreamLimits};
use std::error::Error;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::net::TcpListener;
use tokio::task::JoinHandle;
use tracing::info;
use tracing_subscriber::EnvFilter;

pub async fn run(args: Vec<String>) -> Result<(), Box<dyn Error + Send + Sync>> {
    let loaded =
        config::load(&args).map_err(|err| -> Box<dyn Error + Send + Sync> { err.into() })?;
    init_logging(loaded.dev);
    let config = Arc::new(loaded.config);

    let limits = StreamLimits::from_config(&config);
    let streams = Arc::new(StreamRegistry::new(limits));
    let rooms = Arc::new(RoomService::new(streams.clone()));
    let consumption = Arc::new(ConsumptionTracker::new());
    let rtmp_status = Arc::new(RtmpStatus::new());
    let dlna = Arc::new(DlnaService::new(
        config.clone(),
        rooms.clone(),
        streams.clone(),
        consumption.clone(),
    ));

    let state = AppState {
        config: config.clone(),
        rooms: rooms.clone(),
        streams: streams.clone(),
        consumption,
        dlna: dlna.clone(),
        rtmp_status: rtmp_status.clone(),
        started_at: Instant::now(),
    };

    let rtmp_handle = rtmp::spawn_server(RtmpContext {
        config: config.clone(),
        room_service: rooms.clone(),
        stream_registry: streams.clone(),
        status: rtmp_status.clone(),
    })
    .await?;

    let reaper_handle = spawn_idle_reaper(config.clone(), rooms.clone(), streams.clone());
    let watchdog_handle = spawn_cast_watchdog(config.clone(), dlna.clone());

    let bind_addr = SocketAddr::from(([0, 0, 0, 0], config.server.port));
    let listener = TcpListener::bind(bind_addr).await.map_err(|err| {
        format!(
            "HTTP 服务启动失败，端口 {} 可能已被占用：{}",
            config.server.port, err
        )
    })?;
    info!("【HTTP】服务已启动 http://0.0.0.0:{}", config.server.port);

    let router = api::build_router(state);
    let serve_result = axum::serve(
        listener,
        router.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(shutdown_signal())
    .await;

    if let Some(handle) = rtmp_handle {
        handle.abort();
    }
    rtmp_status.set_listening(false);
    if let Some(handle) = reaper_handle {
        handle.abort();
    }
    if let Some(handle) = watchdog_handle {
        handle.abort();
    }
    serve_result.map_err(|err| -> Box<dyn Error + Send + Sync> { err.into() })
}

fn init_logging(dev: bool) {
    let filter = EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info"));
    if dev {
        let _ = tracing_subscriber::fmt()
            .with_env_filter(filter)
            .with_target(false)
            .try_init();
    } else {
        let _ = tracing_subscriber::fmt()
            .json()
            .with_env_filter(filter)
            .with_current_span(false)
            .with_span_list(false)
            .try_init();
    }
}

fn spawn_idle_reaper(
    config: Arc<Config>,
    rooms: Arc<RoomService>,
    streams: Arc<StreamRegistry>,
) -> Option<JoinHandle<()>> {
    let idle_threshold = config.livebridge.rooms.auto_remove_idle_ms;
    if idle_threshold <= 0 {
        info!("【房间】自动回收已关闭（livebridge.rooms.auto-remove-idle-ms<=0）");
        return None;
    }
    let interval = config.livebridge.rooms.reap_interval_ms.max(1000) as u64;
    info!(
        "【房间】自动回收已启用 空闲阈值={}ms 扫描间隔={}ms",
        idle_threshold, interval
    );
    Some(tokio::spawn(async move {
        let mut ticker = tokio::time::interval(Duration::from_millis(interval));
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        ticker.tick().await;
        loop {
            ticker.tick().await;
            let now = error::now_millis();
            service::reaper::sweep(&rooms, &streams, idle_threshold, now);
        }
    }))
}

fn spawn_cast_watchdog(config: Arc<Config>, dlna: Arc<DlnaService>) -> Option<JoinHandle<()>> {
    let recovery = config.livebridge.dlna.recovery.clone();
    if !recovery.enabled {
        info!("【DLNA】投屏中断自动恢复已关闭（livebridge.dlna.recovery.enabled=false）");
        return None;
    }
    let interval = recovery.check_interval_ms.max(1000) as u64;
    info!(
        "【DLNA】投屏中断自动恢复已启用 无消费阈值={}ms 巡检间隔={}ms",
        recovery.consume_timeout_ms, interval
    );
    Some(tokio::spawn(async move {
        let mut ticker = tokio::time::interval(Duration::from_millis(interval));
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        ticker.tick().await;
        loop {
            ticker.tick().await;
            dlna.recover_stalled_casts().await;
        }
    }))
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut signal) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        {
            signal.recv().await;
        }
    };
    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();
    tokio::select! {
        _ = ctrl_c => {}
        _ = terminate => {}
    }
    info!("收到退出信号，正在关闭服务…");
}
