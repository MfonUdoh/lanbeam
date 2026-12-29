const api = typeof browser !== 'undefined' ? browser : chrome;
const CONTROLLER_URL = api.runtime.getURL('controller/controller.html');

async function openOrFocusController() {
  const { controllerWindowId } = await api.storage.session.get({ controllerWindowId: null });
  if (controllerWindowId != null) {
    try {
      const existing = await api.windows.get(controllerWindowId);
      if (existing) {
        await api.windows.update(controllerWindowId, { focused: true });
        return;
      }
    } catch (_) {
      // Window was closed
    }
  }

  const created = await api.windows.create({
    url: CONTROLLER_URL,
    type: 'popup',
    width: 390,
    height: 540
  });
  if (created?.id != null) {
    await api.storage.session.set({ controllerWindowId: created.id });
  }
}

api.action.onClicked.addListener(() => {
  openOrFocusController();
});

api.windows.onRemoved.addListener(async (windowId) => {
  const { controllerWindowId } = await api.storage.session.get({ controllerWindowId: null });
  if (windowId === controllerWindowId) {
    await api.storage.session.set({ controllerWindowId: null });
    await api.action.setBadgeText({ text: '' });
  }
});

api.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  (async () => {
    if (message?.type === 'SET_BADGE') {
      if (message.casting) {
        await api.action.setBadgeText({ text: 'LIVE' });
        await api.action.setBadgeBackgroundColor({ color: '#FF6B00' });
      } else {
        await api.action.setBadgeText({ text: '' });
      }
      sendResponse({ ok: true });
    } else {
      sendResponse({ ok: false });
    }
  })();
  return true;
});
