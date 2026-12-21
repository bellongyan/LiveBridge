# LiveBridge

[![Rust](https://img.shields.io/badge/Rust-2021-orange?logo=rust&logoColor=white)](https://www.rust-lang.org) [![Tokio](https://img.shields.io/badge/Tokio-1.x-blue)](https://tokio.rs) [![Axum](https://img.shields.io/badge/Axum-0.8-6DB33F)](https://github.com/tokio-rs/axum)

单进程本地直播服务器。RTMP / WebSocket 推流进来，浏览器和局域网电视就能看。

- 一个二进制，一条命令。服务端不需要数据库、Nginx、ffmpeg，也不转码。
- HTTP-FLV 延迟 1~3 秒，HLS 兜底兼容 Safari 与老设备。
- 房间、流、切片全在内存，重启即清空。
- 自带管理控制台、播放页、投屏台，以及一个把浏览器标签页推成直播的扩展。

```mermaid
flowchart LR
    OBS["OBS / ffmpeg"] -->|"RTMP :1935"| IN["接入层<br/>Tokio RTMP · Axum WebSocket"]
    EXT["浏览器扩展"] -->|"WS :8080"| IN
    IN --> CORE["LiveStream<br/>GOP 缓存 · 广播"]
    CORE --> FLV["HTTP-FLV"] --> B["浏览器 flv.js"]
    CORE --> HLS["HLS 切片<br/>内存 TS"] --> S["Safari / hls.js"]
    API["REST API<br/>房间 · 健康 · 投屏"] --> CORE
    API -->|"SSDP + SOAP"| TV["局域网电视"]
    TV -.->|"回拉地址"| FLV
    TV -.-> HLS
```

Rust · Tokio · Axum。FLV、MPEG-TS、AMF0、SSDP、SOAP 都是手写实现。

## 快速开始

需要 Rust 工具链（stable，1.80+；开发环境为 1.100）。

```bash
cargo build --release
./target/release/livebridge
```

建一个房间，拿到推流密钥：

```bash
curl -X POST localhost:8080/api/rooms -H 'Content-Type: application/json' -d '{"name":"demo"}'
```

推一段测试画面（`KEY` 换成上一步返回的 `streamKey`）：

```bash
ffmpeg -re -f lavfi -i testsrc2=size=1280x720:rate=30 \
  -f lavfi -i sine=frequency=440:sample_rate=44100 \
  -c:v libx264 -preset veryfast -tune zerolatency -g 60 -pix_fmt yuv420p \
  -c:a aac -f flv rtmp://localhost:1935/live/KEY
```

打开 `http://localhost:8080/player.html?key=KEY` 看画面。

OBS 同理：服务器 `rtmp://localhost:1935/live`，串流密钥填 `KEY`，视频 H.264、音频 AAC。
关键帧间隔设 2 秒——它决定 HLS 切片粒度，也决定新观众多久出画。

## 界面

| 地址 | 用途 |
| --- | --- |
| `/console.html` | 建房、改名、换密钥、删除、复制播放地址 |
| `/player.html` | flv.js / HLS 播放，显示分辨率、帧率、缓冲时长 |
| `/cast.html` | 把流拖到局域网电视上 |

数据只在内存里，重启即清空。直播中可以改名，但不能换密钥——那会让推流端和观众瞬间失联。

## 推流

| 通道 | 地址 | 适用 |
| --- | --- | --- |
| RTMP | `rtmp://host:1935/live/{key}` | OBS、ffmpeg、硬件编码器 |
| WebSocket | `ws://host:8080/ws/publish/{key}` | 浏览器扩展、自研脚本 |

两条通道共用同一套规则：key 匹配 `[A-Za-z0-9_-]{4,64}`；一个 key 同时只接受一路推流；
未注册的 key 默认自动建房；30 秒收不到数据就断开。

字节格式、时间戳基准、序列头顺序见 [docs/INGEST.md](docs/INGEST.md)。
服务端不转码也不重封装，格式错一位播放端就是黑屏。

### 标签页直播扩展

`extension/` 是一个免构建的 MV3 扩展，Chrome 与 Edge 通用：
`chrome://extensions` → 开发者模式 → 加载已解压的扩展程序 → 选 `extension/`。

点图标选房间即可直播当前标签页，服务地址会在局域网里自动扫描，也可以手动填。支持多标签页同时直播。勾选采集声音后走 AAC-LC，
编码器不支持时降级为纯视频并说明原因。

管线是 `tabCapture → canvas 定时重绘 → WebCodecs → FLV tag → WebSocket`。
实现细节与调试方法见 [extension/README.md](extension/README.md)。

## 投屏

`/cast.html` 左侧是流、右侧是局域网设备，从流的右侧拖到设备即投屏，点连线断开。

服务端做 SSDP 发现，只保留真正的 MediaRenderer，再用 UPnP `SetAVTransportURI` + `Play` 把播放地址推过去。
默认推 HTTP-FLV，设备不认就切 HLS。推送地址必须是局域网 IP，多网卡选错时用 `livebridge.dlna.public-base-url` 写死。

投屏后服务端会持续检查设备是否还在消费数据：FLV 看设备 IP 对应的连接有没有在收帧，HLS 看设备 IP 最近有没有拉切片。
超出阈值没有消费且设备可达时，自动重新下发投屏指令，电视掉 WiFi 重连后不需要人工断开再连。
电视端手动停止播放也会被当作中断自动恢复；要真正结束投屏请点页面上的「断开」。

能否播放取决于设备：本服务只负责把地址推过去并让它开始播。

## 配置

默认值见根目录 `application.yml`（可选文件，删掉也能按内置默认值启动），配置项定义在 `src/config.rs`。常改的几项：

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `server.port` | `8080` | HTTP / WebSocket / FLV / HLS |
| `livebridge.rtmp.port` | `1935` | RTMP 推流端口 |
| `livebridge.rtmp.accept-unknown-stream-keys` | `true` | 未注册 key 自动建房，生产建议关掉 |
| `livebridge.hls.target-duration-ms` | `4000` | 切片目标时长，实际在其后的关键帧处切断 |
| `livebridge.flv.gop-cache-max-bytes` | `8 MB` | 新观众秒开能回退多久 |
| `livebridge.flv.max-pending-bytes` | `4 MB` | 单个观众积压上限，超出后丢帧保护 |
| `livebridge.rooms.auto-remove-idle-ms` | `600000` | 自动建的房空闲多久后回收 |
| `livebridge.dlna.public-base-url` | 空 | 推给电视的地址前缀 |
| `livebridge.dlna.recovery.enabled` | `true` | 投屏中断后自动重新投送 |
| `livebridge.dlna.recovery.consume-timeout-ms` | `15000` | 多久没有数据消费判定为中断 |
| `livebridge.dlna.recovery.flv-active-window-ms` | `8000` | FLV 连接多久没写出数据不再算消费 |

任意配置项都可用命令行 `--key=value` 覆盖：

```bash
./target/release/livebridge --server.port=9000 --livebridge.rtmp.port=1936 --dev
```

默认输出单行 JSON 日志；`--dev`（或兼容旧参数 `--spring.profiles.active=dev`）切换为人类可读格式。
日志级别可用 `RUST_LOG` 控制，例如 `RUST_LOG=livebridge=debug`。

## API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST / GET | `/api/rooms` | 建房 / 列表 |
| GET / PUT / DELETE | `/api/rooms/{roomId}` | 查询 / 改名换密钥 / 关闭并踢流 |
| GET | `/live/{key}.flv` | HTTP-FLV 长连接 |
| GET | `/hls/{key}.m3u8` · `/hls/{key}/{seq}.ts` | HLS 播放列表与切片 |
| WS | `/ws/publish/{key}` | WebSocket 推流 |
| GET | `/api/dlna/devices` · `/api/dlna/info` | 设备列表 / 本机局域网地址 |
| POST | `/api/dlna/scan` · `/cast` · `/stop` | 扫描 / 投屏 / 断开 |
| GET | `/health` | 分组状态，RTMP 未监听时返回 503 |

错误响应统一是 `{code, message, status, timestamp}`，例如 `STREAM_OFFLINE`、`ROOM_LIVE`、`DLNA_DEVICE_ERROR`。

## 设计与限制

- **不转码**：RTMP 消息体与 FLV tag body 同构，只补 tag 头就广播，同时喂给 TS 切片。
  代价是只有 H.264 + AAC 能进 HLS，其它编码仅 FLV 透传。
- **内存态**：停流即释放 GOP 缓存，切片保留到删房，自动建的房空闲 10 分钟后回收。手工建的房不会被自动删除。
- **单机**：实例之间不共享流，水平扩展需要自己做流路由。
- **无鉴权**：没有 token 与签名校验，只适合本机和内网。
- **观众数只统计 HTTP-FLV**：HLS 是短连接轮询，无法准确计数。
- **DLNA 靠数据消费判断健康**：不订阅设备事件，全靠「设备 IP 是否还在拉流 + `GetTransportInfo` 探测」，
  因此电视端手动暂停/停止也会触发自动恢复；要结束投屏请点「断开」。
- **单二进制**：静态页面通过 `rust-embed` 打进可执行文件，`cargo build --release` 直接产出
  `target/release/livebridge`，运行时没有外部依赖。

## 测试

```bash
cargo test                                # 49 项
node --test extension/test/*.test.mjs     # 19 项
```

没有 ffmpeg 或电视也能跑协议层测试：`tests/` 下有 AMF0、HLS/TS 结构、房间并发与回收、FLV 订阅隔离、
以及用本地假设备跑的 DLNA SOAP 协议测试。

## 排查

| 现象 | 原因 |
| --- | --- |
| `NetStream.Publish.BadName` | key 未注册且关闭了自动建房，或该 key 已有推流端 |
| FLV 返回 404 `STREAM_OFFLINE` | 推流已断开，或 URL 里的 key 写错 |
| 请求 200 但画面黑屏 | 编码不是 H.264，或推流端没发序列头 |
| HLS 一直 404 `HLS_NOT_READY` | 首个切片要等目标时长且遇到关键帧，推流 4~8 秒后再试 |
| 有画面没声音 | 音频不是 AAC，或没发音频序列头 |
| 投屏扫不到设备 | 电视没开 DLNA，或不在同一网段（访客 Wi-Fi 会隔离组播） |
| 投屏报 502 | 设备拒绝该格式，UPnP 701 / 714，换 HLS 或 FLV 再试 |

## 许可

示例工程，可自由修改使用。
