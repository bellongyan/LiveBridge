/**
 * background.js 的状态机测试（桩环境，不需要真实浏览器）。
 *
 * <p>用 node:test 跑：{@code node --test extension/test/}
 *
 * <p>重点覆盖 M4：offscreen 上报 state='error' 时会话被删除，错误必须仍然能被 popup 读到，
 * 且在 TTL 之后自动失效。
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const source = fs.readFileSync(path.join(here, '..', 'background.js'), 'utf8');

/** 造一个可被 background.js 使用的假 chrome + 可控时钟。 */
function loadBackground() {
  const clock = { now: 1_000_000 };
  const chrome = {
    runtime: {
      onMessage: { addListener() {} },
      getContexts: async () => [],
      sendMessage: async () => ({ sessions: [] })
    },
    action: {
      setBadgeText: async () => {},
      setBadgeBackgroundColor: async () => {}
    },
    offscreen: {
      hasDocument: async () => false,
      createDocument: async () => {},
      closeDocument: async () => {}
    }
  };
  const context = vm.createContext({
    chrome,
    console,
    Map,
    Date: { now: () => clock.now },
    setTimeout,
    clearTimeout
  });
  vm.runInContext(source, context);
  return { context, clock };
}

test('error 状态在会话被删除后仍能被 popup 读到', () => {
  const { context } = loadBackground();
  const tabId = '42';

  context.handleStatus({ state: 'live', tabId, streamKey: 'abc123', startedAt: 1, stats: null });
  assert.equal(context.describe(tabId).running, true);

  context.handleStatus({ state: 'error', tabId, error: '推流连接被关闭（1006 ）' });

  const state = context.describe(tabId);
  assert.equal(state.running, false, '出错后会话应被移除');
  assert.equal(state.error, '推流连接被关闭（1006 ）', '错误原因必须仍然可见');
});

test('错误在 TTL 之后自动失效', () => {
  const { context, clock } = loadBackground();
  const tabId = '7';

  context.handleStatus({ state: 'live', tabId, streamKey: 'abc123' });
  context.handleStatus({ state: 'error', tabId, error: '编码失败' });
  assert.equal(context.describe(tabId).error, '编码失败');

  clock.now += 61_000;
  assert.equal(context.describe(tabId).error, null, '超过 60s 后不应再显示旧错误');
});

test('正常停止不产生错误提示', () => {
  const { context } = loadBackground();
  const tabId = '9';

  context.handleStatus({ state: 'live', tabId, streamKey: 'abc123' });
  context.handleStatus({ state: 'stopped', tabId });

  const state = context.describe(tabId);
  assert.equal(state.running, false);
  assert.equal(state.error, null);
});

test('warning 随会话保留，用于展示降级原因', () => {
  const { context } = loadBackground();
  const tabId = '11';

  context.handleStatus({
    state: 'live', tabId, streamKey: 'abc123',
    warning: '标签页声音未能推流（已降级为纯视频）：不支持 AAC'
  });

  assert.equal(context.describe(tabId).running, true);
  assert.match(context.describe(tabId).warning, /降级为纯视频/);
});
