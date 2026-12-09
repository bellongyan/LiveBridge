/**
 * 采集 + 编码 + 推流（多路并行）。
 *
 * Chrome 只允许一个 offscreen document，所以「同时直播多个标签页」不能靠多开文档，
 * 而是在同一个文档里按 tabId 维护多个会话，每个会话各有自己的：
 *   采集流 → <video> → canvas → VideoEncoder → 独立 WebSocket
 *
 * 链路（视频）：tabCapture → MediaStream → <video> → canvas（定时重绘）
 *       → VideoFrame（自造时间戳） → VideoEncoder(H.264/AVC)
 *       → EncodedVideoChunk → 组 FLV tag → WebSocket
 * 链路（音频，可选）：同一个 MediaStream 的音轨 → MediaStreamTrackProcessor
 *       → AudioData → AudioEncoder(AAC-LC) → FlvAudioTag → 同一个 WebSocket
 *
 * 关键点：
 *  1. VideoEncoder 必须配 avc: { format: 'avc' }（长度前缀），FLV 不吃起始码；
 *  2. 首帧要发 AVC sequence header（avcC），否则服务端不会生成 HLS；
 *  3. 每 2 秒强制一个关键帧，决定新观众首次出画的等待时间；
 *  4. **必须定时出帧**：tabCapture 是「画面变化才出帧」的，
 *     页面静止时一帧都没有（实测断供 30 秒），HLS 会因为拿不到关键帧而切不出片子。
 *     所以用 canvas 按固定帧率重绘 + 自己造时间戳。
 *  5. 音频不是"顺带"的：AAC 序列头（0xAF 0x00 + ASC）必须先于裸帧发出，
 *     否则服务端（LiveStream.onAudio）只当普通音频透传、HLS 里没有音频。
 */

const TAG_AUDIO = 8;
const TAG_VIDEO = 9;
const KEYFRAME_INTERVAL_MS = 2000;
const MAX_BUFFERED_BYTES = 4 * 1024 * 1024;

/** FLV 里的 AAC 编码 id（SoundFormat=10），codec 字符串对应 AAC-LC。 */
const AUDIO_CODEC = 'mp4a.40.2';
const AUDIO_BITRATE = 128_000;
const AUDIO_FALLBACK_SAMPLE_RATE = 48_000;
const AUDIO_FALLBACK_CHANNELS = 2;

/** tabId（字符串）→ 会话对象。同一个 offscreen 文档里可以同时跑多路。 */
const sessions = new Map();

/** 全局状态上报定时器（所有会话共用，惰性启动）。 */
let statusTimer = null;

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (!message || message.target !== 'offscreen') {
    return false;
  }
  if (message.type === 'start') {
    start(message.options)
      .then((result) => sendResponse(result))
      .catch((err) => sendResponse({ ok: false, error: err.message || String(err) }));
    return true;
  }
  if (message.type === 'stop') {
    stop(message.tabId == null ? null : String(message.tabId))
      .then(() => sendResponse({ ok: true }));
    return true;
  }
  if (message.type === 'list') {
    sendResponse({
      sessions: [...sessions.values()].map((session) => ({
        tabId: session.tabId,
        streamKey: session.streamKey,
        startedAt: session.startedAt
      }))
    });
    return false;
  }
  return false;
});

// 告诉 service worker 我已经就绪
chrome.runtime.sendMessage({ type: 'offscreen-ready' }).catch(() => {});

// ---------------------------------------------------------------------------
// 启动 / 停止
// ---------------------------------------------------------------------------

async function start(options) {
  if (!options || !options.streamId || !options.streamKey) {
    throw new Error('缺少 streamId 或 streamKey');
  }
  if (options.tabId == null) {
    throw new Error('缺少 tabId');
  }
  if (typeof VideoEncoder === 'undefined') {
    throw new Error('当前浏览器不支持 WebCodecs，请使用 Chrome/Edge 116+');
  }

  const tabId = String(options.tabId);
  if (sessions.has(tabId)) {
    throw new Error('这个标签页已经在直播中');
  }

  const stream = await openTabStream(options);
  const videoTrack = stream.getVideoTracks()[0];
  if (!videoTrack) {
    stream.getTracks().forEach((track) => track.stop());
    throw new Error('没有拿到视频轨道（标签页可能受保护，或不是普通网页）');
  }

  let ws;
  try {
    ws = await openSocket(options);
  } catch (err) {
    stream.getTracks().forEach((track) => track.stop());
    throw err;
  }

  const settings = videoTrack.getSettings();
  const sourceWidth = settings.width || 1280;
  const sourceHeight = settings.height || 720;
  const target = fitSize(sourceWidth, sourceHeight, options.maxHeight || 720);
  const fps = options.fps || 30;

  const session = {
    tabId,
    streamKey: options.streamKey,
    stream,
    ws,
    pageTitle: options.pageTitle || '',
    video: null,
    canvas: null,
    context: null,
    videoEncoder: null,
    audioEncoder: null,
    audioReader: null,
    audio: null,
    audioContext: null,
    pumpTimer: null,
    startedAt: Date.now(),
    // 音视频共用的时间原点，创建后不再改动（startPump 里也不重置），
    // 否则音频先起来时会对齐到一个随后被改掉的原点上
    clockOrigin: performance.now(),
    fps,
    lastKeyframeAt: -Infinity,
    lastFrameAt: 0,
    lastPingAt: 0,
    /** 整条流的首帧时间（视频时钟毫秒），用于把流归零。 */
    streamBaseMs: null,
    /** 音频时钟与视频时钟的固定偏移（微秒），首次读到音频帧时钉住。 */
    audioClockOffsetUs: null,
    stopping: false,
    /** 非致命问题（例如音频编码不被支持），随状态一起上抛给 popup 展示。 */
    warning: null,
    stats: {
      frames: 0, keyframes: 0, audioFrames: 0, audio: false,
      bytes: 0, kbps: 0, since: performance.now(), width: target.width, height: target.height
    }
  };

  const encoder = new VideoEncoder({
    output: (chunk, meta) => {
      // avcC 只在第一帧（或编码参数变化时）给一次，必须先发
      if (meta && meta.decoderConfig && meta.decoderConfig.description) {
        sendVideoConfig(session, meta.decoderConfig.description);
      }
      sendVideoChunk(session, chunk);
    },
    error: (err) => failSession(session, '编码失败：' + (err.message || err))
  });

  // 按分辨率自动选择 AVC level：写死 Level 3.0 的话，1080p 会直接被编码器拒绝
  const videoConfig = await chooseVideoConfig(target.width, target.height, fps, options.bitrate || 2_500_000);
  console.info('[LiveBridge] 编码参数', options.streamKey, videoConfig);
  encoder.configure(videoConfig);
  session.videoEncoder = encoder;

  // 采集音频会让标签页本地静音，先把声音接回扬声器；再接音频编码链路
  const audioTrack = stream.getAudioTracks()[0];
  if (audioTrack) {
    session.audioContext = restoreLocalAudio(stream);
    try {
      session.audio = await startAudio(session, audioTrack);
      session.stats.audio = true;
      console.info('[LiveBridge] 音频推流已启用', options.streamKey, session.audio);
    } catch (err) {
      // 绝不静默降级：用户勾了"采集声音"却推出去没声音，是最难排查的一类问题
      session.warning = '标签页声音未能推流（已降级为纯视频）：' + (err.message || err);
      console.warn('[LiveBridge] 音频推流不可用，降级为纯视频', err);
    }
  }

  sessions.set(tabId, session);
  startStatusTimer();

  try {
    await startPump(session, videoTrack, target, fps);
  } catch (err) {
    await stop(tabId);
    throw err;
  }

  // 标签页被关掉 / 采集被系统掐断时，主动收尾，别留下僵尸会话
  videoTrack.addEventListener('ended', () => {
    failSession(session, '标签页已关闭或被停止共享');
  });

  console.info('[LiveBridge] 会话已建立', tabId, options.streamKey);
  sendStatus(session, 'live');
  return { ok: true };
}

/** 采集当前标签页（音频可选，失败自动降级为纯视频）。 */
async function openTabStream(options) {
  const tabConstraints = (withAudio) => ({
    audio: withAudio
      ? { mandatory: { chromeMediaSource: 'tab', chromeMediaSourceId: options.streamId } }
      : false,
    video: { mandatory: { chromeMediaSource: 'tab', chromeMediaSourceId: options.streamId } }
  });

  try {
    return await navigator.mediaDevices.getUserMedia(tabConstraints(!!options.audio));
  } catch (err) {
    if (!options.audio) {
      throw new Error('无法采集标签页：请确认当前标签是普通网页且未被其它扩展占用');
    }
    console.warn('[LiveBridge] 音频采集失败，降级为纯视频', err);
    return navigator.mediaDevices.getUserMedia(tabConstraints(false));
  }
}

/** 采集音频会把标签页静音，这里把声音再接回扬声器。 */
function restoreLocalAudio(stream) {
  try {
    const context = new AudioContext();
    context.createMediaStreamSource(stream).connect(context.destination);
    return context;
  } catch (err) {
    console.warn('[LiveBridge] 恢复本地声音失败', err);
    return null;
  }
}

/**
 * 建立音频编码链路：音轨 → AudioData → AudioEncoder(AAC-LC) → FLV 音频 tag。
 *
 * <p>服务端 {@code LiveStream.onAudio} 只认 AAC（SoundFormat=10），且必须收到
 * 「0xAF 0x00 + AudioSpecificConfig」才会给 HLS 挂上音频轨，所以这里的输出格式不能改。
 *
 * <p>任何一步不支持都抛错，由调用方降级为纯视频并提示用户——不允许静默失败。
 */
async function startAudio(session, audioTrack) {
  if (typeof AudioEncoder === 'undefined') {
    throw new Error('当前浏览器不支持 AudioEncoder（WebCodecs 音频编码）');
  }
  if (typeof MediaStreamTrackProcessor === 'undefined') {
    throw new Error('当前浏览器不支持 MediaStreamTrackProcessor');
  }

  const settings = audioTrack.getSettings();
  const config = {
    codec: AUDIO_CODEC,
    sampleRate: settings.sampleRate || AUDIO_FALLBACK_SAMPLE_RATE,
    numberOfChannels: settings.channelCount || AUDIO_FALLBACK_CHANNELS,
    bitrate: AUDIO_BITRATE
  };

  let supported = false;
  try {
    const probe = await AudioEncoder.isConfigSupported(config);
    supported = !!probe.supported;
  } catch (err) {
    throw new Error('AAC 编码探测失败：' + (err.message || err));
  }
  if (!supported) {
    throw new Error('编码器不支持 AAC-LC（' + config.sampleRate + 'Hz/'
      + config.numberOfChannels + '声道），只有 Opus 的环境无法封装进 FLV');
  }

  const encoder = new AudioEncoder({
    output: (chunk, meta) => {
      // AAC 序列头只在第一帧（或编码参数变化）时给一次，必须在裸帧之前
      if (meta && meta.decoderConfig && meta.decoderConfig.description) {
        sendAudioConfig(session, meta.decoderConfig.description);
      }
      sendAudioChunk(session, chunk);
    },
    error: (err) => failSession(session, '音频编码失败：' + (err.message || err))
  });
  encoder.configure(config);

  const processor = new MediaStreamTrackProcessor({ track: audioTrack });
  const reader = processor.readable.getReader();
  session.audioEncoder = encoder;
  session.audioReader = reader;

  // 独立读取循环：音频节奏与视频的定时出帧无关，不能塞进同一个 setInterval
  pumpAudio(session, reader).catch((err) => {
    if (!session.stopping) {
      console.warn('[LiveBridge] 音频采集循环退出', err);
    }
  });

  return { sampleRate: config.sampleRate, channels: config.numberOfChannels };
}

/** 音频读取循环：AudioData → 编码。队列积压时丢帧，宁可断几毫秒也不堆内存。 */
async function pumpAudio(session, reader) {
  for (;;) {
    const { value, done } = await reader.read();
    if (done) {
      return;
    }
    if (!value) {
      continue;
    }
    const encoder = session.audioEncoder;
    if (session.stopping || !encoder || encoder.state !== 'configured' || encoder.encodeQueueSize > 6) {
      value.close();
      if (session.stopping) {
        return;
      }
      continue;
    }
    // 第一帧到达时把音频时钟钉到视频时钟上（见 audioClockMs）。
    // 必须在这里做：只有这一刻同时知道「音频时间戳」和「它到达时的 performance.now()」，
    // 等编码器吐出来再算就晚了一整个编码延迟。
    audioClockMs(session, value.timestamp, performance.now());
    try {
      encoder.encode(value);
    } catch (err) {
      console.warn('[LiveBridge] 音频编码异常', err);
    } finally {
      value.close();
    }
  }
}

/** 按最大高度等比缩放，宽高取偶数（H.264 要求）。 */
function fitSize(width, height, maxHeight) {
  let targetHeight = Math.min(height, maxHeight);
  let targetWidth = Math.round((width / height) * targetHeight);
  targetWidth -= targetWidth % 2;
  targetHeight -= targetHeight % 2;
  return { width: targetWidth, height: targetHeight, scaled: targetWidth !== width || targetHeight !== height };
}

/**
 * 按分辨率 + 帧率挑一个编码器支持的 AVC level。
 *
 * H.264 每个 level 限制两件事：单帧宏块数（MaxFS）和每秒宏块数（MaxMBPS）。
 * 之前写死 `avc1.42E01E`（Level 3.0，最大 ~720×576）所以 1080p 必然被拒。
 *
 *   3.1 → 3600 MB / 108000 MBps   ≈ 720p30
 *   4.0 → 8192 MB / 245760 MBps   ≈ 1080p30
 *   4.2 → 8704 MB / 522240 MBps   ≈ 1080p60
 *   5.1 → 36864 MB / 983040 MBps  ≈ 4K
 */
async function chooseVideoConfig(width, height, fps, bitrate) {
  const macroW = Math.ceil(width / 16);
  const macroH = Math.ceil(height / 16);
  const macroblocks = macroW * macroH;
  const mbPerSecond = macroblocks * fps;

  const levels = [];
  if (macroblocks <= 3600 && mbPerSecond <= 108_000) {
    levels.push('1F'); // 3.1
  }
  if (macroblocks <= 8192 && mbPerSecond <= 245_760) {
    levels.push('28'); // 4.0
  }
  if (macroblocks <= 8704 && mbPerSecond <= 522_240) {
    levels.push('2A'); // 4.2
  }
  levels.push('33');   // 5.1 兜底

  for (const level of levels) {
    const config = {
      codec: 'avc1.42E0' + level, // Baseline，4 字节长度前缀由 avc.format 指定
      width,
      height,
      bitrate,
      framerate: fps,
      latencyMode: 'realtime',
      avc: { format: 'avc' }
    };
    try {
      const support = await VideoEncoder.isConfigSupported(config);
      if (support.supported) {
        return config;
      }
    } catch (err) {
      // 这个 level 不被支持，继续试下一个
    }
  }
  throw new Error('当前环境不支持 ' + width + 'x' + height + '@' + fps
    + 'fps 的 H.264 编码，请把「最高分辨率」调低一档（例如 720p）');
}

// ---------------------------------------------------------------------------
// 出帧循环（每个会话独立）
// ---------------------------------------------------------------------------

/**
 * 按固定帧率出帧。
 *
 * 不用 MediaStreamTrackProcessor 直接读轨道，是因为标签页采集的帧率由画面变化决定：
 * 页面静止时是 0 fps，滚动/播放时才突然冒出 30 fps。这种"脉冲式"供帧会让
 * HLS 长时间切不出切片（切片必须落在关键帧上），观众端表现为播放器卡住不动。
 *
 * 这里改成：把流挂到 <video> 上，用定时器反复把当前画面画到 canvas，
 * 再用 performance.now() 自造单调递增的时间戳。画面有没有变化都会出帧，
 * 时间轴始终匀速前进——直播流要的就是这个。
 */
async function startPump(session, videoTrack, target, fps) {
  const video = document.createElement('video');
  video.muted = true;
  video.autoplay = true;
  video.playsInline = true;
  video.srcObject = new MediaStream([videoTrack]);

  const canvas = new OffscreenCanvas(target.width, target.height);
  const context = canvas.getContext('2d', { alpha: false });

  session.video = video;
  session.canvas = canvas;
  session.context = context;
  // 注意：这里**不**重置 session.clockOrigin。音频有可能比视频先出帧，
  // 一旦重置，音频那条已经对齐到旧原点的时钟就整体错位了。原点只在创建会话时定一次。

  try {
    await video.play();
  } catch (err) {
    throw new Error('无法播放采集到的流：' + (err.message || err));
  }

  const interval = Math.max(1, Math.round(1000 / fps));
  session.pumpTimer = setInterval(() => pumpFrame(session), interval);
  pumpFrame(session); // 立刻先出一帧，别让观众等一个周期
}

/** 单个出帧周期：重绘 → 造帧 → 编码。 */
function pumpFrame(session) {
  if (session.stopping) {
    return;
  }
  const encoder = session.videoEncoder;
  if (!session.video || !session.context || !encoder || encoder.state !== 'configured') {
    return;
  }
  // 视频还没解出第一帧时 drawImage 是空操作，先跳过，别把黑帧编进去
  if (session.video.readyState < 2) {
    return;
  }
  // 编码器排队太长就丢这一拍，宁可少一帧也不让内存堆积
  if (encoder.encodeQueueSize > 6) {
    return;
  }

  const now = performance.now();
  try {
    session.context.drawImage(session.video, 0, 0, session.canvas.width, session.canvas.height);
  } catch (err) {
    return; // 尺寸尚未就绪
  }

  const keyFrame = now - session.lastKeyframeAt >= KEYFRAME_INTERVAL_MS;
  if (keyFrame) {
    session.lastKeyframeAt = now;
  }

  try {
    const frame = new VideoFrame(session.canvas, {
      timestamp: Math.round((now - session.clockOrigin) * 1000)
    });
    encoder.encode(frame, { keyFrame });
    frame.close();
    session.lastFrameAt = now;
  } catch (err) {
    console.warn('[LiveBridge] 编码异常', err);
  }
}

// ---------------------------------------------------------------------------
// FLV 封装 + 发送
// ---------------------------------------------------------------------------

function sendFrame(session, type, timestampMs, body) {
  const ws = session.ws;
  if (!ws || ws.readyState !== WebSocket.OPEN) {
    return;
  }
  // 网络跟不上就丢视频帧，别让 bufferedAmount 无限增长。
  // 音频不在这里丢：码率只有 128kbps，而且丢掉 AAC 序列头会让整路流永远没有声音。
  if (ws.bufferedAmount > MAX_BUFFERED_BYTES && type === TAG_VIDEO) {
    return;
  }

  const frame = new Uint8Array(9 + body.length);
  frame[0] = type;
  new DataView(frame.buffer).setBigInt64(1, BigInt(Math.round(timestampMs)), false);
  frame.set(body, 9);
  ws.send(frame);
  session.stats.bytes += frame.length;
}

/**
 * 把「视频时钟上的绝对毫秒」换算成「相对整条流首帧的毫秒」。
 *
 * <p>tabCapture 的时间戳可能是浏览器启动以来的绝对值（实测遇到过 9.9 天），
 * 不减掉首帧基准，FLV 时间戳会离谱、HLS 的 90kHz PTS 直接溢出 33 位。
 * 音视频共用同一份基准，两路时间轴才不会错开。
 */
function streamTimestampMs(session, clockMs) {
  if (session.streamBaseMs === null) {
    session.streamBaseMs = clockMs;
  }
  return Math.max(0, clockMs - session.streamBaseMs);
}

/**
 * 把音频时间戳换算到视频时钟（一次性钉住偏移，之后逐帧线性换算）。
 *
 * <p><b>为什么必须对齐</b>：两路时间戳来自两个完全不同的时钟——
 * <ul>
 *   <li>视频：`VideoFrame.timestamp = (performance.now() - clockOrigin)`，是我们自己造的、从 0 起步；</li>
 *   <li>音频：`AudioData.timestamp` 来自采集管线的内部时钟，起点是浏览器/轨道的任意基准
 *       （可能已经是几十秒甚至几天的绝对值）。</li>
 * </ul>
 * 直接混用就是固定的几十秒偏移：播放器先静音很久再突然出声，HLS 也会切出畸形切片。
 * 这**不是概率问题**：只要两个起点不刚好重合就必然发生。
 *
 * <p><b>为什么钉一次而不是每帧用 performance.now()</b>：音频帧常常成批到达，
 * 同一批里几帧的 perfNow 几乎相同，逐帧打点会把帧间距压成 0；而 AudioData 自带的时间戳
 * 保留了真实采样间隔。所以只借用一帧的到达时刻求出偏移，之后每帧仍用原始时间戳换算。
 *
 * <p>残余误差只剩「音频管线延迟 − 视频绘制延迟」，量级几十毫秒，低于人耳可感知阈值（~150ms）。
 *
 * @param audioUs      该帧的 AudioData.timestamp（微秒，音频时钟）
 * @param arrivalNowMs 读到该帧时的 performance.now()（毫秒，与视频同一时钟）
 * @return 该帧在视频时钟上的绝对毫秒
 */
function audioClockMs(session, audioUs, arrivalNowMs) {
  if (session.audioClockOffsetUs === null) {
    const videoClockUs = (arrivalNowMs - session.clockOrigin) * 1000;
    session.audioClockOffsetUs = audioUs - videoClockUs;
  }
  return (audioUs - session.audioClockOffsetUs) / 1000;
}

/** AVC sequence header：17 00 + avcC */
function sendVideoConfig(session, description) {
  const config = new Uint8Array(description);
  const body = new Uint8Array(5 + config.length);
  body[0] = 0x17;
  body[1] = 0x00; // AVCPacketType = sequence header
  body.set(config, 5);
  sendFrame(session, TAG_VIDEO, 0, body);
}

/** 视频帧：17/27 01 000000 + AVCC 数据 */
function sendVideoChunk(session, chunk) {
  const data = new Uint8Array(chunk.byteLength);
  chunk.copyTo(data);

  const body = new Uint8Array(5 + data.length);
  body[0] = chunk.type === 'key' ? 0x17 : 0x27;
  body[1] = 0x01; // AVCPacketType = NALU
  // body[2..4] compositionTime = 0（realtime 模式没有 B 帧）
  body.set(data, 5);

  // tabCapture 的帧时间戳可能是浏览器启动以来的绝对值（实测遇到过 9.9 天），
  // 这里的 chunk.timestamp 已经在我们自造的 video 时钟上（clockOrigin 起算），
  // 再统一减掉整条流的首帧基准即可
  const timestampMs = streamTimestampMs(session, chunk.timestamp / 1000);

  sendFrame(session, TAG_VIDEO, timestampMs, body);
  session.lastFrameAt = performance.now();
  session.stats.frames++;
  if (chunk.type === 'key') {
    session.stats.keyframes++;
  }
}

// ---------------------------------------------------------------------------
// 音频封装
// ---------------------------------------------------------------------------

/**
 * AAC 序列头：AF 00 + AudioSpecificConfig。
 *
 * <p>0xAF = SoundFormat 10(AAC) + SoundRate 3(44/48kHz) + SoundSize 1(16bit) + SoundType 1(stereo)，
 * 与 OBS / ffmpeg 推 AAC 时用的字节完全一致。服务端靠 packetType=0 识别序列头并喂给 HLS。
 */
function sendAudioConfig(session, description) {
  const config = new Uint8Array(description);
  const body = new Uint8Array(2 + config.length);
  body[0] = 0xAF;
  body[1] = 0x00; // AACPacketType = sequence header
  body.set(config, 2);
  sendFrame(session, TAG_AUDIO, 0, body);
}

/** AAC 裸帧：AF 01 + 裸 AAC 帧（不含 ADTS 头，AAC-LC 由序列头描述）。 */
function sendAudioChunk(session, chunk) {
  const data = new Uint8Array(chunk.byteLength);
  chunk.copyTo(data);

  const body = new Uint8Array(2 + data.length);
  body[0] = 0xAF;
  body[1] = 0x01; // AACPacketType = raw
  body.set(data, 2);

  // 走音频时钟对齐（不是直接减 streamBase）：chunk.timestamp 仍是音频时钟的绝对值。
  // 偏移在 pumpAudio 首帧就钉好了，这里再传一次 performance.now() 只是兜底，正常用不到。
  const clockMs = audioClockMs(session, chunk.timestamp, performance.now());
  sendFrame(session, TAG_AUDIO, streamTimestampMs(session, clockMs), body);
  session.stats.audioFrames++;
}

// ---------------------------------------------------------------------------
// WebSocket
// ---------------------------------------------------------------------------

function openSocket(options) {
  const base = normalizeServer(options.server);
  const url = base.replace(/^http/, 'ws') + '/ws/publish/' + encodeURIComponent(options.streamKey);

  return new Promise((resolve, reject) => {
    const socket = new WebSocket(url);
    socket.binaryType = 'arraybuffer';
    const timer = setTimeout(() => {
      socket.close();
      reject(new Error('连接超时：' + url));
    }, 5000);

    socket.onopen = () => {
      clearTimeout(timer);
      resolve(socket);
    };
    socket.onerror = () => {
      clearTimeout(timer);
      reject(new Error('无法连接 ' + url + '（服务是否已启动？）'));
    };
    socket.onclose = (event) => {
      clearTimeout(timer);
      const session = findSessionBySocket(socket);
      if (session && !session.stopping) {
        failSession(session, '推流连接被关闭（' + event.code + ' ' + (event.reason || '') + '）');
      }
    };
  });
}

function findSessionBySocket(socket) {
  for (const session of sessions.values()) {
    if (session.ws === socket) {
      return session;
    }
  }
  return null;
}

function normalizeServer(server) {
  let value = (server || 'http://localhost:8080').trim();
  if (!/^https?:\/\//i.test(value)) {
    value = 'http://' + value;
  }
  return value.replace(/\/+$/, '');
}

// ---------------------------------------------------------------------------
// 状态上报 / 停止
// ---------------------------------------------------------------------------

/**
 * 保活。
 *
 * 标签页采集是「变化驱动」的，虽然现在改成定时出帧了，但编码器异常或
 * 视频还没就绪时仍可能长时间无帧；服务端 30 秒收不到任何消息就判定掉线，
 * 所以没帧的时候发一条文本心跳顶住。
 */
function keepAlive(session) {
  const ws = session.ws;
  if (!ws || ws.readyState !== WebSocket.OPEN) {
    return;
  }
  const now = performance.now();
  if (now - session.lastFrameAt < 10000 || now - session.lastPingAt < 10000) {
    return;
  }
  session.lastPingAt = now;
  ws.send(JSON.stringify({ type: 'ping' }));
}

function startStatusTimer() {
  if (statusTimer) {
    return;
  }
  statusTimer = setInterval(() => {
    if (sessions.size === 0) {
      clearInterval(statusTimer);
      statusTimer = null;
      return;
    }
    for (const session of sessions.values()) {
      keepAlive(session);
      const now = performance.now();
      const elapsed = (now - session.stats.since) / 1000;
      if (elapsed >= 1) {
        session.stats.kbps = Math.round((session.stats.bytes * 8) / elapsed / 1000);
        session.stats.bytes = 0;
        session.stats.since = now;
      }
      sendStatus(session, 'live');
    }
  }, 1000);
}

function sendStatus(session, state, error) {
  chrome.runtime.sendMessage({
    type: 'status',
    target: 'background',
    state,
    tabId: session.tabId,
    streamKey: session.streamKey,
    startedAt: session.startedAt,
    pageTitle: session.pageTitle,
    stats: { ...session.stats },
    error,
    // 非致命问题（音频编码不支持等）：不中断推流，但必须让用户看到
    warning: session.warning || null
  }).catch(() => {});
}

/** 出错时收尾并上报，不把整个扩展拖死（其它会话继续跑）。 */
function failSession(session, message) {
  if (session.stopping) {
    return;
  }
  sendStatus(session, 'error', message);
  stopSession(session, true).catch(() => {});
}

async function stop(tabId) {
  if (tabId === null) {
    await Promise.all([...sessions.values()].map((session) => stopSession(session, false)));
    return;
  }
  const session = sessions.get(tabId);
  if (session) {
    await stopSession(session, false);
  }
}

async function stopSession(session, alreadyReported) {
  if (session.stopping) {
    return;
  }
  session.stopping = true;
  sessions.delete(session.tabId);

  clearInterval(session.pumpTimer);
  session.pumpTimer = null;

  try {
    if (session.video) {
      session.video.pause();
      session.video.srcObject = null;
    }
  } catch (ignored) {
    // 已释放
  }

  try {
    if (session.videoEncoder && session.videoEncoder.state !== 'closed') {
      await session.videoEncoder.flush();
      session.videoEncoder.close();
    }
  } catch (ignored) {
    // 已关闭
  }

  try {
    if (session.audioReader) {
      await session.audioReader.cancel();
    }
  } catch (ignored) {
    // 读取循环可能已经自行退出
  }

  try {
    if (session.audioEncoder && session.audioEncoder.state !== 'closed') {
      await session.audioEncoder.flush();
      session.audioEncoder.close();
    }
  } catch (ignored) {
    // 已关闭
  }

  try {
    if (session.ws && session.ws.readyState === WebSocket.OPEN) {
      session.ws.close(1000, 'stop');
    }
  } catch (ignored) {
    // 已关闭
  }

  if (session.stream) {
    session.stream.getTracks().forEach((track) => track.stop());
  }
  if (session.audioContext) {
    session.audioContext.close().catch(() => {});
  }

  session.video = null;
  session.canvas = null;
  session.context = null;
  session.videoEncoder = null;
  session.audioEncoder = null;
  session.audioReader = null;
  session.audio = null;
  session.ws = null;
  session.stream = null;
  session.audioContext = null;

  if (!alreadyReported) {
    sendStatus(session, 'stopped');
  }
}
