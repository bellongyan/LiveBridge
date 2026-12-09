/**
 * Service Worker：只管状态与调度，真正的采集/编码在 offscreen document 里。
 *
 * 为什么要拆开：MV3 的 service worker 没有 DOM、没有 getUserMedia，
 * 而且空闲 30 秒会被回收；把媒体管线放进 offscreen document 才能持续推流。
 *
 * 多路并行：Chrome 只允许一个 offscreen document，所以「多个标签页同时直播」
 * 是在同一个文档里按 tabId 分会话。这里的 sessions 就是那份状态表。
 */

const OFFSCREEN_URL = 'offscreen.html';
const OFFSCREEN_REASONS = ['USER_MEDIA'];

/** tabId（字符串）→ { tabId, streamKey, pageTitle, startedAt, stats, error, warning } */
const sessions = new Map();

/**
 * tabId（字符串）→ { message, at }，用于会话结束后的错误提示。
 *
 * <p>为什么不能只把 error 塞进 sessions：出错时 offscreen 上报 state='error'，这里紧接着
 * `sessions.delete(tabId)`，popup 下一轮 getState 拿到的就是 null，错误信息永远显示不出来。
 * 所以错误单独存一份，带 TTL，过了时间自动失效。
 */
const lastErrors = new Map();
const ERROR_TTL_MS = 60_000;

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  // 发给 offscreen 的消息不在这里处理，避免回环
  if (!message || message.target === 'offscreen') {
    return false;
  }

  switch (message.type) {
    case 'start':
      start(message.options)
        .then(sendResponse)
        .catch((err) => sendResponse({ ok: false, error: err.message || String(err) }));
      return true; // 异步响应

    case 'stop':
      stop(message.tabId).then(sendResponse);
      return true;

    case 'getState':
      sendResponse(describe(message.tabId));
      return false;

    case 'status':
      handleStatus(message);
      sendResponse({ ok: true });
      return false;

    default:
      return false;
  }
});

// SW 重启后，如果 offscreen 还活着，把会话表恢复回来并刷新徽标
(async function restoreSessions() {
  try {
    const contexts = await chrome.runtime.getContexts({ contextTypes: ['OFFSCREEN_DOCUMENT'] });
    if (contexts.length === 0) {
      await setBadge();
      return;
    }
    const response = await chrome.runtime.sendMessage({ target: 'offscreen', type: 'list' });
    for (const item of (response && response.sessions) || []) {
      if (!sessions.has(item.tabId)) {
        sessions.set(item.tabId, {
          tabId: item.tabId,
          streamKey: item.streamKey,
          pageTitle: '',
        startedAt: item.startedAt,
        stats: null,
        error: null,
        warning: null
      });
      }
    }
    await setBadge();
  } catch (ignored) {
    // 老版本浏览器没有 getContexts，或 offscreen 尚未就绪，忽略
  }
})();

async function start(options) {
  if (!options || !options.streamId || !options.streamKey) {
    return { ok: false, error: '缺少 streamId 或 streamKey' };
  }
  if (options.tabId == null) {
    return { ok: false, error: '缺少 tabId' };
  }
  const tabId = String(options.tabId);
  if (sessions.has(tabId)) {
    return { ok: false, error: '这个标签页已经在直播中，请先停止' };
  }
  if (streamKeyInUse(options.streamKey, tabId)) {
    return { ok: false, error: '直播间「' + options.streamKey + '」正被另一个标签页使用，请换一个' };
  }

  await ensureOffscreen();

  let response;
  try {
    response = await sendToOffscreen({ target: 'offscreen', type: 'start', options }, 8);
  } catch (err) {
    await closeOffscreenIfIdle();
    return { ok: false, error: '无法与采集模块通信：' + (err.message || err) };
  }

  if (!response || !response.ok) {
    await closeOffscreenIfIdle();
    return { ok: false, error: (response && response.error) || '启动采集失败' };
  }

  sessions.set(tabId, {
    tabId,
    streamKey: options.streamKey,
    pageTitle: options.pageTitle || '',
    startedAt: Date.now(),
    stats: null,
    error: null,
    warning: null
  });
  // 新会话开始时清掉上一次的残留错误
  lastErrors.delete(tabId);
  await setBadge();
  return { ok: true };
}

async function stop(tabId) {
  const target = tabId == null ? null : String(tabId);
  try {
    await sendToOffscreen({ target: 'offscreen', type: 'stop', tabId: target }, 2);
  } catch (ignored) {
    // offscreen 可能已经不存在
  }

  if (target === null) {
    sessions.clear();
  } else {
    sessions.delete(target);
  }
  await setBadge();
  await closeOffscreenIfIdle();
  return { ok: true };
}

function streamKeyInUse(streamKey, exceptTabId) {
  for (const session of sessions.values()) {
    if (session.streamKey === streamKey && session.tabId !== exceptTabId) {
      return true;
    }
  }
  return false;
}

/** 给 popup 用的状态：本标签页的状态 + 全局会话概览。 */
function describe(tabId) {
  const key = tabId == null ? null : String(tabId);
  const mine = key ? sessions.get(key) : null;
  return {
    running: !!mine,
    tabId: key,
    streamKey: mine ? mine.streamKey : null,
    startedAt: mine ? mine.startedAt : 0,
    stats: mine ? mine.stats : null,
    // 会话还在时以它自身的 error 为准；已经结束则取 TTL 内的最后一次错误
    error: mine ? mine.error : recentError(key),
    warning: mine ? (mine.warning || null) : null,
    total: sessions.size,
    others: [...sessions.values()]
      .filter((session) => session.tabId !== key)
      .map((session) => ({
        tabId: session.tabId,
        streamKey: session.streamKey,
        pageTitle: session.pageTitle
      }))
  };
}

/** 取 tabId 在 TTL 内的最后一条错误；过期即清理。 */
function recentError(tabId) {
  if (!tabId) {
    return null;
  }
  const entry = lastErrors.get(tabId);
  if (!entry) {
    return null;
  }
  if (Date.now() - entry.at >= ERROR_TTL_MS) {
    lastErrors.delete(tabId);
    return null;
  }
  return entry.message;
}

function handleStatus(message) {
  const tabId = message.tabId == null ? null : String(message.tabId);
  if (tabId === null) {
    return;
  }
  const session = sessions.get(tabId);
  if (!session) {
    // 可能是 SW 被回收后重建，收到心跳就补登记；出错的场景直接留一条可展示的错误
    if (message.state === 'live') {
      sessions.set(tabId, {
        tabId,
        streamKey: message.streamKey,
        pageTitle: message.pageTitle || '',
        startedAt: message.startedAt || Date.now(),
        stats: message.stats || null,
        error: null,
        warning: message.warning || null
      });
      lastErrors.delete(tabId);
      setBadge();
    } else if (message.state === 'error') {
      lastErrors.set(tabId, { message: message.error || '未知错误', at: Date.now() });
    }
    return;
  }

  if (message.state === 'live') {
    session.stats = message.stats || null;
    session.error = null;
    session.warning = message.warning || null;
    lastErrors.delete(tabId);
    if (message.streamKey) {
      session.streamKey = message.streamKey;
    }
  } else if (message.state === 'stopped') {
    sessions.delete(tabId);
  } else if (message.state === 'error') {
    // 关键：会话马上要被删掉，错误必须另存，否则 popup 永远读不到
    lastErrors.set(tabId, { message: message.error || '未知错误', at: Date.now() });
    sessions.delete(tabId);
  }
  setBadge();
}

/** 徽标：单路显示 LIVE，多路显示路数。 */
async function setBadge() {
  try {
    const count = sessions.size;
    await chrome.action.setBadgeText({ text: count === 0 ? '' : count === 1 ? 'LIVE' : String(count) });
    if (count > 0) {
      await chrome.action.setBadgeBackgroundColor({ color: '#dc2626' });
    }
  } catch (ignored) {
    // 徽标失败不影响推流
  }
}

async function ensureOffscreen() {
  if (chrome.offscreen.hasDocument && (await chrome.offscreen.hasDocument())) {
    return;
  }
  try {
    await chrome.offscreen.createDocument({
      url: OFFSCREEN_URL,
      reasons: OFFSCREEN_REASONS,
      justification: '采集并编码当前标签页画面，用于直播推流'
    });
  } catch (err) {
    // 已存在时 createDocument 会抛错，忽略
    if (!String(err.message || err).includes('single offscreen')) {
      throw err;
    }
  }
}

/** 没有会话时才关掉采集文档；还有人在直播就别关。 */
async function closeOffscreenIfIdle() {
  if (sessions.size > 0) {
    return;
  }
  try {
    if (chrome.offscreen.hasDocument && (await chrome.offscreen.hasDocument())) {
      await chrome.offscreen.closeDocument();
    }
  } catch (ignored) {
    // 忽略
  }
}

/**
 * 给 offscreen 发消息。offscreen 刚创建时脚本可能还没注册监听，
 * 这里做多次重试，避免开局就报 "Could not establish connection"。
 */
async function sendToOffscreen(message, retries) {
  let lastError;
  for (let i = 0; i < retries; i++) {
    try {
      return await chrome.runtime.sendMessage(message);
    } catch (err) {
      lastError = err;
      await new Promise((resolve) => setTimeout(resolve, 150));
    }
  }
  throw lastError || new Error('offscreen 无响应');
}
