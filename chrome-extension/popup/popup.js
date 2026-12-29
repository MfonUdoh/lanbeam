const ipInput = document.getElementById('ipInput');
const portInput = document.getElementById('portInput');
const qualitySelect = document.getElementById('qualitySelect');
const testBtn = document.getElementById('testBtn');
const probeStatus = document.getElementById('probeStatus');
const liveBanner = document.getElementById('liveBanner');
const liveTitle = document.getElementById('liveTitle');
const liveMeta = document.getElementById('liveMeta');
const errorBox = document.getElementById('errorBox');
const castTabBtn = document.getElementById('castTabBtn');
const castScreenBtn = document.getElementById('castScreenBtn');
const stopBtn = document.getElementById('stopBtn');

let timerHandle = null;

function showError(msg) {
  if (!msg) {
    errorBox.textContent = '';
    errorBox.classList.add('hidden');
  } else {
    errorBox.textContent = msg;
    errorBox.classList.remove('hidden');
  }
}

function getTarget() {
  const ip = ipInput.value.trim();
  const port = Number.parseInt(portInput.value, 10) || 8766;
  return { ip, port, quality: qualitySelect.value };
}

async function savePrefs() {
  const { ip, port, quality } = getTarget();
  await chrome.storage.local.set({ savedIp: ip, savedPort: port, savedQuality: quality });
}

function renderSession(session) {
  if (timerHandle) {
    clearInterval(timerHandle);
    timerHandle = null;
  }

  const isCasting = session.castState === 'casting';
  const isStarting = session.castState === 'starting';

  ipInput.disabled = isCasting || isStarting;
  portInput.disabled = isCasting || isStarting;
  qualitySelect.disabled = isCasting || isStarting;
  testBtn.disabled = isCasting || isStarting;
  castTabBtn.disabled = isStarting;
  castScreenBtn.disabled = isStarting;

  if (isCasting) {
    liveBanner.classList.remove('hidden');
    liveTitle.textContent = `Casting to ${session.deviceName || session.ip}`;
    castTabBtn.classList.add('hidden');
    castScreenBtn.classList.add('hidden');
    stopBtn.classList.remove('hidden');

    const updateElapsed = () => {
      const secs = Math.max(0, Math.floor((Date.now() - (session.startedAt || Date.now())) / 1000));
      const m = String(Math.floor(secs / 60)).padStart(2, '0');
      const s = String(secs % 60).padStart(2, '0');
      const modeLabel = session.mode === 'tab' ? 'Tab + Audio' : 'Screen / Window';
      liveMeta.textContent = `${modeLabel} • ${m}:${s}`;
    };
    updateElapsed();
    timerHandle = setInterval(updateElapsed, 1000);
  } else {
    liveBanner.classList.add('hidden');
    castTabBtn.classList.remove('hidden');
    castScreenBtn.classList.remove('hidden');
    stopBtn.classList.add('hidden');
    castTabBtn.textContent = isStarting ? 'Connecting...' : 'Cast Current Tab';
  }

  showError(session.error || '');
}

async function refreshStatus() {
  const res = await chrome.runtime.sendMessage({ type: 'GET_STATUS' });
  if (res?.ok && res.session) {
    renderSession(res.session);
  }
}

async function runProbe() {
  const { ip, port } = getTarget();
  if (!ip) {
    probeStatus.textContent = 'Enter the Fire Stick IP shown on your TV.';
    probeStatus.className = 'hint bad';
    return;
  }
  await savePrefs();
  probeStatus.textContent = `Checking ${ip}:${port}...`;
  probeStatus.className = 'hint';

  const res = await chrome.runtime.sendMessage({ type: 'TEST_CONNECTION', ip, port });
  if (res?.ok) {
    const name = res.info?.name || 'FireCast Receiver';
    probeStatus.textContent = `Ready: ${name} (${ip}:${port})`;
    probeStatus.className = 'hint ok';
  } else {
    probeStatus.textContent = `Unreachable: ${res?.error || 'Check IP and make sure FireCast is open on TV.'}`;
    probeStatus.className = 'hint bad';
  }
}

async function startCast(type) {
  const { ip, port, quality } = getTarget();
  if (!ip) {
    showError('Enter your Fire Stick IP address first (shown on your TV).');
    return;
  }
  showError('');
  await savePrefs();
  castTabBtn.disabled = true;
  castScreenBtn.disabled = true;
  castTabBtn.textContent = type === 'START_TAB_CAST' ? 'Connecting...' : 'Cast Current Tab';
  castScreenBtn.textContent = type === 'START_DESKTOP_CAST' ? 'Choose screen...' : 'Cast Screen / Window';

  const res = await chrome.runtime.sendMessage({ type, ip, port, quality });
  castScreenBtn.textContent = 'Cast Screen / Window';
  if (!res?.ok && !res?.cancelled) {
    showError(res?.error || 'Unable to start casting.');
  }
  await refreshStatus();
}

testBtn.addEventListener('click', () => {
  runProbe();
});

castTabBtn.addEventListener('click', () => {
  startCast('START_TAB_CAST');
});

castScreenBtn.addEventListener('click', () => {
  startCast('START_DESKTOP_CAST');
});

stopBtn.addEventListener('click', async () => {
  stopBtn.disabled = true;
  await chrome.runtime.sendMessage({ type: 'STOP_CAST' });
  stopBtn.disabled = false;
  await refreshStatus();
});

ipInput.addEventListener('change', savePrefs);
portInput.addEventListener('change', savePrefs);
qualitySelect.addEventListener('change', savePrefs);

(async () => {
  const prefs = await chrome.storage.local.get({
    savedIp: '192.168.1.161',
    savedPort: 8766,
    savedQuality: '1080p30'
  });
  ipInput.value = prefs.savedIp;
  portInput.value = String(prefs.savedPort);
  qualitySelect.value = prefs.savedQuality;
  await refreshStatus();
})();
