/**
 * discovery.js 的扫描逻辑测试。
 *
 * 用桩 fetch 模拟局域网：只有指定 IP 的 /health 返回 LiveBridge 标识，
 * 重点验证「只扫私有网段」「从服务端自报地址补全入口」「找不到网段时按常见网段兜底」。
 *
 * 跑法：{@code node --test extension/test/discovery.test.mjs}
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const source = fs.readFileSync(path.join(here, '..', 'discovery.js'), 'utf8');

function loadDiscovery(fetchImpl) {
  const context = vm.createContext({
    fetch: fetchImpl,
    AbortController,
    URL,
    setTimeout,
    clearTimeout,
    console
  });
  vm.runInContext(source, context);
  assert.ok(context.LiveBridgeDiscovery, 'discovery.js 应挂到 globalThis 上');
  return context.LiveBridgeDiscovery;
}

function liveServer(visited) {
  return async (url) => {
    const parsed = new URL(url);
    visited.push(parsed.hostname);
    if (parsed.pathname === '/health' && parsed.hostname === '127.0.0.1' && parsed.port === '8080') {
      return json({ service: 'livebridge', status: 'UP', version: '1.0.0' });
    }
    if (parsed.pathname === '/health' && parsed.hostname === '192.168.1.10') {
      return json({ service: 'livebridge', status: 'UP', version: '1.0.0' });
    }
    if (parsed.pathname === '/api/dlna/info' && parsed.hostname === '127.0.0.1') {
      return json({ hosts: ['192.168.1.10'], httpPort: 8080 });
    }
    throw new TypeError('Failed to fetch');
  };
}

function json(value) {
  return { ok: true, json: async () => value };
}

test('端口规范化：非法值回落到 8080', () => {
  const discovery = loadDiscovery(async () => json({}));
  assert.equal(discovery.normalizePort('9000'), 9000);
  assert.equal(discovery.normalizePort('0'), 8080);
  assert.equal(discovery.normalizePort('abc'), 8080);
  assert.equal(discovery.normalizePort('65536'), 8080);
});

test('只把 RFC1918 地址当作可扫描网段', () => {
  const discovery = loadDiscovery(async () => json({}));
  assert.equal(discovery.isPrivateIpv4('192.168.1.5'), true);
  assert.equal(discovery.isPrivateIpv4('10.0.0.2'), true);
  assert.equal(discovery.isPrivateIpv4('172.20.1.1'), true);
  assert.equal(discovery.isPrivateIpv4('172.32.1.1'), false);
  assert.equal(discovery.isPrivateIpv4('8.8.8.8'), false);
  assert.equal(discovery.isPrivateIpv4('fe80::1'), false);
  assert.equal(discovery.subnetOf('192.168.112.233'), '192.168.112');
  assert.equal(discovery.subnetOf('8.8.8.8'), null);
});

test('本机服务的局域网别名不重复展示，但仍会扫描该网段', async () => {
  const visited = [];
  const discovery = loadDiscovery(liveServer(visited));

  const result = await discovery.scan({
    port: 8080,
    tabUrl: 'http://192.168.1.5/some/page'
  });
  const servers = result.servers;

  const urls = Array.from(servers, (server) => server.url);
  assert.deepEqual(urls, ['http://127.0.0.1:8080'], '本机服务只保留一条地址');
  assert.equal(servers[0].local, true);
  assert.deepEqual(Array.from(result.subnets), ['192.168.1'], '应记录扫描过的网段');

  for (const host of visited) {
    assert.ok(host === '127.0.0.1' || host === 'localhost' || host.startsWith('192.168.1.'),
      '不应扫描公网或其它网段：' + host);
  }
  assert.ok(visited.includes('192.168.1.2'), '应根据服务端自报地址扫描对应网段');
  assert.ok(!visited.includes('192.168.1.10'), '本机服务的局域网别名不应重复探测');
});

test('快速模式只探测已知入口，不扫网段', async () => {
  const visited = [];
  const discovery = loadDiscovery(async (url) => {
    const parsed = new URL(url);
    visited.push(parsed.hostname);
    if (parsed.pathname === '/health' && parsed.hostname === '127.0.0.1') {
      return json({ service: 'livebridge', status: 'UP' });
    }
    if (parsed.pathname === '/api/dlna/info' && parsed.hostname === '127.0.0.1') {
      return json({ hosts: ['192.168.1.10'] });
    }
    throw new TypeError('Failed to fetch');
  });

  const result = await discovery.scan({ port: 8080, quick: true });

  assert.deepEqual(Array.from(result.servers, (server) => server.url), ['http://127.0.0.1:8080']);
  assert.ok(!visited.some((host) => host.startsWith('192.168.1.')), '改端口时不应扫整个网段');
});

test('完全没有网段线索时按常见网段兜底，找到服务即停', async () => {
  const visited = [];
  const discovery = loadDiscovery(async (url) => {
    const parsed = new URL(url);
    visited.push(parsed.hostname);
    if (parsed.pathname === '/health' && parsed.hostname === '192.168.1.42') {
      return json({ service: 'livebridge', status: 'UP' });
    }
    throw new TypeError('Failed to fetch');
  });

  const result = await discovery.scan({ port: 8080, allowFallback: true });

  assert.deepEqual(Array.from(result.servers, (server) => server.url), ['http://192.168.1.42:8080']);
  assert.ok(visited.includes('192.168.1.42'));
  assert.ok(!visited.some((host) => host.startsWith('10.') || host.startsWith('172.')),
    '找到 192.168.1 段后不应继续扫后续兜底网段');
});