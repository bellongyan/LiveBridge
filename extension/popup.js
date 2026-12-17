/**
 * Popup：服务发现 + 配置 + 启动/停止。
 *
 * 只有 popup 能拿到 tabCapture.getMediaStreamId —— 它需要用户手势，
 * 所以流程是：popup 取 streamId → 交给 service worker → 转给 offscreen 执行。
 *
 * 服务地址不再手写：自动扫描局域网里的 LiveBridge，在下拉框里选。
 * 扫描范围由「本机 / 当前标签页 / 上次用过的地址」推导，详见 discovery.js。
 */

const { DEFAULT_PORT, normalizePort, normalizeBase, parseUrl, portOf, isPrivateIpv4, subnetOf, scan } =
  window.LiveBridgeDiscovery;

const MANUAL = '__manual__';
const CACHE_TTL_MS = 60_000;

const els = {
  server: document.getElementById('server'),
  serverManual: document.getElementById('serverManual'),
  scanHint: document.getElementById('scanHint'),
  rescan: document.getElementById('rescan'),
  port: document.getElementById('port'),
  room: document.getElementById('room'),
  refresh: document.getElementById('refresh'),
  maxHeight: document.getElementById('maxHeight'),
  bitrate: document.getElementById('bitrate'),
  audio: document.getElementById('audio'),
  action: document.getElementById('action'),
  badge: document.getElementById('badge'),
  stats: document.getElementById('stats'),
  notice: document.getElementById('notice'),
  playerLink: document.getElementById('playerLink'),
  statTime: document.getElementById('statTime'),
  statKbps: document.getElementById('statKbps'),
  statFrames: document.getElementById('statFrames'),
  statRes: document.getElementById('statRes')
};

let polling = null;
let scanController = null;
let scanTask = null;
let lastNonManualServer = '';
let lastSubnets = [];
let roomsRequestSeq = 0;

init();

async function init() {
  const saved = await chrome.storage.local.get([
    'server', 'port', 'maxHeight', 'bitrate', 'audio', 'discoveryCache'
  ]);
  if (saved.maxHeight) els.maxHeight.value = String(saved.maxHeight);
  if (saved.bitrate) els.bitrate.value = String(saved.bitrate);
  els.audio.checked = !!saved.audio;

  const savedServer = normalizeBase(saved.server);
  const port = normalizePort(saved.port || portOf(parseUrl(savedServer)) || DEFAULT_PORT);
  els.port.value = String(port);

  // 先把上次地址放进下拉，保证扫描期间也能立刻选房间
  if (savedServer) {
    applyServers([], savedServer);
  } else {
    renderServerPlaceholder('正在扫描局域网…');
  }

  els.action.addEventListener('click', () => {
    if (els.action.classList.contains('stop')) {
      stopStream();
    } else {
      startStream();
    }
  });
  els.refresh.addEventListener('click', loadRooms);
  els.rescan.addEventListener('click', () => discover({ force: true, fallback: true }));
  els.port.addEventListener('change', async () => {
    els.port.value = String(normalizePort(els.port.value));
    saveSettings();
    await discover({ force: true, reset: true, quick: true });
  });
  els.server.addEventListener('change', onServerChanged);
  els.serverManual.addEventListener('change', onManualServerChanged);
  [els.maxHeight, els.bitrate, els.audio].forEach((el) => el.addEventListener('change', saveSettings));

  loadRooms();
  autoDiscover(saved.discoveryCache, port);
  await poll();
  polling = setInterval(poll, 800);
  window.addEventListener('unload', () => {
    clearInterval(polling);
    if (scanController) {
      scanController.abort();
    }
  });
}

// ---------------------------------------------------------------------------
// 服务发现
// ---------------------------------------------------------------------------

async function autoDiscover(cache, port) {
  if (cache && cache.port === port && Array.isArray(cache.servers)
      && Date.now() - (cache.at || 0) < CACHE_TTL_MS) {
    lastSubnets = Array.isArray(cache.subnets) ? cache.subnets : [];
    const selected = applyServers(cache.servers, currentServer());
    setHint(cache.servers.length
      ? `发现 ${cache.servers.length} 个地址（缓存）`
      : '未发现 LiveBridge 服务');
    if (selected) {
      syncPortFromServer(selected);
      saveSettings();
      await loadRooms();
    }
    return;
  }
  await discover();
}

/** 串行化扫描：正在扫时再点扫描或改端口，先中止上一轮再重新开始。 */
async function discover(options = {}) {
  if (scanTask) {
    if (!options.force) {
      return;
    }
    if (scanController) {
      scanController.abort();
    }
    try {
      await scanTask;
    } catch (ignored) {
      // 上一轮被中止
    }
  }
  const task = runDiscover(options);
  scanTask = task;
  try {
    await task;
  } finally {
    if (scanTask === task) {
      scanTask = null;
    }
  }
}

async function runDiscover(options) {
  const controller = new AbortController();
  scanController = controller;
  els.rescan.disabled = true;

  const port = normalizePort(els.port.value);
  els.port.value = String(port);
  const reset = !!options.reset;
  const preferred = reset ? '' : currentServer();
  const seeds = [];
  if (reset) {
    // 改端口时用上一个地址的主机 + 新端口作为线索
    const previous = parseUrl(lastNonManualServer);
    if (previous) {
      seeds.push(`http://${previous.hostname}:${port}`);
    }
    renderServerPlaceholder('正在扫描局域网…');
  } else if (preferred) {
    seeds.push(preferred);
  }
  const tabUrl = await activeTabUrl();
  const manualFallback = reset && seeds.length > 0 ? seeds[0] : '';
  const quick = !!options.quick;
  const allowFallback = !!options.fallback;
  let discoveredCount = 0;
  const applyPartial = (partial) => {
    discoveredCount = partial.length;
    const before = currentServer();
    const selected = applyServers(partial, reset ? '' : before, {
      ignoreCurrent: reset,
      manualFallback
    });
    // 扫到第一台就先把房间加载出来，不用等整个网段扫完
    if (selected && selected !== before) {
      loadRooms();
    }
  };

  setHint('正在探测本机与当前页面…');
  try {
    const result = await scan({
      port,
      tabUrl,
      seedUrls: seeds,
      subnetHints: lastSubnets,
      quick,
      allowFallback,
      signal: controller.signal,
      onPartial: (partial) => {
        applyPartial(partial);
      },
      onProgress: (progress) => {
        if (progress.phase === 'bootstrap') {
          setHint('正在探测本机与当前页面…');
        } else if (progress.phase === 'sweep' && progress.total > 0) {
          setHint(discoveredCount > 0
            ? `已发现 ${discoveredCount} 个地址，继续扫描 ${progress.done}/${progress.total}…`
            : `扫描局域网：${progress.done}/${progress.total}`);
        }
      }
    });
    if (controller.signal.aborted) {
      return;
    }
    const servers = Array.isArray(result) ? result : result.servers || [];
    lastSubnets = Array.isArray(result && result.subnets) ? result.subnets : [];
    const selected = applyServers(servers, preferred, {
      ignoreCurrent: reset,
      manualFallback
    });
    if (servers.length > 0) {
      setHint(`发现 ${servers.length} 个地址`);
    } else if (quick) {
      setHint(`端口 ${port} 未发现服务，可点 ↻ 扫描局域网`, true);
    } else if (!allowFallback) {
      setHint('未发现 LiveBridge 服务；可点 ↻ 扫描常见网段，或手动输入地址', true);
    } else {
      setHint('未发现 LiveBridge 服务，请确认服务已启动且与浏览器在同一局域网', true);
    }
    await chrome.storage.local.set({
      discoveryCache: { port, at: Date.now(), servers, subnets: lastSubnets }
    });
    if (selected || els.server.value === MANUAL) {
      if (selected) {
        syncPortFromServer(selected);
      }
      saveSettings();
      await loadRooms();
    }
  } catch (err) {
    if (!controller.signal.aborted) {
      setHint('扫描失败：' + (err.message || err), true);
    }
  } finally {
    if (scanController === controller) {
      scanController = null;
    }
    els.rescan.disabled = false;
  }
}

/** 重建下拉框；尽量保留当前选中项，找不到时保留「上次使用」的地址。 */
function applyServers(servers, preferred, options = {}) {
  const list = Array.isArray(servers) ? servers : [];
  const urls = new Set(list.map((server) => server.url));
  const keep = normalizeBase(preferred);
  const items = [];

  if (keep && !urls.has(keep)) {
    items.push({ value: keep, label: `${keep}（上次使用）` });
  }
  for (const server of list) {
    items.push({
      value: server.url,
      label: server.local ? `${server.url}（本机）` : server.url
    });
  }
  items.push({ value: MANUAL, label: '手动输入地址…' });

  const current = els.server.value;
  let selected = '';
  // 扫描过程中用户切到「手动输入」：不要把他拽回下拉选项
  if (!options.ignoreCurrent && current === MANUAL) {
    selected = MANUAL;
  }
  if (!selected && keep && urls.has(keep)) {
    selected = keep;
  }
  if (!selected && !options.ignoreCurrent && current && current !== MANUAL
      && urls.has(current)) {
    selected = current;
  }
  if (!selected && list.length > 0) {
    selected = list[0].url;
  }
  if (!selected && keep) {
    selected = keep;
  }
  if (!selected) {
    selected = MANUAL;
  }

  els.server.innerHTML = items.map((item) =>
    `<option value="${escapeHtml(item.value)}">${escapeHtml(item.label)}</option>`
  ).join('');
  els.server.value = selected;
  els.serverManual.hidden = selected !== MANUAL;
  if (selected === MANUAL) {
    const fallback = normalizeBase(options.manualFallback);
    if (fallback) {
      els.serverManual.value = fallback;
    } else if (!els.serverManual.value) {
      els.serverManual.value = lastNonManualServer;
    }
  } else {
    lastNonManualServer = selected;
    rememberSubnet(selected);
    // 让「手动输入」切过去时看到的就是当前地址
    els.serverManual.value = selected;
  }
  return selected === MANUAL ? '' : selected;
}

/** 记住私有地址所在的 /24，换端口或下次打开时优先扫这个网段。 */
function rememberSubnet(server) {
  const url = parseUrl(server);
  const host = url ? url.hostname.replace(/^\[|\]$/g, '') : '';
  if (!isPrivateIpv4(host)) {
    return;
  }
  const subnet = subnetOf(host);
  if (subnet) {
    lastSubnets = [subnet, ...lastSubnets.filter((item) => item !== subnet)].slice(0, 3);
  }
}

function renderServerPlaceholder(text) {
  els.server.innerHTML = `<option value="">${escapeHtml(text)}</option>`;
  els.serverManual.hidden = true;
}

async function onServerChanged() {
  const manual = els.server.value === MANUAL;
  els.serverManual.hidden = !manual;
  if (manual) {
    if (!els.serverManual.value) {
      els.serverManual.value = lastNonManualServer;
    }
    els.serverManual.focus();
    return;
  }
  const server = currentServer();
  syncPortFromServer(server);
  lastNonManualServer = server;
  rememberSubnet(server);
  saveSettings();
  await loadRooms();
}

function syncPortFromServer(server) {
  const port = portOf(parseUrl(server));
  if (port) {
    els.port.value = String(port);
  }
}

async function onManualServerChanged() {
  const value = normalizeBase(els.serverManual.value);
  if (!value) {
    showNotice('请输入服务地址，例如 http://192.168.1.8:8080', true);
    return;
  }
  els.serverManual.value = value;
  syncPortFromServer(value);
  lastNonManualServer = value;
  rememberSubnet(value);
  saveSettings();
  await loadRooms();
}

function currentServer() {
  if (!els.server) {
    return '';
  }
  if (els.server.value === MANUAL) {
    return normalizeBase(els.serverManual.value);
  }
  return normalizeBase(els.server.value);
}

function setHint(text, isError) {
  els.scanHint.textContent = text;
  els.scanHint.className = 'hint' + (isError ? ' warn' : '');
}

async function activeTabUrl() {
  try {
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
    return tab ? tab.url || '' : '';
  } catch (ignored) {
    return '';
  }
}

// ---------------------------------------------------------------------------
// 房间列表
// ---------------------------------------------------------------------------

async function loadRooms() {
  const base = currentServer();
  const seq = ++roomsRequestSeq;
  if (!base) {
    els.room.innerHTML = '<option value="">请先选择服务地址</option>';
    updatePlayerLink();
    return;
  }
  els.room.innerHTML = '<option value="">加载中…</option>';
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 4000);
  try {
    const response = await fetch(base + '/api/rooms', { cache: 'no-store', signal: controller.signal });
    if (seq !== roomsRequestSeq) {
      return;
    }
    if (!response.ok) {
      throw new Error('HTTP ' + response.status);
    }
    const data = await response.json();
    const rooms = data.rooms || [];
    if (rooms.length === 0) {
      els.room.innerHTML = '<option value="">还没有直播间，请先在服务端创建</option>';
    } else {
      els.room.innerHTML = rooms.map((room) => {
        const suffix = room.online ? '（直播中）' : '';
        // 已经在直播的房间禁选：一个房间只能一路流，选了也必然被服务端拒
        return `<option value="${escapeHtml(room.streamKey)}"${room.online ? ' disabled' : ''}>`
          + `${escapeHtml(room.name)}${suffix}</option>`;
      }).join('');
      // 默认选第一个空闲房间（多标签页并行时这一点很关键）
      const freeRoom = rooms.find((room) => !room.online);
      if (freeRoom) {
        els.room.value = freeRoom.streamKey;
      }
    }
    hideNotice();
    updatePlayerLink();
  } catch (err) {
    if (seq !== roomsRequestSeq) {
      return;
    }
    els.room.innerHTML = '<option value="">无法连接服务</option>';
    const reason = err && err.name === 'AbortError' ? '连接超时' : (err.message || err);
    showNotice('读取房间失败：' + reason + '。请确认 LiveBridge 已启动，且地址/端口正确。', true);
  } finally {
    clearTimeout(timer);
  }
}

function updatePlayerLink() {
  const base = currentServer();
  const key = els.room.value;
  els.playerLink.href = key ? `${base}/player.html?key=${encodeURIComponent(key)}` : `${base}/player.html`;
}

// ---------------------------------------------------------------------------
// 启动 / 停止
// ---------------------------------------------------------------------------

async function startStream() {
  const streamKey = els.room.value;
  if (!streamKey) {
    showNotice('请先选择一个直播间', true);
    return;
  }
  const server = currentServer();
  if (!server) {
    showNotice('请先选择一个服务地址', true);
    return;
  }

  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  if (!tab || tab.id == null) {
    showNotice('找不到当前标签页', true);
    return;
  }
  if (tab.url && !/^https?:/i.test(tab.url)) {
    showNotice('这个页面不能采集（chrome:// 等受保护页面无法捕获）', true);
    return;
  }

  els.action.disabled = true;
  els.action.textContent = '正在启动…';

  try {
    // 需要用户手势，且必须在 popup / service worker 里调用
    const streamId = await chrome.tabCapture.getMediaStreamId({ targetTabId: tab.id });
    const response = await chrome.runtime.sendMessage({
      type: 'start',
      options: {
        streamId,
        tabId: tab.id,
        pageTitle: tab.title || '',
        streamKey,
        server,
        maxHeight: Number(els.maxHeight.value),
        bitrate: Number(els.bitrate.value),
        fps: 30,
        audio: els.audio.checked
      }
    });
    if (!response || !response.ok) {
      throw new Error((response && response.error) || '启动失败');
    }
    showNotice('已开始推流：' + streamKey, false, true);
    updatePlayerLink();
  } catch (err) {
    showNotice(err.message || String(err), true);
  } finally {
    els.action.disabled = false;
    await poll();
  }
}

async function stopStream() {
  els.action.disabled = true;
  try {
    const tab = await activeTab();
    await chrome.runtime.sendMessage({ type: 'stop', tabId: tab ? tab.id : null });
  } catch (ignored) {
    // service worker 可能已休眠
  }
  els.action.disabled = false;
  hideNotice();
  await poll();
}

// ---------------------------------------------------------------------------
// 状态渲染
// ---------------------------------------------------------------------------

async function poll() {
  let state = { running: false, total: 0, others: [] };
  try {
    const tab = await activeTab();
    state = (await chrome.runtime.sendMessage({ type: 'getState', tabId: tab ? tab.id : null })) || state;
  } catch (ignored) {
    // SW 唤醒中，下一轮再取
  }
  render(state);
}

function render(state) {
  const live = !!state.running;

  els.badge.textContent = live ? '直播中' : '未开始';
  els.badge.classList.toggle('live', live);

  els.action.textContent = live ? '停止直播' : '开始直播当前标签页';
  els.action.classList.toggle('stop', live);

  els.stats.hidden = !live;
  [els.server, els.serverManual, els.rescan, els.port, els.room, els.refresh,
    els.maxHeight, els.bitrate, els.audio]
    .forEach((el) => { el.disabled = live; });

  // 本标签页在直播时，把下拉框对齐到它正在推的那个房间
  if (live && state.streamKey && els.room.value !== state.streamKey) {
    const option = [...els.room.options].find((item) => item.value === state.streamKey);
    if (option) {
      els.room.value = state.streamKey;
    }
  }

  if (live && state.stats) {
    const startedAt = state.startedAt || Date.now();
    els.statTime.textContent = formatDuration(Date.now() - startedAt);
    els.statKbps.textContent = state.stats.kbps || 0;
    els.statFrames.textContent = state.stats.frames || 0;
    els.statRes.textContent = state.stats.width ? state.stats.width + '×' + state.stats.height : '-';
  }

  // 其它标签页也在直播时提示一句，避免以为"插件坏了"
  if (!live && state.others && state.others.length > 0) {
    const keys = state.others.map((item) => item.streamKey).join('、');
    showNotice('另有 ' + state.others.length + ' 个标签页正在直播（' + keys + '），本页可以再开一路。', false, true);
  } else if (!live && !state.error) {
    const text = els.notice.textContent || '';
    if (text.indexOf('另有') === 0) {
      hideNotice();
    }
  }

  if (state.error) {
    showNotice(state.error, true);
  } else if (live && state.warning) {
    // 推流正常但降级了（例如音频编码不被支持）——必须让用户看见
    showNotice(state.warning, false);
  }
}

async function activeTab() {
  try {
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
    return tab || null;
  } catch (ignored) {
    return null;
  }
}

// ---------------------------------------------------------------------------
// 工具
// ---------------------------------------------------------------------------

function saveSettings() {
  const server = currentServer();
  chrome.storage.local.set({
    server,
    port: normalizePort(els.port.value),
    maxHeight: Number(els.maxHeight.value),
    bitrate: Number(els.bitrate.value),
    audio: els.audio.checked
  });
}

function formatDuration(ms) {
  const total = Math.max(0, Math.floor(ms / 1000));
  const minutes = String(Math.floor(total / 60)).padStart(2, '0');
  const seconds = String(total % 60).padStart(2, '0');
  const hours = Math.floor(total / 3600);
  return hours > 0 ? `${hours}:${minutes}:${seconds}` : `${minutes}:${seconds}`;
}

function showNotice(text, isError, isOk) {
  els.notice.textContent = text;
  els.notice.hidden = false;
  els.notice.className = 'notice' + (isError ? '' : isOk ? ' ok' : '');
}

function hideNotice() {
  els.notice.hidden = true;
  els.notice.textContent = '';
}

function escapeHtml(value) {
  return String(value == null ? '' : value)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}