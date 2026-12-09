/**
 * Popup：配置 + 启动/停止。
 *
 * 只有 popup 能拿到 tabCapture.getMediaStreamId —— 它需要用户手势，
 * 所以流程是：popup 取 streamId → 交给 service worker → 转给 offscreen 执行。
 */

const els = {
  server: document.getElementById('server'),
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

init();

async function init() {
  const saved = await chrome.storage.local.get(['server', 'maxHeight', 'bitrate', 'audio']);
  if (saved.server) els.server.value = saved.server;
  if (saved.maxHeight) els.maxHeight.value = String(saved.maxHeight);
  if (saved.bitrate) els.bitrate.value = String(saved.bitrate);
  els.audio.checked = !!saved.audio;

  els.action.addEventListener('click', () => {
    if (els.action.classList.contains('stop')) {
      stopStream();
    } else {
      startStream();
    }
  });
  els.refresh.addEventListener('click', loadRooms);
  els.server.addEventListener('change', () => {
    saveSettings();
    loadRooms();
  });
  [els.maxHeight, els.bitrate, els.audio].forEach((el) => el.addEventListener('change', saveSettings));

  await loadRooms();
  await poll();
  polling = setInterval(poll, 800);
  window.addEventListener('unload', () => clearInterval(polling));
}

function saveSettings() {
  chrome.storage.local.set({
    server: normalizeServer(els.server.value),
    maxHeight: Number(els.maxHeight.value),
    bitrate: Number(els.bitrate.value),
    audio: els.audio.checked
  });
}

// ---------------------------------------------------------------------------
// 房间列表
// ---------------------------------------------------------------------------

async function loadRooms() {
  const base = normalizeServer(els.server.value);
  els.room.innerHTML = '<option value="">加载中…</option>';
  try {
    const response = await fetch(base + '/api/rooms', { cache: 'no-store' });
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
    els.room.innerHTML = '<option value="">无法连接服务</option>';
    showNotice('读取房间失败：' + (err.message || err) + '。请确认 LiveBridge 已启动，且地址正确。', true);
  }
}

function updatePlayerLink() {
  const base = normalizeServer(els.server.value);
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
        server: normalizeServer(els.server.value),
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
  [els.server, els.room, els.refresh, els.maxHeight, els.bitrate, els.audio]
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

function normalizeServer(server) {
  let value = (server || '').trim() || 'http://localhost:8080';
  if (!/^https?:\/\//i.test(value)) {
    value = 'http://' + value;
  }
  return value.replace(/\/+$/, '');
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
