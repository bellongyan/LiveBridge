# LiveBridge 推流接入协议

本文是**推流端**（浏览器扩展、脚本、自研客户端）对接 LiveBridge 的格式说明。
播放侧（HTTP-FLV / HLS / 投屏）不需要读这里，直接用现成的播放地址即可。

- 服务端不做转码、不做重封装：推上来的 FLV tag body 会原样进入 GOP 缓存、HTTP-FLV 分发和 HLS 切片。
- 因此**字节格式错一位，播放端就是黑屏或花屏**，没有中间层帮你兜底。

---

## 1. 通道

| 通道 | 地址 | 适用 |
| --- | --- | --- |
| WebSocket | `ws://{host}:8080/ws/publish/{stream_key}` | 浏览器扩展（WebCodecs 产出裸帧） |
| RTMP | `rtmp://{host}:1935/live/{stream_key}` | OBS / ffmpeg / 硬件编码器 |

`stream_key` 规则：`[A-Za-z0-9_-]{4,64}`。

- 已注册的 key：直接推流（同一 key 只允许一个推流端，第二个连接会被关闭）。
- 未注册的 key：`livebridge.rtmp.accept-unknown-stream-keys=true`（默认）时自动建房，否则拒绝。
- 服务端在 `livebridge.rtmp.publish-idle-timeout-ms`（默认 30s）内收不到任何数据会主动断开。

---

## 2. WebSocket 帧封装

每个 WebSocket **二进制消息** = 一个 FLV tag：

```
┌────────┬──────────────────┬──────────────────────────┐
│ type   │ timestampMs      │ payload                  │
│ 1 字节  │ 8 字节（大端 int64）│ 变长 = FLV tag body      │
└────────┴──────────────────┴──────────────────────────┘
```

- `type`：`9` 视频、`8` 音频、`18` 脚本（onMetaData）。其它值被忽略。
- `timestampMs`：毫秒，**不是微秒**。WebCodecs 产出的是微秒，必须 `/1000`；写成原值播放速度会快 1000 倍。
- `payload` 上限 16MB（`src/api/ws.rs` 的 `MAX_BODY_BYTES`）。
- 文本消息用作控制：内容含 `"ping"` 时服务端回 `{"type":"pong"}`。无帧可发时建议每 10 秒发一次，避免触发空闲超时。

---

## 3. 时间戳

- 推流端应把**首帧时间戳作为基准减掉**，让流从 0 开始。浏览器 `tabCapture` 的时间戳可能是
  浏览器启动以来的绝对值（实测见过 9.9 天），不减基准会让 HLS 的 90kHz PTS 溢出 33 位。
- 服务端还有一层兜底：若第一帧时间戳 > 1 小时，`src/stream/live.rs` 的 `normalize_timestamp` 会自动归零。
- 音视频必须用**同一个基准**，否则两路时间轴错开，播放端表现为音画不同步。

---

## 4. FLV tag body 逐字节说明

### 4.1 视频序列头（AVC sequence header）

```
17 00 00 00 00 | AVCDecoderConfigurationRecord
 ^  ^  ^^^^^^^
 │  │  CompositionTime = 0
 │  AVCPacketType = 0（序列头）
 FrameType=1(key) + CodecID=7(AVC)
```

`AVCDecoderConfigurationRecord` 即 WebCodecs `metadata.decoderConfig.description`（含 SPS/PPS）。

**必须发。** 不发序列头：HTTP-FLV 靠透传还能出画，但服务端没有 SPS/PPS，HLS 切片不会生成。

### 4.2 视频帧

```
17 01 00 00 00 | AVCC NALU 数据
```

- 首字节：关键帧 `0x17`，非关键帧 `0x27`。
- 第二字节 `0x01` = AVCPacketType NALU。
- 第 3~5 字节：composition time offset（有符号 24 位，毫秒）。`realtime` 模式无 B 帧，填 0。
- 后续是**长度前缀（AVCC）**格式的 NALU，不是 Annex-B 起始码。`VideoEncoder` 必须配
  `avc: { format: 'avc' }`；配成 `annexb` 会花屏或只有第一帧。

### 4.3 脚本（onMetaData）

```
12 | AMF0: "onMetaData" | AMF0: ECMA Array{width, height, ...}
```

可选。缺省时播放端按码流自适应。

### 4.4 关键帧间隔

建议 ≤ 2 秒。服务端 GOP 缓存从最近一个关键帧开始，这个间隔直接等于新观众首次出画的等待时间；
HLS 切片也必须落在关键帧上，间隔太大切片会拉长、播放列表更新变慢。

### 4.5 背压

推流端自行控制。建议：`ws.bufferedAmount > 4MB` 时丢**视频**帧；音频不要丢（码率低，
而且丢掉 AAC 序列头会让整路流永远没声音）。

### 4.6 心跳

无帧时每 10 秒发一条文本 `{"type":"ping"}`，否则服务端按空闲超时断开。

### 4.7 音频（AAC）

服务端只认 **AAC**（SoundFormat = 10），不转码。Opus 无法封进 FLV / MPEG-TS，遇到只能降级为纯视频。

| 帧 | 字节布局 |
| --- | --- |
| AAC 序列头 | `AF 00` + AudioSpecificConfig |
| AAC 裸帧 | `AF 01` + 裸 AAC 帧（无 ADTS 头） |

```
AF 00 | ASC
 ^  ^
 │  AACPacketType = 0（sequence header）
 SoundFormat=10(AAC) + SoundRate=3(44/48kHz) + SoundSize=1(16bit) + SoundType=1(stereo)
```

```
AF 01 | 裸 AAC 帧
 ^  ^
 │  AACPacketType = 1（raw）
 SoundFormat 同上
```

要点：

1. **序列头必须先于任何裸帧**。`src/stream/live.rs` 的 `on_audio` 只对 `packetType=0` 的帧解析 ASC 并设置到
   `HlsStream`；没收到序列头的音频帧只会被透传给 HTTP-FLV，HLS 里不会有音频轨。
2. `AudioSpecificConfig` 取 `AudioEncoder` 输出的 `metadata.decoderConfig.description` 原始字节，
   **不要自己拼**。
3. 编码参数：`AudioEncoder.configure({ codec: 'mp4a.40.2', sampleRate, numberOfChannels, bitrate })`，
   采样率/声道数以 `track.getSettings()` 为准。
4. 配置前先 `await AudioEncoder.isConfigSupported(config)`，不支持就降级为纯视频并**明确提示用户**。

扩展侧实现见 `extension/offscreen.js` 的 `startAudio()` / `sendAudioConfig()` / `sendAudioChunk()`。

---

## 5. RTMP 接入

标准的 `connect → createStream → publish` 流程，之后发标准的音视频消息：

| RTMP message type | 含义 | body |
| --- | --- | --- |
| 9 | 视频 | 与 4.1 / 4.2 的 FLV tag body 完全一致 |
| 8 | 音频 | 与 4.7 的 FLV tag body 完全一致 |
| 18 | 脚本 | AMF0 onMetaData |

OBS 默认输出就是这套格式，直接推 `rtmp://{host}:1935/live/{stream_key}` 即可，无需改设置
（音频编码选 AAC，不要选 Opus）。

---

## 6. 怎么确认推对了

```bash
# 1. 房间是否在线
curl -s http://localhost:8080/api/rooms | jq '.rooms[] | {name, streamKey, online}'

# 2. 有没有音频轨（需要本机有 ffprobe）
ffprobe -v error -show_streams http://localhost:8080/live/{stream_key}.flv | grep codec_name

# 3. 服务端日志里应有序列头解析记录
#    【直播】收到 H.264 序列头 ... sps=..B pps=..B
#    【直播】收到 AAC 序列头 ... sampleRate=48000Hz channels=2
```

| 现象 | 大概率原因 |
| --- | --- |
| 播放器一直转圈 | 没发视频序列头，或视频包用了 Annex-B 起始码 |
| 有画面没声音 | 音频序列头（`AF 00`）没发，或根本没编 AAC |
| 播放速度 1000 倍 | 时间戳单位用了微秒 |
| 连接被 1008 关闭 | 同一 `stream_key` 已有推流端 |
| 连接约 30 秒后被断开 | 既没有帧也没有心跳 |
