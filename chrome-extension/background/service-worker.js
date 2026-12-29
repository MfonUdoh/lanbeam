const OFFSCREEN_PATH = 'offscreen/offscreen.html';
const DEFAULT_PORT = 8766;

const DEFAULT_SESSION = {
  castState: 'idle',
  ip: '',
  port: DEFAULT_PORT,
  deviceName: '',
  mode: '',
  startedAt: 0,
  error: ''
};

async function getSession() {
  const data = await chrome.storage.session.get(DEFAULT_SESSION);
  return { ...DEFAULT_SESSION, ...data };
}

async function setSession(patch) {
  await chrome.storage.session.set(patch);
}

async function updateBadge(castState) {
  if (castState === 'casting') {
    await chrome.action.setBadgeText({ text: 'LIVE' });
    await chrome.action.setBadgeBackgroundColor({ color: '#FF6B00' });
  } else if (castState === 'starting') {
    await chrome.action.setBadgeText({ text: '...' });
    await chrome.action.setBadgeBackgroundColor({ color: '#64748B' });
  } else {
    await chrome.action.setBadgeText({ text: '' });
  }
}

async function ensureOffscreenDocument() {
  const existing = await chrome.runtime.getContexts({
    contextTypes: ['OFFSCREEN_DOCUMENT'],
    documentUrls: [chrome.runtime.getURL(OFFSCREEN_PATH)]
  });
  if (existing.length > 0) return;

  await chrome.offscreen.createDocument({
    url: OFFSCREEN_PATH,
    reasons: ['USER_MEDIA', 'WEB_RTC'],
    justification: 'Capture tab or desktop media and stream WebRTC to a Fire Stick on the local network.'
  });
}

async function closeOffscreenDocument() {
  const existing = await chrome.runtime.getContexts({
    contextTypes: ['OFFSCREEN_DOCUMENT'],
    documentUrls: [chrome.runtime.getURL(OFFSCREEN_PATH)]
  });
  if (existing.length > 0) {
    try {
      await chrome.offscreen.closeDocument();
    } catch (_) {
      // Ignore if already closed
    }
  }
}

async function testConnection(ip, port) {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 3500);
  try {
    const res = await fetch(`http://${ip}:${port}/info`, { signal: controller.signal });
    if (!res.ok) {
      throw new Error(`HTTP ${res.status}`);
    }
    const info = await res.json();
    return { ok: true, info };
  } catch (err) {
    return { ok: false, error: err?.message || 'Unable to reach Fire Stick' };
  } finally {
    clearTimeout(timeout);
  }
}

async function startTabCast({ ip, port, quality }) {
  const session = await getSession();
  if (session.castState === 'starting' || session.castState === 'stopping') {
    return { ok: false, error: 'Cast transition already in progress.' };
  }
  if (session.castState === 'casting') {
    await stopCast();
  }

  await setSession({ castState: 'starting', ip, port, mode: 'tab', error: '' });
  await updateBadge('starting');

  try {
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
    if (!tab || !tab.id) {
      throw new Error('No active browser tab found.');
    }
    const url = tab.url || '';
    if (url.startsWith('chrome://') || url.startsWith('chrome-extension://') || url.startsWith('edge://')) {
      throw new Error('Chrome blocks tab capture on internal pages. Switch to a website tab or use Cast Screen / Window.');
    }

    const probe = await testConnection(ip, port);
    if (!probe.ok) {
      throw new Error(`Cannot reach Fire Stick at ${ip}:${port} (${probe.error}). Make sure FireCast is open on your TV.`);
    }

    const streamId = await chrome.tabCapture.getMediaStreamId({ targetTabId: tab.id });
    if (!streamId) {
      throw new Error('Failed to obtain tab capture stream ID.');
    }

    await ensureOffscreenDocument();
    const deviceName = probe.info?.name || `${ip}:${port}`;

    const result = await chrome.runtime.sendMessage({
      target: 'offscreen',
      type: 'OFFSCREEN_START_CAST',
      payload: {
        ip,
        port,
        quality,
        sourceType: 'tab',
        streamId,
        canRequestAudio: true,
        senderName: `Chrome (${tab.title ? tab.title.slice(0, 28) : 'Tab'})`
      }
    });

    if (!result?.ok) {
      throw new Error(result?.error || 'Failed to establish WebRTC connection.');
    }

    await setSession({
      castState: 'casting',
      ip,
      port,
      deviceName,
      mode: 'tab',
      startedAt: Date.now(),
      error: ''
    });
    await updateBadge('casting');
    return { ok: true, deviceName };
  } catch (err) {
    await closeOffscreenDocument();
    const message = err?.message || 'Failed to start tab cast.';
    await setSession({ castState: 'idle', error: message });
    await updateBadge('idle');
    return { ok: false, error: message };
  }
}

async function startDesktopCast({ ip, port, quality }) {
  const session = await getSession();
  if (session.castState === 'starting' || session.castState === 'stopping') {
    return { ok: false, error: 'Cast transition already in progress.' };
  }
  if (session.castState === 'casting') {
    await stopCast();
  }

  await setSession({ castState: 'starting', ip, port, mode: 'desktop', error: '' });
  await updateBadge('starting');

  try {
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
    if (!tab || !tab.id) {
      throw new Error('Open a normal browser tab before choosing a screen or window.');
    }

    const probe = await testConnection(ip, port);
    if (!probe.ok) {
      throw new Error(`Cannot reach Fire Stick at ${ip}:${port} (${probe.error}). Make sure FireCast is open on your TV.`);
    }

    const selection = await new Promise((resolve) => {
      chrome.desktopCapture.chooseDesktopMedia(
        ['screen', 'window', 'tab', 'audio'],
        tab,
        (streamId, options) => {
          resolve({ streamId, canRequestAudio: Boolean(options?.canRequestAudioTrack) });
        }
      );
    });

    if (!selection.streamId) {
      await setSession({ castState: 'idle', error: '' });
      await updateBadge('idle');
      return { ok: false, cancelled: true };
    }

    await ensureOffscreenDocument();
    const deviceName = probe.info?.name || `${ip}:${port}`;

    const result = await chrome.runtime.sendMessage({
      target: 'offscreen',
      type: 'OFFSCREEN_START_CAST',
      payload: {
        ip,
        port,
        quality,
        sourceType: 'desktop',
        streamId: selection.streamId,
        canRequestAudio: selection.canRequestAudio,
        senderName: 'Chrome Screen'
      }
    });

    if (!result?.ok) {
      throw new Error(result?.error || 'Failed to establish WebRTC connection.');
    }

    await setSession({
      castState: 'casting',
      ip,
      port,
      deviceName,
      mode: 'desktop',
      startedAt: Date.now(),
      error: ''
    });
    await updateBadge('casting');
    return { ok: true, deviceName };
  } catch (err) {
    await closeOffscreenDocument();
    const message = err?.message || 'Failed to start screen cast.';
    await setSession({ castState: 'idle', error: message });
    await updateBadge('idle');
    return { ok: false, error: message };
  }
}

async function stopCast() {
  const session = await getSession();
  if (session.castState === 'stopping') return { ok: true };

  await setSession({ castState: 'stopping' });
  try {
    const existing = await chrome.runtime.getContexts({
      contextTypes: ['OFFSCREEN_DOCUMENT'],
      documentUrls: [chrome.runtime.getURL(OFFSCREEN_PATH)]
    });
    if (existing.length > 0) {
      try {
        await chrome.runtime.sendMessage({ target: 'offscreen', type: 'OFFSCREEN_STOP_CAST' });
      } catch (_) {
        // Offscreen document may have already unloaded
      }
    }

    if (session.ip) {
      try {
        await fetch(`http://${session.ip}:${session.port || DEFAULT_PORT}/api/stop`, { method: 'POST' });
      } catch (_) {
        // Receiver may already be closed
      }
    }
  } finally {
    await closeOffscreenDocument();
    await setSession({ ...DEFAULT_SESSION });
    await updateBadge('idle');
  }
  return { ok: true };
}

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  if (message?.target === 'offscreen') return false;

  (async () => {
    switch (message?.type) {
      case 'GET_STATUS': {
        const session = await getSession();
        sendResponse({ ok: true, session });
        break;
      }
      case 'TEST_CONNECTION': {
        const res = await testConnection(message.ip, message.port || DEFAULT_PORT);
        sendResponse(res);
        break;
      }
      case 'START_TAB_CAST': {
        const res = await startTabCast(message);
        sendResponse(res);
        break;
      }
      case 'START_DESKTOP_CAST': {
        const res = await startDesktopCast(message);
        sendResponse(res);
        break;
      }
      case 'STOP_CAST': {
        const res = await stopCast();
        sendResponse(res);
        break;
      }
      case 'OFFSCREEN_CAST_ENDED': {
        await closeOffscreenDocument();
        await setSession({
          ...DEFAULT_SESSION,
          error: message.error || ''
        });
        await updateBadge('idle');
        sendResponse({ ok: true });
        break;
      }
      default:
        sendResponse({ ok: false, error: 'Unknown message type' });
    }
  })();

  return true;
});
