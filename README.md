# LiveBridge

本地直播后端服务：**RTMP 推流接入 → HTTP-FLV 低延迟分发 → HLS 兼容兜底**，纯 Java 实现，单进程、单命令启动、全部状态驻留内存。

- HTTP-FLV 端到端延迟通常 **1~3 秒**（延迟只取决于推流端 GOP 与网络，服务端不做任何缓冲/转码）
- HLS 作为兼容性兜底，延迟 6~15 秒，供 iOS Safari、老旧设备或不支持 MSE 的场景使用
- 不依赖数据库、Redis、Docker、Nginx、ffmpeg 等任何外部组件；`java -jar` 直接启动

---

## 1. 特性

| 能力 | 说明 |
| --- | --- |
| RTMP 推流接入 | 自研 Netty 服务端，支持简单握手、Chunk 拆包、AMF0 命令、Set Chunk Size、扩展时间戳，兼容 OBS / ffmpeg |
| WebSocket 推流接入 | `ws://host:8080/ws/publish/{key}`，专供**浏览器扩展**（扩展无法建 TCP，说不了 RTMP） |
| 标签页直播扩展 | `extension/` 下自带一个可加载的 MV3 扩展：Chrome/Edge 一键直播当前标签页 |
| HTTP-FLV 分发 | 推送式长连接，GOP 缓存秒开，慢客户端丢帧保护，单路流支持多观众 |
| HLS 兜底 | 自研 MPEG-TS 复用器（PAT/PMT/PES/PCR/CRC32）+ 关键帧对齐切片，内存切片不落盘 |
| 房间管理 | 内存 CRUD，自动生成/校验 stream_key，删除房间同时踢流 |
| 管理控制台 | `/console.html` 可视化增删改直播间，改名/换密钥、复制四种地址、实时状态 |
| DLNA 投屏 | SSDP 发现局域网电视/音箱，UPnP AVTransport 推送，可视化连线配置台（`/cast.html`） |
| 健康检查 | `/health` 返回 RTMP/HTTP/流/观众等分组状态，异常时返回 503 |
| 结构化日志 | 默认输出单行 JSON（logstash 格式），`dev` profile 切换为人类可读 |
| Java 25 | 虚拟线程、ScopedValue、record、模式匹配 switch |

---

## 2. 架构

```
                       ┌──────────────────────────────────────────────────────┐
  OBS / ffmpeg         │                     LiveBridge (JVM)                 │
  ─────────────┐       │                                                      │
               │ RTMP  │  ┌────────────┐   ┌──────────────┐   ┌────────────┐  │
               └──────►│  │ RTMP 接入层 │──►│ LiveStream   │──►│ FLV 封装    │  │
                :1935  │  │ Netty      │   │ (内存中枢)    │   │ + GOP 缓存  │  │
                       │  │ 握手/Chunk  │   │              │   └─────┬──────┘  │
                       │  │ AMF0 命令   │   │              │         │         │
                       │  └────────────┘   │              │   ┌─────▼──────┐  │
                       │                   │              │──►│ HTTP-FLV   │──┼──► 浏览器
                       │                   │              │   │ :8080 长连接│  │    flv.js
                       │                   │              │   └────────────┘  │
                       │                   │              │   ┌────────────┐  │
                       │                   │              │──►│ TS 复用     │  │
                       │                   │              │   │ + HLS 切片  │──┼──► 浏览器
                       │                   └──────────────┘   └────────────┘  │    / Safari
                       │                                                      │
                       │  ┌───────────────────────────────────────────────┐   │
                       │  │ REST 层 (WebFlux / Reactor Netty :8080)        │   │
                       │  │ /api/rooms  /health  /live/*.flv  /hls/*      │   │
                       │  └───────────────────────────────────────────────┘   │
                       └──────────────────────────────────────────────────────┘
```

一条推流进来后，音视频消息**只做一次封装**，同时喂给 FLV 广播和 TS 切片，没有转码、没有落盘、没有额外进程。

---

## 3. 环境要求

| 组件 | 版本 | 说明 |
| --- | --- | --- |
| JDK | **25**（`javac 25` / `java 25`） | 使用了虚拟线程、ScopedValue 等 Java 25 正式特性，无需 `--enable-preview` |
| Maven | 3.9+ | 构建 fat jar |
| 推流端 | ffmpeg 6+ 或 OBS 29+ | 仅测试推流时需要 |
| 播放端 | Chrome / Edge / Firefox（MSE） | HTTP-FLV 依赖 MSE，需要 flv.js；Safari 可直接播 HLS |

确认环境：

```bash
java -version   # 应输出 25.x
mvn -v
```

---

## 4. 快速开始

### 4.1 构建

```bash
mvn clean package
```

产物：`target/livebridge.jar`（可执行 fat jar，约 27MB，内含全部依赖）。

> 只想编译不跑测试：`mvn clean package -DskipTests`

### 4.2 启动

```bash
java -jar target/livebridge.jar
```

启动成功后日志（JSON 格式，已格式化展示）：

```json
{"level":"INFO","msg":"Netty started on port 8080 (http)"}
{"level":"INFO","msg":"【RTMP】服务已启动 0.0.0.0:1935 推流地址 rtmp://localhost:1935/live/{streamKey}"}
{"level":"INFO","msg":"Started LiveBridgeApplication in 4.1 seconds"}
```

想看人类可读日志：

```bash
java -jar target/livebridge.jar --spring.profiles.active=dev
```

### 4.3 创建直播间，拿到 stream_key

```bash
curl -X POST http://localhost:8080/api/rooms \
  -H "Content-Type: application/json" \
  -d '{"name":"我的直播间"}'
```

```json
{
  "roomId": "0a3a68e01490",
  "name": "我的直播间",
  "streamKey": "RyL49h5qS3HFFkrw",
  "online": false,
  "viewerCount": 0,
  "rtmpUrl": "rtmp://localhost:1935/live/RyL49h5qS3HFFkrw",
  "flvUrl": "http://localhost:8080/live/RyL49h5qS3HFFkrw.flv",
  "hlsUrl": "http://localhost:8080/hls/RyL49h5qS3HFFkrw.m3u8"
}
```

也可以指定 stream_key：`-d '{"name":"测试","streamKey":"testkey01"}'`

### 4.4 推流

**ffmpeg（推荐用来验证，零配置）**

```bash
ffmpeg -re \
  -f lavfi -i "testsrc2=size=1280x720:rate=30" \
  -f lavfi -i "sine=frequency=440:sample_rate=44100" \
  -c:v libx264 -preset veryfast -tune zerolatency \
  -g 60 -keyint_min 60 -sc_threshold 0 -pix_fmt yuv420p \
  -c:a aac -b:a 128k -ar 44100 \
  -f flv rtmp://localhost:1935/live/RyL49h5qS3HFFkrw
```

推摄像头/屏幕：

```bash
# macOS 摄像头
ffmpeg -re -f avfoundation -i "0:0" -c:v libx264 -preset veryfast -tune zerolatency -g 60 -f flv rtmp://localhost:1935/live/{stream_key}
# Windows 屏幕
ffmpeg -re -f gdigrab -framerate 30 -i desktop -c:v libx264 -preset veryfast -tune zerolatency -g 60 -f flv rtmp://localhost:1935/live/{stream_key}
```

> `-g 60` 很关键：关键帧间隔决定 HLS 切片粒度（也决定新观众秒开的等待时间）。30fps 下 `-g 60` 即 2 秒一个关键帧。

**想自己写推流端（含浏览器扩展）？** 协议细节、FLV tag 结构、WebCodecs 封装示例都在
[docs/INGEST.md](docs/INGEST.md)。

**OBS**

| 配置项 | 值 |
| --- | --- |
| 服务 | 自定义 |
| 服务器 | `rtmp://localhost:1935/live` |
| 串流密钥 | `{stream_key}`（注意：不要再带 `/live/` 前缀） |
| 输出模式 | 高级 → 编码器 x264，关键帧间隔 `2`（秒），CPU 预设 `veryfast`，Profile `main` |
| 音视频 | 视频编码 H.264，音频编码 AAC |

### 4.5 播放

**浏览器测试页（最简单）**

```
http://localhost:8080/player.html?key={stream_key}
```

页面内置 flv.js（CDN）与 HLS 播放切换，还能看到分辨率、码率、缓冲时长。

**自己写页面（flv.js 标准用法）**

```html
<script src="https://cdn.jsdelivr.net/npm/flv.js@1.6.2/dist/flv.min.js"></script>
<video id="v" controls autoplay muted></video>
<script>
  const player = flvjs.createPlayer({
    type: 'flv',
    url: 'http://localhost:8080/live/RyL49h5qS3HFFkrw.flv',
    isLive: true,
    hasAudio: true,
    hasVideo: true
  }, {
    enableStashBuffer: false,   // 关闭缓冲，降低延迟（关键参数）
    stashInitialSize: 128
  });
  player.attachMediaElement(document.getElementById('v'));
  player.load();
  player.play();
</script>
```

**HLS 地址**（Safari 直接打开，或 Chrome 引入 hls.js）

```
http://localhost:8080/hls/{stream_key}.m3u8
```

**命令行验证**

```bash
# 拉 FLV 存文件，8 秒后自动停止
curl --max-time 8 -o out.flv http://localhost:8080/live/{stream_key}.flv
# 用 ffplay 直接播放 FLV（延迟约 1~2 秒）
ffplay -fflags nobuffer -flags low_delay http://localhost:8080/live/{stream_key}.flv
```

### 4.6 投屏到电视 / 音箱（DLNA）

打开 **投屏台**：

```
http://localhost:8080/cast.html
```

界面左边是直播间、右边是局域网内的 DLNA 设备：

```
┌──────────────────────────────┐        ┌──────────────────────────────┐
│ 视频流  3                     │        │ DLNA 播放设备  2              │
│ ┌────────────────────────┐   │        │   ┌────────────────────────┐ │
│ │ 客厅 · 主摄   ● 直播中  │ ●─┼────────┼─● │ 客厅电视                │ │
│ │ cam01  观众 2 人       │   │  连线   │   │ Samsung · Q80          │ │
│ └────────────────────────┘   │        │   │ ▶ 客厅 · 主摄 · HLS     │ │
│ ┌────────────────────────┐   │        │   └────────────────────────┘ │
│ │ 书房 · 屏幕共享  未推流 │ ○ │        │   ┌────────────────────────┐ │
│ └────────────────────────┘   │        │   │ 卧室音箱（空闲）        │ │
└──────────────────────────────┘        └──────────────────────────────┘
```

- **在左侧卡片右侧 1/3 的区域按住，拖到右侧设备卡片上松手**，即建立连线并把流推过去
  （不用精确对准边缘那个小圆点，整块右三分之一都是拖拽热区）；
- 点击连线（或设备卡片上的「断开」）可停止投屏；
- 页面顶部可选「推送地址」（本机局域网 IP）和「投送格式」，默认 HTTP-FLV；
- 设备列表 30 秒自动刷新，进入页面会自动扫描一次。

命令行等价操作：

```bash
# 发现设备
curl -X POST http://localhost:8080/api/dlna/scan

# 把 cam01 投到指定设备（udn 从 /api/dlna/devices 拿）
curl -X POST http://localhost:8080/api/dlna/cast \
  -H "Content-Type: application/json" \
  -d '{"udn":"uuid:xxx","streamKey":"cam01","format":"flv","host":"192.168.1.8"}'

# 断开
curl -X POST http://localhost:8080/api/dlna/stop \
  -H "Content-Type: application/json" -d '{"udn":"uuid:xxx"}'
```

> **默认格式是 HTTP-FLV**（低延迟，且实测多数投屏接收端都吃这个）。
> 如果设备无反应，把页面顶部格式切成 HLS 再试 —— 少数设备只认 m3u8。
> 两者都不行的话，通常是该设备只支持 MP4/TS 点播，属于设备能力限制。

### 4.7 直播浏览器标签页（Chrome / Edge 扩展）

`extension/` 目录里是一个可直接加载的 MV3 扩展：点一下图标，就能把当前标签页推成直播流。

1. `chrome://extensions` → 打开开发者模式 → **加载已解压的扩展程序** → 选 `extension/`
2. 切到要直播的标签页 → 点扩展图标 → 选直播间 → **开始直播当前标签页**
3. 播放：`http://localhost:8080/player.html?key={stream_key}`

链路是 `tabCapture → WebCodecs(H.264) → FLV tag → WebSocket`，不依赖任何外部程序。
安装、调试与改代码的注意事项见 [extension/README.md](extension/README.md)。

### 4.8 管理控制台（增删改直播间）

打开 `http://localhost:8080/console.html`：

| 能力 | 说明 |
| --- | --- |
| 新建 | 填名称即可，密钥留空则随机 16 位；也可自己指定 |
| 改名 | 行内点「编辑」直接改，回车保存、Esc 取消，**直播中也能改** |
| 换密钥 | 同一个编辑框；**直播中禁止**（会让推流端与观众瞬间失联），先停流再改 |
| 删除 | 二次确认；删除会同时踢掉推流、收尾 HLS、断开 FLV 观众 |
| 复制地址 | 每行都有 FLV / HLS / RTMP 一键复制，另有「播放」直达播放页 |
| 状态 | 直播中/离线、已播时长、观众数，每 3 秒自动刷新（编辑时暂停，不会把输入框刷掉） |

> 数据只在内存里，服务重启就清空——这是刻意的设计，没有引入数据库。

---

## 5. 配置项（`application.yml`）

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `server.port` | `8080` | HTTP/REST/FLV/HLS 端口 |
| `livebridge.rtmp.port` | `1935` | RTMP 推流端口 |
| `livebridge.rtmp.app-name` | `live` | 推流地址中的应用名（`/live/` 部分） |
| `livebridge.rtmp.accept-unknown-stream-keys` | `true` | 允许未注册的 stream_key 直接推流（自动建房，便于自测）；生产建议设 `false` |
| `livebridge.rtmp.publish-idle-timeout-ms` | `30000` | 推流端 30 秒无任何媒体包则判定掉线并断开，`0` 表示不检查 |
| `livebridge.flv.max-pending-bytes` | `4194304` | 单个 FLV 观众允许积压的字节上限，超出后丢非关键帧/清空重对齐 |
| `livebridge.flv.gop-cache-max-bytes` | `8388608` | GOP 缓存上限，决定新观众"秒开"能回退多久 |
| `livebridge.hls.enabled` | `true` | 是否生成 HLS |
| `livebridge.hls.target-duration-ms` | `4000` | 切片目标时长（实际在之后第一个关键帧处切断） |
| `livebridge.hls.playlist-size` | `6` | m3u8 中保留的切片数 |
| `livebridge.hls.segment-max-count` | `12` | 内存中保留的切片数上限 |
| `livebridge.http.public-base-url` | 空 | 对外地址前缀，空则按请求 Host 自动推断（放在反向代理后面时需要设置） |
| `livebridge.dlna.enabled` | `true` | 是否启用 DLNA 投屏 |
| `livebridge.dlna.scan-timeout-ms` | `3000` | SSDP 搜索等待设备响应的时长 |
| `livebridge.dlna.public-base-url` | 空 | 推给电视的媒体地址前缀；留空自动探测本机局域网 IPv4，多网卡选错时写死例如 `http://192.168.1.8:8080` |

命令行覆盖示例：

```bash
java -jar target/livebridge.jar --server.port=9000 --livebridge.rtmp.port=1936
```

---

## 6. 接口一览

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/rooms` | 创建直播间，返回 roomId + streamKey + 三个播放地址 |
| GET | `/api/rooms` | 直播间列表（含在线状态与观众数） |
| GET | `/api/rooms/{roomId}` | 查询单个直播间状态 |
| PUT | `/api/rooms/{roomId}` | 修改直播间（改名 / 换 stream_key，直播中禁止换 key） |
| DELETE | `/api/rooms/{roomId}` | 关闭直播间（踢流 + 释放内存） |
| GET | `/health` | 健康检查 |
| WS | `/ws/publish/{streamKey}` | WebSocket 推流接入（浏览器扩展用，见 [INGEST.md](docs/INGEST.md)） |
| GET | `/live/{streamKey}.flv` | HTTP-FLV 直播流（无限长响应） |
| GET | `/hls/{streamKey}.m3u8` | HLS 播放列表 |
| GET | `/hls/{streamKey}/{seq}.ts` | HLS 切片 |
| GET | `/api/dlna/devices` | DLNA 设备列表（含投屏状态），页面轮询用 |
| POST | `/api/dlna/scan` | 主动扫描局域网 DLNA 设备 |
| POST | `/api/dlna/cast` | 建立连线：把流推送到设备 |
| POST | `/api/dlna/stop` | 断开连线：停止设备播放 |
| GET | `/api/dlna/info` | 本机可选局域网地址与端口 |
| GET | `/console.html` | 直播间管理控制台（增删改 + 地址复制） |
| GET | `/player.html` | flv.js 播放测试页 |
| GET | `/cast.html` | DLNA 投屏连线配置台 |

完整请求/响应示例、错误码见 [docs/API.md](docs/API.md)。

---

## 7. 目录结构

```
src/main/java/io/livebridge/
├── LiveBridgeApplication.java        # 启动入口
├── api/                              # ① 接口层
│   ├── RoomController.java           #   房间 CRUD
│   ├── StreamController.java         #   HTTP-FLV / HLS 分发
│   ├── HealthController.java         #   健康检查
│   ├── DlnaController.java           #   DLNA 投屏接口
│   ├── ws/WebSocketIngestHandler.java #  WebSocket 推流接入（浏览器扩展）
│   ├── RoomView.java                 #   视图对象（拼装推流/播放地址）
│   ├── dto/CreateRoomRequest.java
│   └── error/                        #   ApiException + 全局异常处理
├── service/                          # ② 业务层
│   ├── RoomService.java              #   房间内存存储（roomId/streamKey 双索引）
│   └── StreamRegistry.java           #   streamKey -> LiveStream 注册表
├── domain/Room.java
├── stream/                           # ③ 流媒体处理层
│   ├── LiveStream.java               #   单流中枢：收包、GOP 缓存、广播、会话生命周期
│   ├── FlvTag.java                   #   FLV tag 封装
│   ├── FlvSubscriber.java            #   HTTP-FLV 订阅者（有界队列 + 关键帧重对齐）
│   ├── HlsStream.java                #   HLS 切片器（关键帧对齐、m3u8 生成）
│   ├── TsMuxer.java                  #   MPEG-TS 复用器（PAT/PMT/PES/PCR/CRC32）
│   ├── AvcConfig.java                #   AVCDecoderConfigurationRecord 解析（SPS/PPS）
│   └── AacConfig.java                #   AudioSpecificConfig 解析（ADTS 头）
├── rtmp/                             # ④ RTMP 协议层（Netty）
│   ├── RtmpServer.java               #   服务端启动/停止（SmartLifecycle）
│   ├── RtmpChannelInitializer.java   #   pipeline 装配
│   ├── RtmpHandshakeHandler.java     #   C0/C1/S0/S1/S2/C2 简单握手
│   ├── RtmpChunkDecoder.java         #   chunk 流 → 完整消息
│   ├── RtmpSessionHandler.java       #   connect/createStream/publish + 媒体包上抛
│   ├── RtmpWriter.java               #   出站消息 chunk 编码
│   ├── RtmpMessage.java
│   ├── RtmpMessageType.java
│   └── amf/Amf0.java                 #   AMF0 编解码
├── dlna/                             # ⑤ DLNA 投屏协议层
│   ├── SsdpDiscovery.java            #   SSDP 组播搜索（多网卡、去重）
│   ├── DeviceDescription.java        #   设备描述 XML 解析（含 XXE 防护）
│   ├── SoapClient.java               #   UPnP AVTransport SOAP 调用
│   ├── DidlLite.java                 #   DIDL-Lite 元数据（protocolInfo 决定能否播）
│   ├── NetworkAddresses.java         #   局域网 IPv4 探测（过滤虚拟网卡）
│   ├── DlnaService.java              #   设备缓存、投屏会话、并发扫描
│   └── DeviceView.java / CastSession.java
└── config/                           #   配置绑定、CORS、虚拟线程、trace 上下文

src/main/resources/
├── application.yml
├── logback-spring.xml                # JSON / dev 双模日志
└── static/
    ├── console.html                  # 直播间管理控制台（增删改）
    ├── player.html                   # flv.js 播放测试页
    └── cast.html                     # DLNA 投屏连线配置台

src/test/java/io/livebridge/
├── stream/HlsStreamTest.java         # TS/HLS 字节级校验
├── rtmp/amf/Amf0Test.java            # AMF0 往返编解码
├── dlna/DlnaProtocolTest.java        # 描述解析 / DIDL / SOAP 端到端（含假设备）
├── tools/RtmpTestPublisher.java      # 可复用的 RTMP 发布器（握手 + chunk 编码）
├── tools/RtmpPushClient.java         # 合成音视频推流（协议自测）
├── tools/Mp4FilePushClient.java      # 把 MP4 解封装后实时推流（RTMP / WebSocket 双通道）
├── tools/WsTagSink.java              # WebSocket 推流通道实现
└── tools/MockDlnaRenderer.java       # 模拟 DLNA 渲染器（无电视时自测投屏）

docs/
├── API.md                            # REST 接口文档
└── INGEST.md                         # 推流接入文档（RTMP 协议 / WebSocket / 浏览器扩展）

extension/                            # Chrome / Edge 标签页直播扩展（免构建，直接加载）
├── manifest.json
├── background.js                     # service worker：状态与调度
├── popup.html / popup.js / popup.css  # 配置面板
├── offscreen.html / offscreen.js     # 采集 + WebCodecs 编码 + FLV 封装 + WebSocket
└── README.md
```

---

## 8. 实现要点

### 8.1 RTMP 接入（Netty）

- **握手**：简单握手，回 S0(3) + S1(1536) + S2(1536)，丢弃 C2，完成后 handler 自移除。
- **Chunk 解码**：`fmt 0/1/2/3` 四种消息头、1~3 字节 basic header、`0xFFFFFF` 扩展时间戳、Set Chunk Size 动态跟随。
  采用"**先试探后提交**"：只有整块 payload 都在缓冲区里才推进状态并消费字节，否则回滚读指针，
  避免半包导致时间戳被重复累加（这是自研 chunk 解码最容易踩的坑）。
- **命令**：AMF0 解码 `connect` / `releaseStream` / `FCPublish` / `createStream` / `publish` / `deleteStream`，
  按 FMS 语义返回 `_result`、`onStatus(NetStream.Publish.Start)` 与 `StreamBegin`。
- 同一 `stream_key` 只允许一个推流源，重复推流返回 `NetStream.Publish.BadName`。

### 8.2 HTTP-FLV 低延迟设计

1. **零拷贝转发**：RTMP 的 8/9/18 号消息体与 FLV tag body 格式相同，只补 11 字节 tag header + 4 字节 PreviousTagSize，不解析、不转码。
2. **推送式 Publisher**：`FlvSubscriber` 同时实现 `Publisher` 与 `Subscription`，推流线程 `offer()` 入队后立即 drain 写出，不做轮询、不加缓冲。
3. **GOP 缓存秒开**：缓存最近一个关键帧起的帧序列与音视频序列头，新观众接入时先灌入这些数据，**第一帧就能解码**，不必等下一个关键帧。
4. **有界队列 + 关键帧重对齐**：单观众积压超过 `max-pending-bytes` 时丢弃非关键帧；连关键帧都放不下时清空积压从当前关键帧重新开始。既保护服务端内存，又不会让慢客户端把解码器彻底拖死。
5. **FLV 头/序列头顺序**：`FLV header → onMetaData → AVC sequence header → AAC sequence header → GOP`，顺序错了 flv.js 会直接黑屏。

### 8.3 HLS 切片

- 自研 TS 复用器：PAT(13 字节 section) + PMT(23 字节 section，H.264 `0x1B` / AAC `0x0F`) + 视频 PES(带 PCR、随机访问标志) + 音频 PES，CRC32 按 MPEG-2 多项式 `0x04C11DB7` 计算。
- H.264：AVCC（4 字节长度前缀）→ Annex-B（起始码），**每个关键帧前重写 SPS/PPS**，保证切片可独立解码。
- AAC：裸帧补 7 字节 ADTS 头（profile / 采样率索引 / 声道数来自 AudioSpecificConfig）。
- 切片策略：累计时长达到 `target-duration-ms` 后，**在下一个关键帧处切断**，切片必然以 IDR 开始；`#EXT-X-TARGETDURATION` 按真实最大切片时长向上取整。
- 切片全部在内存，`segment-max-count` 控制保留数量，不产生任何临时文件。

### 8.4 并发模型

| 环节 | 线程 | 说明 |
| --- | --- | --- |
| RTMP 收发与协议解析 | Netty IO 线程（`rtmp-io-*`） | 不做任何阻塞调用 |
| 媒体分发与切片 | 同上，在 `LiveStream` 的对象锁内 | 临界区只做内存拷贝与入队 |
| HTTP 请求 | Reactor Netty 事件循环 | 非阻塞 |
| 新观众初始数据组装 | **虚拟线程** | 最长 8MB 的 GOP 拷贝，避免占用事件循环 |
| 单元/集成测试、批处理 | 虚拟线程执行器 | `Executors.newVirtualThreadPerTaskExecutor()` |

### 8.5 Java 25 特性的落地位置

| 特性 | 位置 | 用途 |
| --- | --- | --- |
| **虚拟线程**（JDK 21 转正） | `ConcurrencyConfig` + `StreamController` | 每个 FLV 连接一个虚拟线程做初始数据组装；`spring.threads.virtual.enabled=true` |
| **ScopedValue**（JDK 25 转正，JEP 506） | `config/TraceContext` | 绑定一次 REST 请求的 traceId，随调用栈自动回收，比 ThreadLocal 更适合大量短生命周期任务 |
| **record** | 全项目 DTO / 配置 | `LiveBridgeProperties`、`RoomView`、`RtmpMessage`、`AvcConfig`… |
| **模式匹配 switch** | `Amf0.writeValue`、`LiveStream.onMedia` | 按类型分派，避免冗长的 `instanceof` 链 |
| **文本块 / `var` / 增强 for** | 局部 | 提升可读性 |

> **关于结构化并发（StructuredTaskScope）**：JDK 25 中它仍是 **preview API**（JEP 505），一旦使用就必须
> `--enable-preview` 编译并 `java --enable-preview -jar` 启动。本项目刻意**不使用**它，以保证"`java -jar` 零参数启动"
> 这条硬性要求；需要并发编排的地方用 `Mono.zip` / `Flux.merge` 与虚拟线程即可覆盖。若你的部署环境接受 preview 参数，
> 可以把 `StreamController` 里"取房间 + 取流 + 组装首包"三段改成 `StructuredTaskScope` 并发执行。

### 8.6 DLNA 投屏

一条连线在服务端是三次网络交互：

```
拖拽松手
  └─ SetAVTransportURI(InstanceID=0, CurrentURI=http://<局域网IP>:8080/hls/{key}.m3u8,
                        CurrentURIMetaData=<DIDL-Lite>)
  └─ Play(InstanceID=0, Speed=1)
  └─ （断开时）Stop(InstanceID=0)
```

几个容易踩的点，都在实现里处理了：

| 问题 | 处理方式 |
| --- | --- |
| **必须用局域网 IP** | `NetworkAddresses` 探测本机 IPv4，按 192.168/10.x/172.16-31 排序并过滤 VMware/WSL/VirtualBox 等虚拟网卡；页面可手动切换 |
| **多网卡发不出组播** | SSDP 对每块可用网卡分别 `setNetworkInterface` 后各发一轮，共 2 轮抗丢包 |
| **`ssdp:all` 会招来路由器** | 拿到 LOCATION 后统一解析设备描述，只保留 `deviceType` 为 `MediaRenderer` 且带 AVTransport 服务的设备（实测会把华为光猫的 IGD 正确过滤掉） |
| **描述 XML 来自网络** | 禁用 DTD 与外部实体，防 XXE |
| **`protocolInfo` 写错就黑屏** | DIDL 里按格式填 `application/vnd.apple.mpegurl` 或 `video/x-flv` |
| **串行拉描述会叠加超时** | 每台设备一个虚拟线程并发拉取，总等待封顶 5 秒 |
| **页面轮询把组播打爆** | 设备列表带 30 秒缓存，过期才后台刷新；两次自动扫描最小间隔 5 秒；手动扫描与后台扫描用同一把锁串行化 |

---

## 9. 延迟说明

| 环节 | 引入延迟 |
| --- | --- |
| 推流端编码缓冲 | 0.3~1s（`-tune zerolatency` + `-g 60` 可压到最低） |
| 服务端转发 | < 50ms（纯内存，无缓冲、无转码） |
| 网络 + 播放器解码 | 0.2~1s |
| **HTTP-FLV 合计** | **约 1~3s** |
| HLS | 切片 4s + 播放器回看 3 个切片 ≈ 6~15s |

想进一步降低 FLV 延迟：推流端 `-g 30`（1 秒一个关键帧）、下行关掉 `enableStashBuffer`、观众侧不要叠加中间代理的缓冲。

---

## 10. 测试

### 10.1 单元测试

```bash
mvn test
```

- `HlsStreamTest`：TS 数据必须是 188 整数倍、每个包以 `0x47` 开头、m3u8 目标时长/序号/ENDLIST 正确、无序列头时不切片。
- `Amf0Test`：命令与嵌套对象往返、LongString、null 编解码。
- `DlnaProtocolTest`：从嵌套 `MediaServer` 里提取 `MediaRenderer`、相对 controlURL 解析、非渲染器过滤、DOCTYPE 拒绝（XXE）、
  DIDL 转义与 protocolInfo，并用 JDK 内置 HttpServer 当假设备，断言真实发出的 SOAP 报文内容与 UPnP 错误码解析。

### 10.2 端到端自测（没有 ffmpeg 也能跑）

仓库自带一个 Java 版 RTMP 推流客户端，推送**结构合法**的 H.264/AAC 数据（内容随机，用于验证协议与封装，不看画面）：

```bash
# 1) 启动服务
java -jar target/livebridge.jar

# 2) 编译测试代码并拿到依赖 classpath
mvn -q test-compile dependency:build-classpath -Dmdep.outputFile=cp.txt

# 3) 推流 30 秒（Linux/macOS 用 : 分隔，Windows 用 ; 分隔）
java -cp "target/classes:target/test-classes:$(cat cp.txt)" \
  io.livebridge.tools.RtmpPushClient --key=testkey01 --seconds=30

# 4) 另开终端验证分发
curl --max-time 8 -o out.flv http://localhost:8080/live/testkey01.flv
curl http://localhost:8080/hls/testkey01.m3u8
```

本次开发环境（JDK 25.0.2 / Windows）的实测结果：

| 校验项 | 结果 |
| --- | --- |
| FLV 文件头 | 签名 `FLV`、版本 1、flags `0x05`（音视频双轨）、dataOffset 9 |
| FLV tag | 443 个 tag（294 视频 / 148 音频 / 1 脚本），`PreviousTagSize` 异常 0 处，时间戳连续 0→15576ms |
| m3u8 | `#EXT-X-VERSION:3`、`TARGETDURATION:6`、6 个切片、结束追加 `#EXT-X-ENDLIST` |
| TS 切片 | 3389 个包全部 `0x47` 同步、PID 分布 0x0/0x100/0x101/0x1000、180 个 PCR 包、PAT/PMT CRC 校验通过 |
| 房间状态 | 推流后 `online=true`、`publishStartedAt`/`uptimeMs` 正确；断流后自动置为离线 |

### 10.3 DLNA 投屏自测（没有电视也能跑）

`MockDlnaRenderer` 会伪装成一台电视：响应 SSDP 组播、提供设备描述 XML、接收 SOAP 并把投屏地址打印出来。

```bash
# 终端 A：服务
java -jar target/livebridge.jar

# 终端 B：模拟电视
java -cp "target/classes;target/test-classes;$(cat cp.txt)" io.livebridge.tools.MockDlnaRenderer

# 终端 C：扫描 → 投屏
curl -X POST http://localhost:8080/api/dlna/scan
curl -X POST http://localhost:8080/api/dlna/cast -H "Content-Type: application/json" \
  -d '{"udn":"uuid:mock-renderer-0001","streamKey":"cam01","format":"hls","host":"192.168.1.8"}'
```

模拟端会打印：

```
[SSDP] 已响应 M-SEARCH from 192.168.1.8:60123 (ST=urn:schemas-upnp-org:device:MediaRenderer:1)
[HTTP] 已下发设备描述
[SOAP] "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI"
       ...<CurrentURI>http://192.168.1.8:8080/hls/cam01.m3u8</CurrentURI>...
>>> 收到投屏地址: http://192.168.1.8:8080/hls/cam01.m3u8
>>> 设备开始播放
```

本次实测：SSDP 从 3 块网卡都收到响应（其中一条是华为光猫的 IGD，被正确过滤）、设备描述解析成功、
`SetAVTransportURI` 与 `Play` 均按预期到达、推送地址 `http://192.168.94.8:8080/hls/cam01.m3u8` 用局域网 IP 可直接 `200` 拉取。

---

## 11. 已知限制

1. **单机单实例**：所有状态在内存，多实例之间不共享流；水平扩展需要自己做流路由。
2. **仅支持 H.264 + AAC**：HEVC/AV1、MP3 等只做 FLV 透传，不参与 HLS 封装（浏览器对 FLV 内的 HEVC 基本不支持）。
3. **不做鉴权**：没有 token / 签名校验，仅适合本机或内网使用；对公网开放前请自行加一层鉴权与限流。
4. **HLS 播放列表在断流后停止更新**：会补 `#EXT-X-ENDLIST`，但不会清理已结束的流对象（房间被删除时才回收）。
5. **观众数只统计 HTTP-FLV 连接**：HLS 观众是短连接轮询，无法准确计数，故不计入 `viewerCount`。
6. **RTMP 播放不支持**：`play` 命令会明确返回错误，播放请走 HTTP-FLV / HLS。
7. **DLNA 能否播放取决于设备**：多数电视只认 MP4/TS/HLS，不认 HTTP-FLV；本服务只负责"把地址推过去并让它开始播"，
   能否解码由电视决定。部分老设备会拒绝 HLS（错误码 701/714），此时只能改用机顶盒或支持 HLS 的播放器 App。
8. **DLNA 只做发现与推送**：不实现事件订阅（GENA），因此设备端的音量/进度/暂停状态不会回传；投放后若用户在电视上手动停止，
   页面仍显示连线，需手动点一次「断开」。

---

## 12. 排查

| 现象 | 排查方向 |
| --- | --- |
| ffmpeg 报 `Connection refused` | RTMP 端口没起来。检查启动日志是否有 `【RTMP】服务已启动`，或 1935 被占用 |
| ffmpeg 报 `Server error: NetStream.Publish.BadName` | stream_key 不存在且 `accept-unknown-stream-keys=false`，或该 key 已有推流端 |
| 推流成功但 `/live/*.flv` 返回 404 `STREAM_OFFLINE` | 推流已断开（看 `【直播】推流结束`），或 URL 里的 key 写错 |
| 页面黑屏但请求 200 | flv.js 需要 MSE；`enableStashBuffer` 未关闭时首帧会晚；确认视频编码是 H.264（不是 HEVC） |
| HLS 一直 404 `HLS_NOT_READY` | 首个切片要等 `target-duration` 且遇到关键帧才会生成，持续推流 4~8 秒后再试 |
| 投屏台扫不到任何设备 | 电视是否开启「投屏/DLNA/多屏互动」；是否同一网段（访客 Wi-Fi 会做 AP 隔离，挡住组播）；Windows 防火墙是否允许 Java 访问专用网络 |
| 扫到了设备但点连线报 502 | 看日志里的 UPnP 错误码：701 通常是设备不支持该格式/状态非法，714 是设备不支持该媒体类型 —— 换 `hls`/`flv` 再试 |
| 投屏成功但电视黑屏 | 电视多半不支持 HLS。先在浏览器打开 `http://<局域网IP>:8080/hls/{key}.m3u8` 确认地址本身可达，再考虑换设备或格式 |
| 电视打不开推送地址 | 推的是 `localhost` 或选错了网卡。看页面顶部「推送地址」是否为本机真实局域网 IP，必要时配置 `livebridge.dlna.public-base-url` |
| HLS 切片只有 0 字节 / 播放器报错 | 推流端没发 AVC sequence header（检查是否 `-c:v copy` 了非 H.264 流） |
| 日志刷 `Connection reset` | 观众强制断开属正常现象，已把 `reactor.netty.channel.FluxReceive` 调到 ERROR 降噪 |

查看当前所有流的状态：

```bash
curl -s http://localhost:8080/health | jq '.components.streams'
```

---

## 13. 许可

示例工程，可自由修改使用。
