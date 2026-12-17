# LiveBridge 标签页直播扩展（Chrome / Edge）

把**当前标签页**编码成 H.264，通过 WebSocket 推到 LiveBridge，实现"浏览器标签直播"。
Chrome 与 Edge 同为 Chromium 内核，**同一份代码、同一个目录**都能直接加载。

```
视频：tabCapture → MediaStream → <video> → canvas → VideoFrame
     → VideoEncoder(H.264 / avc) → EncodedVideoChunk → FLV video tag
音频：同一 MediaStream 的音轨 → MediaStreamTrackProcessor → AudioData
     → AudioEncoder(AAC-LC) → FLV audio tag（AF 00 / AF 01）
两者 → 同一个 WebSocket → ws://host:8080/ws/publish/{stream_key}
```

---

## 需要什么工具

| 需要 | 说明 |
| --- | --- |
| **Chrome 116+ / Edge 116+** | 依赖 offscreen document（109+）与 WebCodecs（94+），116 起 API 稳定 |
| **任意文本编辑器** | VS Code / Cursor / 记事本都行 |
| **不需要 Node / npm / 打包工具** | 这是原生 MV3 扩展，没有构建步骤，改完代码在扩展页点"重新加载"即可 |
| **不需要 Web Store 账号** | 开发者模式下"加载已解压的扩展程序"就能用 |

调试只需要浏览器自带的 DevTools，见文末。

---

## 安装（30 秒）

1. 打开 `chrome://extensions`（Edge 是 `edge://extensions`）
2. 右上角打开 **开发者模式**
3. 点 **加载已解压的扩展程序**，选择本目录 `extension/`
4. 固定到工具栏（拼图图标 → 图钉）

> 首次使用会弹权限确认：`tabCapture`（采集标签页）、`offscreen`（后台采集页）、
> `activeTab`（只在点击时访问当前标签页）、`storage`（保存地址/画质）。
> 另外为了扫描局域网，扩展声明了 **HTTP 主机权限**（`http://*/*`）：只用于
> `/health` 探测、读取房间列表和连接 WebSocket，不会把数据发往第三方。
> Chrome 142+ 的本地网络访问限制也依赖这个权限才能稳定工作。

## 使用

1. 先让 LiveBridge 跑起来，并有一个直播间（`POST /api/rooms`）
2. 切到要直播的那个标签页
3. 点扩展图标：插件会自动扫描局域网里的 LiveBridge，在「服务地址」下拉框里选一个
4. 选直播间 → 点「开始直播当前标签页」
5. 打开 `http://localhost:8080/player.html?key={stream_key}` 或投屏页验证

推流期间扩展图标上会显示红色 `LIVE` 徽标；停止后徽标消失。

### 服务地址与端口

- 端口默认 `8080`，可手动修改；选择地址后端口会自动同步成该地址的端口。
- 扫描范围：本机 `localhost`、当前标签页所在网段、找到的服务端自报的局域网地址、
  上次扫描过的网段和用过的地址。
- 打开弹窗时自动扫；改端口只做**快速探测**（本机 / 当前页面 / 上次地址），不会每次都扫整个网段。
  点「服务地址」右侧的 ↻ 才做完整扫描（没有线索时才会去扫 `192.168.1.0/24` 等常见网段）。
- 浏览器扩展不能发 UDP/组播，所以这里是 HTTP 探测（`/health` 里的 `service=livebridge`），
  不是 DLNA 那种广播发现。
- 扫不到时可以直接选「手动输入地址…」填 `http://192.168.1.8:8080`；填过一次之后，
  下次扫描会自动带上它的主机和网段。扫描结果会缓存 60 秒，避免每次打开弹窗都扫全网段。
- 如果服务在别的网段、且当前标签页也不是那个网段的页面，第一次请手动填一次地址
  （或先打开一次它的控制台页），之后扫描会自动带上那个网段。

### 多标签页同时直播

Chrome **只允许一个 offscreen document**，所以多路不是多开文档，而是在同一个文档里
按 `tabId` 维护多个会话（各有一套 采集流 → canvas → VideoEncoder → WebSocket）。

用法：切到标签页 A → 点图标 → 选一个房间 → 开始；再切到标签页 B → 点图标 →
选**另一个**房间 → 开始。徽标会从 `LIVE` 变成路数（`2`、`3`…）。

- 同一个标签页重复启动会被拒（它会提示「已经在直播中」）
- 一个房间只能有一路流，已被占用的房间在下拉框里是禁选的
- 停掉其中一路，其它路不受影响
- 关掉某个标签页，对应的那一路会自动收尾，不会留下僵尸流

---

## 目录结构

```
extension/
├── manifest.json      # MV3 清单：权限、popup、service worker
├── background.js      # service worker：状态机 + 调度（不做采集）
├── discovery.js       # 局域网扫描：/health 探测 + 网段推导
├── popup.html/css/js  # 配置面板：选服务/房间、画质、开始/停止、实时码率
├── offscreen.html     # 隐藏页面，承载 getUserMedia + WebCodecs + WebSocket
├── offscreen.js       # 采集 → 编码 → FLV 封装 → 发送（核心）
└── README.md
```

**为什么要有 offscreen document**：MV3 的 service worker 没有 DOM、没有 `getUserMedia`，
而且空闲 30 秒会被回收。把媒体管线放进 offscreen document，推流才能持续，
即使 service worker 被回收也不影响（它只负责状态与徽标）。

---

## 关键实现点（改代码前先看）

### 1. 必须自己定时出帧，不能直接读轨道

最反直觉的一条。`tabCapture` 的帧率由**画面变化**决定：页面一静止就完全不产帧。
实测一个静态页面 87 秒只出了 18 帧，中间断供 30 秒——后果是：

- HLS 切片必须落在关键帧上，没有帧就切不出片，播放列表卡在几片不动；
- FLV 时间戳出现几十秒的空洞，播放器直接放弃。

所以 `offscreen.js` 里把流挂到 `<video>` 上，用 `setInterval` 按固定帧率重绘到 canvas，
再用 `performance.now()` **自己造时间戳**。画面有没有变化都匀速出帧，时间轴才连续。

```js
video.srcObject = new MediaStream([videoTrack]);
await video.play();
setInterval(() => {
  context.drawImage(video, 0, 0, canvas.width, canvas.height);
  const frame = new VideoFrame(canvas, { timestamp: (performance.now() - startedAt) * 1000 });
  encoder.encode(frame, { keyFrame });
  frame.close();
}, 1000 / 30);
```

### 2. `avc: { format: 'avc' }` 不能省

```js
encoder.configure({
  codec: 'avc1.42E0' + level,   // level 按分辨率算，不能写死
  width, height, bitrate, framerate: 30,
  latencyMode: 'realtime',
  avc: { format: 'avc' }        // 长度前缀（AVCC），FLV 要的就是这个
});
```

`annexb`（起始码 `00 00 00 01`）是 MPEG-TS / Annex-B 用的，塞进 FLV 会花屏或只有第一帧。
`level` 也不能写死：`1E` 是 Level 3.0，只够 720×576，1080p 会被编码器直接拒绝。

### 2. 序列头必须先发

`VideoEncoder` 在第一帧的 `metadata.decoderConfig.description` 里给出
AVCDecoderConfigurationRecord（SPS/PPS）。它是**独立的一条消息**，必须在第一帧之前发：

```js
if (meta?.decoderConfig?.description) sendVideoConfig(meta.decoderConfig.description);
```

没发序列头 → 服务端不会生成 HLS（HTTP-FLV 能透传但浏览器解不出来）。

### 3. 时间戳单位是微秒

`chunk.timestamp` 是**微秒**，服务端要毫秒，所以 `chunk.timestamp / 1000`。
写成原值会让播放速度变成 1000 倍。

### 4. 关键帧每 2 秒一次

```js
const keyFrame = now - lastKeyframeAt >= 2000;
encoder.encode(frame, { keyFrame });
```

服务端的 GOP 缓存从最近的关键帧开始，这个间隔直接等于**新观众首次出画的等待时间**，
也决定 HLS 切片粒度。10 秒才一个关键帧，观众就要等 10 秒。

### 5. 背压

编码队列 `encoder.encodeQueueSize > 8` 时 `await sleep(8)`；发送端
`ws.bufferedAmount > 4MB` 时丢帧。不处理的话，慢网络下内存会一路涨到标签页被 OOM。

### 6. 标签页会被静音

勾选"采集标签页声音"后，Chrome 会把该标签页的音频输出重定向到采集流，本地就听不到了。
`offscreen.js` 里用 `AudioContext` 把它接回扬声器：

```js
const ctx = new AudioContext();
ctx.createMediaStreamSource(stream).connect(ctx.destination);
```

---

## 音频

服务端只认 **AAC**（SoundFormat=10），不转码。扩展里音频走两关：

1. `AudioEncoder.isConfigSupported({ codec: 'mp4a.40.2', sampleRate, numberOfChannels, bitrate })`
   是否支持。Chromium 各版本对 AAC 编码的支持不一样，且**只能出 Opus 的环境无法封进 FLV**；
2. 采样率/声道数以 `track.getSettings()` 为准，不能写死。

两关都过了才会真正推音频：编码器输出 `metadata.decoderConfig.description`（ASC）时先发
`AF 00 + ASC` 序列头，之后每个裸帧发 `AF 01 + 裸帧`。服务端靠 `packetType=0` 识别序列头并挂到 HLS。

任一关不过就**降级为纯视频**，并把原因显示在 popup 上（不是静默失败）：

```
标签页声音未能推流（已降级为纯视频）：编码器不支持 AAC-LC（48000Hz/2声道），只有 Opus 的环境无法封装进 FLV
```

字节格式详见 [推流接入文档](../docs/INGEST.md) 第 4.7 节。

> 静态页面演示、PPT 讲解这类场景纯视频就够；要有人声（会议、视频网站）才需要勾选。

---

## 调试

| 要看什么 | 怎么看 |
| --- | --- |
| popup 的日志 | 右键扩展图标 → 审查弹出内容 → Console |
| service worker 日志 | `chrome://extensions` → 本扩展 → 点 "Service Worker" |
| **采集/编码日志（最重要）** | `chrome://extensions` → 本扩展 → 点 "检查视图 offscreen.html" → Console |
| 推流是否真的成功 | `curl -s http://localhost:8080/api/rooms`，看 `online` 与 `viewerCount` |
| 画面是否正常 | `http://localhost:8080/player.html?key={stream_key}` |

常见问题：

| 现象 | 原因 |
| --- | --- |
| 点开始没反应，控制台报 `Extension has not been invoked` | 必须先点扩展图标（用户手势）再调 `tabCapture.getMediaStreamId` |
| `编码失败：The provided resolution ... exceeds the maximum coded area ... supported by the AVC level (3.0)` | 历史 bug：codec 写死成 Level 3.0，1080p 超出上限。现在会按分辨率自动选 level（720p→3.1，1080p→4.0），若仍报说明浏览器不支持该 level，降到 720p |
| `无法采集标签页` | 当前页是 `chrome://`、扩展商店、PDF 查看器等受保护页面，换普通网页 |
| 房间 `online=true` 但播放页黑屏 | 序列头没发或 `avc` 格式写成了 `annexb`；看 offscreen 控制台是否有 `编码失败` |
| 播放速度飞快/卡死 | 时间戳单位错了（微秒 vs 毫秒） |
| 连接 1008 关闭 | 同一个 stream_key 已经有推流端，先停旧的 |
| 切走标签页后画面不动 | 标签页在后台会被降频渲染，这是 Chrome 的行为；需要持续画面就保持该标签在前台 |

---

## 为什么固定用 H.264，不做 H.265

在本机（Windows + Edge）实测 `VideoEncoder.isConfigSupported`：

| codec 字符串 | 1280×720 | 1920×1080 |
| --- | --- | --- |
| `hvc1.1.6.L93.B0` | false | — |
| `hvc1.1.6.L120.B0` | — | false |
| `hev1.1.6.L93.B0` | false | — |
| `avc1.42E028` | true | true |

浏览器侧就没有 HEVC 编码能力，换编码器都无从谈起。即使换到有硬件 HEVC 编码的机器，
这条链路还有两个绕不过去的坎：

1. **FLV 装不下标准 HEVC**：标准 FLV 的 codec id 只有 7=AVC，HEVC 要走
   enhanced-FLV（`isExHeader=1` + FourCC `hvc1`），而 flv.js / hls.js 都不认，
   浏览器端会直接放不出来。
2. **HLS 侧要换 TS 里的 HEVC 封装**：stream_type 改 `0x24`，参数集要从 hvcC 里拆出
   VPS/SPS/PPS 前置到每个关键帧，播放端还得支持 HEVC。

要省带宽，实际更有效的是降分辨率 + 调码率（720p / 2.5 Mbps 已经够看 PPT 和操作演示），
而不是换编码格式。

---

## 已验证 / 未验证

- ✅ 扩展产出的**字节布局**（9 字节头 + FLV tag）已用等价的 Node 脚本打到真实服务验证：
  147 个视频 tag 全部通过服务端校验，HLS 正常生成。
- ⚠️ **音频链路**（`AudioEncoder` → `AF 00` 序列头 / `AF 01` 裸帧）已实现，字节格式与服务端
  `LiveStream.onAudio` 对齐，但尚未在真实浏览器里跑过 `ffprobe` 验证。首次使用请按
  [推流接入文档](../docs/INGEST.md) 第 6 节确认流里有 audio track。
- ✅ **多路会话逻辑**用桩环境实际驱动 `offscreen.js` 验证（14 项）：两个 tabId 各建一套
  编码器/WebSocket、重复启动被拒、停一路另一路继续出帧、全部停止后清空。
- ✅ **状态表**用桩环境驱动 `background.js` 验证（13 项）：徽标 `LIVE`/`2` 切换、
  房间占用互斥、按 tabId 查询、空闲后才关闭 offscreen 文档。
- ✅ **错误留存**（`extension/test/background.test.mjs`，4 项）：`state='error'` 后会话虽被删除，
  popup 仍能在 60s 内读到具体原因，超时自动失效；正常停止不产生错误；`warning`（音频降级）随会话保留。
  跑法：`node --test extension/test/background.test.mjs`。
- ✅ 服务端同时接两路流实测：`win01` / `win02` 双在线，切片 4.0s 稳定，日志 0 告警。
- ✅ JS 语法、manifest 合法性校验通过。
- ✅ **服务发现**（`extension/test/discovery.test.mjs`，5 项）：端口规范化、私网地址判定、
  网段推导、快速模式、常见网段兜底。
- ✅ 用 Chrome for Testing 151 实际加载扩展验证：自动扫描出本机地址、房间列表加载、
  改端口快速探测、手动地址切换，以及从扩展页连接局域网 `ws://` 推流地址。
- ⚠️ 未在真实浏览器里跑过完整点击流程（无头浏览器无法交互授权 tabCapture），
  首次加载如有报错，按上面"调试"表看 offscreen 控制台。

---

相关：[推流接入文档](../docs/INGEST.md) · [主 README](../README.md)
