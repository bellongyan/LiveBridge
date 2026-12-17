/**
 * 局域网 LiveBridge 发现。
 *
 * <p>浏览器扩展不能发 UDP/组播，也不允许枚举网卡，所以这里用 HTTP 探测：
 * 先试本机、当前标签页所在主机和上次用过的地址，再让找到的服务端通过
 * `/api/dlna/info` 报出它自己的局域网 IP，据此扫对应 /24 网段。
 * 一个网段都没有时，才对几个常见 /24 做兜底扫描。
 *
 * <p>识别依据是 `/health` 返回里的 {@code service === 'livebridge'}，
 * 不依赖服务端口，误报率低。
 */
(() => {
  const DEFAULT_PORT = 8080;
  const PROBE_TIMEOUT_MS = 450;
  const INFO_TIMEOUT_MS = 900;
  const CONCURRENCY = 48;
  /** 最多扫几个网段，避免 VPN / 多网卡把范围放大。 */
  const MAX_SUBNETS = 3;
  /** 完全推导不出网段时的兜底顺序；找到服务即停。 */
  const FALLBACK_SUBNETS = ['192.168.1', '192.168.0', '192.168.31', '10.0.0'];

  function normalizePort(value) {
    const port = Number.parseInt(String(value == null ? '' : value), 10);
    return Number.isInteger(port) && port > 0 && port < 65536 ? port : DEFAULT_PORT;
  }

  function isPrivateIpv4(host) {
    const match = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(host || '');
    if (!match) {
      return false;
    }
    const parts = match.slice(1).map(Number);
    if (parts.some((part) => part > 255)) {
      return false;
    }
    const [a, b] = parts;
    return a === 10
      || (a === 192 && b === 168)
      || (a === 172 && b >= 16 && b <= 31)
      || (a === 169 && b === 254);
  }

  function subnetOf(host) {
    if (!isPrivateIpv4(host)) {
      return null;
    }
    return host.split('.').slice(0, 3).join('.');
  }

  function parseUrl(value) {
    try {
      const url = new URL(String(value || '').trim());
      return url.protocol === 'http:' || url.protocol === 'https:' ? url : null;
    } catch (ignored) {
      return null;
    }
  }

  function portOf(url) {
    if (!url) {
      return null;
    }
    return Number.parseInt(url.port, 10) || (url.protocol === 'https:' ? 443 : 80);
  }

  function baseUrl(host, port) {
    const value = host.includes(':') && !host.startsWith('[') ? `[${host}]` : host;
    return `http://${value}:${port}`;
  }

  function normalizeBase(value) {
    let text = String(value || '').trim();
    if (!text) {
      return '';
    }
    if (!/^https?:\/\//i.test(text)) {
      text = 'http://' + text;
    }
    return text.replace(/\/+$/, '');
  }

  function isLiveBridge(data) {
    return !!data && (data.service === 'livebridge'
      || (data.status === 'UP' && data.components && data.components.rtmp));
  }

  async function getJson(url, timeoutMs, signal) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    const forwardAbort = () => controller.abort();
    if (signal) {
      if (signal.aborted) {
        clearTimeout(timer);
        return null;
      }
      signal.addEventListener('abort', forwardAbort, { once: true });
    }
    try {
      const response = await fetch(url, { cache: 'no-store', signal: controller.signal });
      if (!response.ok) {
        return null;
      }
      return await response.json();
    } catch (ignored) {
      return null;
    } finally {
      clearTimeout(timer);
      if (signal) {
        signal.removeEventListener('abort', forwardAbort);
      }
    }
  }

  async function probe(host, port, signal) {
    const base = baseUrl(host, port);
    const data = await getJson(base + '/health', PROBE_TIMEOUT_MS, signal);
    if (!isLiveBridge(data)) {
      return null;
    }
    return {
      url: base,
      host,
      port,
      version: data.version || '',
      local: host === 'localhost' || host === '127.0.0.1'
    };
  }

  /** 固定并发跑一组探测，处理结果按完成顺序回调。 */
  async function runPool(tasks, worker, concurrency, signal, onProgress) {
    let next = 0;
    let done = 0;
    const runners = Array.from({ length: Math.min(concurrency, tasks.length) }, async () => {
      for (;;) {
        if (signal && signal.aborted) {
          return;
        }
        const index = next++;
        if (index >= tasks.length) {
          return;
        }
        await worker(tasks[index]);
        done++;
        if (onProgress) {
          onProgress(done, tasks.length);
        }
      }
    });
    await Promise.all(runners);
  }

  function compareHost(a, b) {
    const pa = a.split('.').map(Number);
    const pb = b.split('.').map(Number);
    for (let i = 0; i < 4; i++) {
      const diff = (pa[i] || 0) - (pb[i] || 0);
      if (diff !== 0) {
        return diff;
      }
    }
    return 0;
  }

  function rank(server) {
    if (server.host === 'localhost') {
      return 0;
    }
    if (server.host === '127.0.0.1') {
      return 1;
    }
    return isPrivateIpv4(server.host) ? 2 : 3;
  }

  function sortServers(servers) {
    return [...servers].sort((a, b) => rank(a) - rank(b)
      || (isPrivateIpv4(a.host) && isPrivateIpv4(b.host) ? compareHost(a.host, b.host) : a.host.localeCompare(b.host)));
  }

  /**
   * 扫描局域网。
   *
   * @param {object} options
   * @param {number|string} options.port       服务端口（默认 8080）
   * @param {string} [options.tabUrl]          当前标签页地址，用来推导网段
   * @param {string[]} [options.seedUrls]      上次用过的服务地址，优先探测
   * @param {string[]} [options.subnetHints]   上次扫描过的 /24 前缀，换端口时优先复用
   * @param {boolean} [options.quick]          只探测已知入口，不扫网段（改端口时用）
   * @param {boolean} [options.allowFallback]  没有任何网段线索时，是否扫常见网段
   * @param {AbortSignal} [options.signal]     中止扫描
   * @param {(servers: object[]) => void} [options.onPartial] 每发现一台就回调，便于边扫边展示
   * @param {(progress: {phase: string, done: number, total: number}) => void} [options.onProgress]
   * @returns {Promise<{servers: object[], subnets: string[]}>} 去重排序后的服务列表与用到的网段
   */
  async function scan(options = {}) {
    const port = normalizePort(options.port);
    const signal = options.signal;
    const onPartial = typeof options.onPartial === 'function' ? options.onPartial : () => {};
    const onProgress = typeof options.onProgress === 'function' ? options.onProgress : () => {};

    const found = new Map();
    const scanned = new Set();
    const subnets = new Set();
    const bootstrap = [];

    // 上次扫描过的网段：换端口时优先扫这些，避免每次从常见网段重新猜
    for (const hint of Array.isArray(options.subnetHints) ? options.subnetHints : []) {
      if (/^\d{1,3}\.\d{1,3}\.\d{1,3}$/.test(hint) && isPrivateIpv4(`${hint}.1`)) {
        subnets.add(hint);
      }
    }
    const addBootstrap = (host, candidatePort) => {
      if (!host) {
        return;
      }
      const key = `${host}:${candidatePort}`;
      if (bootstrap.some((item) => `${item.host}:${item.port}` === key)) {
        return;
      }
      bootstrap.push({ host, port: candidatePort });
    };

    const report = () => onPartial(sortServers(found.values()));
    const addServer = (server) => {
      if (!server) {
        return;
      }
      // localhost 与 127.0.0.1 是同一台机器的同端口，只保留一个
      if (server.host === '127.0.0.1' && found.has(`http://localhost:${server.port}`)) {
        return;
      }
      if (server.host === 'localhost') {
        found.delete(`http://127.0.0.1:${server.port}`);
      }
      if (!found.has(server.url)) {
        found.set(server.url, server);
        report();
      }
    };

    const probeAndAdd = async (host, candidatePort) => {
      const key = `${host}:${candidatePort}`;
      if (scanned.has(key)) {
        return null;
      }
      scanned.add(key);
      const server = await probe(host, candidatePort, signal);
      addServer(server);
      return server;
    };

    // 1. 已知入口：本机、当前标签页、上次用过的地址
    addBootstrap('localhost', port);
    addBootstrap('127.0.0.1', port);

    const tabUrl = parseUrl(options.tabUrl);
    const tabHost = tabUrl ? tabUrl.hostname.replace(/^\[|\]$/g, '') : '';
    const tabPort = portOf(tabUrl);
    if (tabHost) {
      addBootstrap(tabHost, port);
      if (tabPort && tabPort !== port) {
        addBootstrap(tabHost, tabPort);
      }
      if (isPrivateIpv4(tabHost)) {
        subnets.add(subnetOf(tabHost));
      }
    }

    for (const seed of Array.isArray(options.seedUrls) ? options.seedUrls : []) {
      const url = parseUrl(seed);
      if (!url) {
        continue;
      }
      const host = url.hostname.replace(/^\[|\]$/g, '');
      const seedPort = portOf(url) || port;
      if (isPrivateIpv4(host)) {
        addBootstrap(host, seedPort);
        subnets.add(subnetOf(host));
      } else if (host === 'localhost' || host === '127.0.0.1') {
        addBootstrap(host, seedPort);
      }
    }

    onProgress({ phase: 'bootstrap', done: 0, total: bootstrap.length });
    let bootstrapDone = 0;
    await runPool(bootstrap, async (item) => {
      await probeAndAdd(item.host, item.port);
      onProgress({ phase: 'bootstrap', done: ++bootstrapDone, total: bootstrap.length });
    }, 4, signal);

    // 2. 问每个已知服务端要它的局域网地址，用来推导网段。
    //    这些地址只是同一实例的别名，不单独列进下拉框，避免同一个服务出现多条。
    const knownServers = [...found.values()];
    const infos = await Promise.all(knownServers.map(async (server) => {
      const info = await getJson(server.url + '/api/dlna/info', INFO_TIMEOUT_MS, signal);
      return info && Array.isArray(info.hosts) ? info.hosts.filter(isPrivateIpv4) : [];
    }));
    const localAliases = new Set();
    for (let i = 0; i < knownServers.length; i++) {
      if (knownServers[i].local) {
        infos[i].forEach((host) => localAliases.add(host));
      }
      for (const host of infos[i]) {
        const subnet = subnetOf(host);
        if (subnet) {
          subnets.add(subnet);
        }
      }
    }

    // 3. 扫推导出的 /24；一个都没有时才对常见网段兜底
    const sweepOnce = async (subnet) => {
      const hosts = [];
      for (let i = 1; i <= 254; i++) {
        const host = `${subnet}.${i}`;
        // 本机服务自报的局域网别名不重复列出来，避免同一个实例出现两条
        if (localAliases.has(host) || scanned.has(`${host}:${port}`)) {
          continue;
        }
        hosts.push({ host, port });
      }
      let done = 0;
      onProgress({ phase: 'sweep', done: 0, total: hosts.length });
      await runPool(hosts, async (item) => {
        await probeAndAdd(item.host, item.port);
        onProgress({ phase: 'sweep', done: ++done, total: hosts.length });
      }, CONCURRENCY, signal);
    };

    const chosenSubnets = [...subnets].slice(0, MAX_SUBNETS);
    if (!options.quick) {
      if (chosenSubnets.length > 0) {
        for (const subnet of chosenSubnets) {
          if (signal && signal.aborted) {
            break;
          }
          await sweepOnce(subnet);
        }
      } else if (options.allowFallback) {
        // 没有任何网段线索：按常见家用网段顺序扫，找到就停
        for (const subnet of FALLBACK_SUBNETS) {
          if (signal && signal.aborted || found.size > 0) {
            break;
          }
          await sweepOnce(subnet);
        }
      }
    }

    return {
      servers: sortServers(found.values()),
      subnets: [...subnets].slice(0, MAX_SUBNETS)
    };
  }

  const api = {
    DEFAULT_PORT,
    normalizePort,
    normalizeBase,
    isPrivateIpv4,
    subnetOf,
    parseUrl,
    portOf,
    baseUrl,
    scan
  };
  if (typeof globalThis !== 'undefined') {
    globalThis.LiveBridgeDiscovery = api;
  }
  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  }
})();