/**
 * offscreen.js 的音频/视频时间轴对齐测试（桩环境，不需要浏览器）。
 *
 * <p>用 node:test 跑：{@code node --test extension/test/offscreen-timestamp.test.mjs}
 *
 * <p>背景：视频时间戳是我们自己用 performance.now() 造的（从 0 起步），
 * 音频 AudioData.timestamp 来自采集管线自己的时钟（起点任意，可能是几十秒的绝对值）。
 * 直接混用会产生固定偏移，表现是"先静音很久再突然出声"。这里验证对齐逻辑：
 * 首帧把音频时钟钉到视频时钟上，之后逐帧保持真实采样间隔。
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const source = fs.readFileSync(path.join(here, '..', 'offscreen.js'), 'utf8');

function load() {
  const context = vm.createContext({
    chrome: {
      runtime: {
        onMessage: { addListener() {} },
        sendMessage: () => Promise.resolve()
      }
    },
    console,
    Map,
    Set,
    Uint8Array,
    DataView,
    performance: { now: () => 0 },
    setInterval() {},
    clearInterval() {},
    WebSocket: { OPEN: 1 }
  });
  vm.runInContext(source, context);
  return context;
}

/** 一个只带时间轴相关字段的会话替身。 */
function session() {
  return { clockOrigin: 1_000, streamBaseMs: null, audioClockOffsetUs: null };
}

test('音频首帧被钉到视频时钟上（音频起点是 30 秒的绝对值也不会偏）', () => {
  const ctx = load();
  const s = session();

  // 首帧：音频时钟 30_000_000µs（30s 绝对值），它在视频时钟 500ms 处到达
  const clockMs = ctx.audioClockMs(s, 30_000_000, 1_500);

  assert.ok(Math.abs(clockMs - 500) < 1e-9, `首帧应落在视频时钟的 500ms，实际 ${clockMs}`);
  assert.equal(s.audioClockOffsetUs, 29_500_000, '偏移量应被钉住');
});

test('后续音频帧保持真实采样间隔，而不是全部压到同一个 perfNow', () => {
  const ctx = load();
  const s = session();

  ctx.audioClockMs(s, 30_000_000, 1_500);            // 首帧
  const second = ctx.audioClockMs(s, 30_021_333, 1_520); // +1024 采样 @48kHz
  const third = ctx.audioClockMs(s, 30_042_666, 1_545);

  assert.ok(Math.abs(second - 521.333) < 0.01, `第二帧应在 521.3ms，实际 ${second}`);
  assert.ok(Math.abs(third - 542.666) < 0.01, `第三帧应在 542.7ms，实际 ${third}`);
});

test('整条流按首帧归零，且只归零一次', () => {
  const ctx = load();
  const s = session();

  assert.equal(ctx.streamTimestampMs(s, 500), 0, '首帧应为 0');
  assert.equal(ctx.streamTimestampMs(s, 520), 20);
  assert.equal(ctx.streamTimestampMs(s, 1500), 1000);
  assert.equal(s.streamBaseMs, 500, '基准不应被后续帧改写');
});

test('音频先到时，视频帧不会被钳到 0（reviewer 担心的场景）', () => {
  const ctx = load();
  const s = session();

  // 音频先到：视频时钟 500ms
  const audioMs = ctx.audioClockMs(s, 30_000_000, 1_500);
  assert.equal(ctx.streamTimestampMs(s, audioMs), 0, '音频把流基准定在 500ms');

  // 视频 200ms 后才有第一帧：视频时钟 700ms
  const videoMs = 700;
  const videoTs = ctx.streamTimestampMs(s, videoMs);
  assert.ok(Math.abs(videoTs - 200) < 1e-9,
    `视频首帧应是音频之后 200ms，被钳到 0 说明对齐失效（实际 ${videoTs}）`);
});

test('音频时间戳早于基准时钳到 0，不产生负时间戳', () => {
  const ctx = load();
  const s = session();

  ctx.audioClockMs(s, 30_000_000, 1_500);       // 钉住偏移
  const earlier = ctx.audioClockMs(s, 29_999_000, 1_500); // 比首帧早 1ms（乱序）
  assert.equal(ctx.streamTimestampMs(s, earlier), 0);
});
