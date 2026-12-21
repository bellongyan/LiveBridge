use serde::Deserialize;
use serde_yaml::Value;
use std::path::Path;

#[derive(Debug, Clone, Deserialize, Default)]
#[serde(default)]
pub struct Config {
    pub server: ServerConfig,
    pub livebridge: LiveBridgeConfig,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(default)]
pub struct ServerConfig {
    pub port: u16,
}

impl Default for ServerConfig {
    fn default() -> Self {
        Self { port: 8080 }
    }
}

#[derive(Debug, Clone, Deserialize, Default)]
#[serde(default, rename_all = "kebab-case")]
pub struct LiveBridgeConfig {
    pub rtmp: RtmpConfig,
    pub http: HttpConfig,
    pub flv: FlvConfig,
    pub hls: HlsConfig,
    pub dlna: DlnaConfig,
    pub rooms: RoomsConfig,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(default, rename_all = "kebab-case")]
pub struct RtmpConfig {
    pub enabled: bool,
    pub port: u16,
    pub app_name: String,
    pub boss_threads: usize,
    pub worker_threads: usize,
    pub accept_unknown_stream_keys: bool,
    pub publish_idle_timeout_ms: i64,
}

impl Default for RtmpConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            port: 1935,
            app_name: "live".to_string(),
            boss_threads: 1,
            worker_threads: 0,
            accept_unknown_stream_keys: true,
            publish_idle_timeout_ms: 30_000,
        }
    }
}

#[derive(Debug, Clone, Deserialize, Default)]
#[serde(default, rename_all = "kebab-case")]
pub struct HttpConfig {
    pub public_base_url: String,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(default, rename_all = "kebab-case")]
pub struct FlvConfig {
    pub max_pending_bytes: usize,
    pub gop_cache_max_bytes: usize,
}

impl Default for FlvConfig {
    fn default() -> Self {
        Self {
            max_pending_bytes: 4 * 1024 * 1024,
            gop_cache_max_bytes: 8 * 1024 * 1024,
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(default, rename_all = "kebab-case")]
pub struct HlsConfig {
    pub enabled: bool,
    pub target_duration_ms: i64,
    pub playlist_size: usize,
    pub segment_max_count: usize,
}

impl Default for HlsConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            target_duration_ms: 4000,
            playlist_size: 6,
            segment_max_count: 12,
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(default, rename_all = "kebab-case")]
pub struct DlnaConfig {
    pub enabled: bool,
    pub scan_timeout_ms: i64,
    pub public_base_url: String,
    pub recovery: RecoveryConfig,
}

impl Default for DlnaConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            scan_timeout_ms: 3000,
            public_base_url: String::new(),
            recovery: RecoveryConfig::default(),
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(default, rename_all = "kebab-case")]
pub struct RecoveryConfig {
    pub enabled: bool,
    pub consume_timeout_ms: i64,
    pub check_interval_ms: i64,
    pub retry_backoff_ms: i64,
    pub retry_max_backoff_ms: i64,
    pub retry_max_attempts: i32,
    pub flv_active_window_ms: i64,
}

impl Default for RecoveryConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            consume_timeout_ms: 15_000,
            check_interval_ms: 3000,
            retry_backoff_ms: 5000,
            retry_max_backoff_ms: 60_000,
            retry_max_attempts: 0,
            flv_active_window_ms: 8000,
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(default, rename_all = "kebab-case")]
pub struct RoomsConfig {
    pub auto_remove_idle_ms: i64,
    pub reap_interval_ms: i64,
}

impl Default for RoomsConfig {
    fn default() -> Self {
        Self {
            auto_remove_idle_ms: 600_000,
            reap_interval_ms: 30_000,
        }
    }
}

pub struct LoadedConfig {
    pub config: Config,
    pub dev: bool,
}

/// 加载配置：application.yml（可选）→ 命令行 `--key=value` 覆盖。
/// `--spring.profiles.active=dev` 与 `--dev` 保留为人类可读日志开关，兼容旧启动命令。
pub fn load(args: &[String]) -> Result<LoadedConfig, String> {
    let mut config_path = "application.yml".to_string();
    let mut dev = std::env::var("LIVEBRIDGE_DEV")
        .map(|v| v == "1" || v.eq_ignore_ascii_case("true"))
        .unwrap_or(false);
    let mut overrides: Vec<(String, String)> = Vec::new();

    for arg in args.iter().skip(1) {
        if arg == "--dev" {
            dev = true;
            continue;
        }
        let Some(rest) = arg.strip_prefix("--") else {
            continue;
        };
        let Some((key, value)) = rest.split_once('=') else {
            continue;
        };
        match key {
            "config" => config_path = value.to_string(),
            "spring.profiles.active" => {
                if value.split(',').any(|p| p.trim() == "dev") {
                    dev = true;
                }
            }
            _ => overrides.push((key.to_string(), value.to_string())),
        }
    }

    let mut doc = if Path::new(&config_path).exists() {
        let text = std::fs::read_to_string(&config_path)
            .map_err(|e| format!("读取配置文件 {} 失败: {}", config_path, e))?;
        serde_yaml::from_str::<Value>(&text)
            .map_err(|e| format!("配置文件 {} 解析失败: {}", config_path, e))?
    } else {
        Value::Mapping(Default::default())
    };
    if doc.is_null() {
        doc = Value::Mapping(Default::default());
    }

    for (key, raw_value) in overrides {
        let parsed = serde_yaml::from_str::<Value>(&raw_value)
            .unwrap_or_else(|_| Value::String(raw_value.clone()));
        set_dotted(&mut doc, &key, parsed)?;
    }

    let config: Config = serde_yaml::from_value(doc).map_err(|e| format!("配置项不合法: {}", e))?;
    Ok(LoadedConfig { config, dev })
}

fn set_dotted(doc: &mut Value, dotted_key: &str, value: Value) -> Result<(), String> {
    let parts: Vec<&str> = dotted_key.split('.').collect();
    if parts.iter().any(|p| p.is_empty()) {
        return Err(format!("非法配置项: {}", dotted_key));
    }
    let mut current = doc;
    for (index, part) in parts.iter().enumerate() {
        if !current.is_mapping() {
            *current = Value::Mapping(Default::default());
        }
        let map = current.as_mapping_mut().unwrap();
        let key = Value::String((*part).to_string());
        if index + 1 == parts.len() {
            map.insert(key, value);
            return Ok(());
        }
        if !map.contains_key(&key) {
            map.insert(key.clone(), Value::Mapping(Default::default()));
        }
        current = map.get_mut(&key).unwrap();
    }
    Ok(())
}
