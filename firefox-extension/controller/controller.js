const api = typeof browser !== 'undefined' ? browser : chrome;

const QUALITY_PRESETS = {
  '1080p60': { width: 1920, height: 1080, fps: 60, maxBitrate: 8_000_000 },
  '1080p30': { width: 1920, height: 1080, fps: 30, maxBitrate: 5_000_000 },
  '720p30': { width: 1280, height: 720, fps: 30, maxBitrate: 3_000_000 }
};

const ipInput = document.getElementById('ipInput');
const portInput = document.getElementById('portInput');
const qualitySelect = document.getElementById('qualitySelect');
const audioCheckbox = document.getElementById('audioCheckbox');
const testBtn = document.getElementById('testBtn');
const probeStatus = document.getElementById('probeStatus');
const liveBanner = document.getElementById('liveBanner');
const liveTitle = document.getElementById('liveTitle');
const liveMeta = document.getElementById('liveMeta');
const previewVideo = document.getElementById('previewVideo');
const errorBox = document.getElementById('errorBox');
const castBtn = document.getElementById('castBtn');
const stopBtn = document.getElementById('stopBtn');

let activePeer = null;
let activeStream = null;
let activeTarget = null;
let startedAt = 0;
let timerHandle = null;
let isBusy = false;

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
  return {
    ip: ipInput.value.trim(),
    port: Number.parseInt(portInput.value, 10) || 8766,
    quality: qualitySelect.value
  };
}

async function savePrefs() {
  const { ip, port, quality } = getTarget();
  await api.storage.local.set({
    savedIp: ip,
    savedPort: port,
    savedQuality: quality,
    savedAudio: audioCheckbox.checked
  });
}

async function setBadge(casting) {
  try {
    await api.runtime.sendMessage({ type: 'SET_BADGE', casting });
  } catch (_) {}
}

function setUiCasting(casting, deviceName = '') {
  if (timerHandle) {
    clearInterval(timerHandle);
    timerHandle = null;
  }

  ipInput.disabled = casting;
  portInput.disabled = casting;
  qualitySelect.disabled = casting;
  audioCheckbox.disabled = casting;
  testBtn.disabled = casting;

  if (casting) {
    liveBanner.classList.remove('hidden');
    liveTitle.textContent = `Casting to ${deviceName}`;
    previewVideo.classList.remove('hidden');
    castBtn.classList.add('hidden');
    stopBtn.classList.remove('hidden');

    const updateTimer = () => {
      const secs = Math.max(0, Math.floor((Date.now() - startedAt) / 1000));
      const m = String(Math.floor(secs / 60)).padStart(2, '0');
      const s = String(secs % 60).padStart(2, '0');
      liveMeta.textContent = `Firefox WebRTC • ${m}:${s}`;
    };
    updateTimer();
    timerHandle = setInterval(updateTimer, 1000);
  } else {
    liveBanner.classList.add('hidden');
    previewVideo.classList.add('hidden');
    previewVideo.srcObject = null;
    castBtn.classList.remove('hidden');
    stopBtn.classList.add('hidden');
  }
}

async function probeReceiver(ip, port) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 3500);
  try {
    const res = await fetch(`http://${ip}:${port}/info`, { signal: controller.signal });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const info = await res.json();
    return { ok: true, info };
  } catch (err) {
    return { ok: false, error: err?.message || 'Unable to reach Fire Stick' };
  } finally {
    clearTimeout(timer);
  }
}

async function waitForIceGathering(peer, timeoutMs = 1500) {
  if (peer.iceGatheringState === 'complete') return;

  await new Promise((resolve) => {
    let settled = false;
    const done = () => {
      if (settled) return;
      settled = true;
      peer.removeEventListener('icegatheringstatechange', onChange);
      resolve();
    };
    const onChange = () => {
      if (peer.iceGatheringState === 'complete') done();
    };
    peer.addEventListener('icegatheringstatechange', onChange);
    setTimeout(done, timeoutMs);
  });
}

async function stopCasting(notifyRemote = true) {
  const target = activeTarget;
  activeTarget = null;

  if (activePeer) {
    try { activePeer.oniceconnectionstatechange = null; } catch (_) {}
    try { activePeer.onconnectionstatechange = null; } catch (_) {}
    try { activePeer.close(); } catch (_) {}
    activePeer = null;
  }

  if (activeStream) {
    for (const track of activeStream.getTracks()) {
      track.onended = null;
      try { track.stop(); } catch (_) {}
    }
    activeStream = null;
  }

  setUiCasting(false);
  await setBadge(false);

  if (notifyRemote && target) {
    try {
      await fetch(`http://${target.ip}:${target.port}/api/stop`, { method: 'POST' });
    } catch (_) {}
  }
}

async function startCasting() {
  if (isBusy) return;
  const { ip, port, quality } = getTarget();
  if (!ip) {
    showError('Enter your Fire Stick IP address first (shown on your TV).');
    return;
  }

  isBusy = true;
  castBtn.disabled = true;
  castBtn.textContent = 'Connecting...';
  showError('');
  await savePrefs();

  try {
    const probe = await probeReceiver(ip, port);
    if (!probe.ok) {
      throw new Error(`Cannot reach Fire Stick at ${ip}:${port} (${probe.error}). Make sure FireCast is open on your TV.`);
    }

    const preset = QUALITY_PRESETS[quality] || QUALITY_PRESETS['1080p30'];
    let stream;
    try {
      stream = await navigator.mediaDevices.getDisplayMedia({
        video: {
          width: { ideal: preset.width, max: preset.width },
          height: { ideal: preset.height, max: preset.height },
          frameRate: { ideal: preset.fps, max: preset.fps }
        },
        audio: audioCheckbox.checked
      });
    } catch (err) {
      // Fallback to video-only if audio capture isn't supported on the chosen source
      if (audioCheckbox.checked && err?.name !== 'NotAllowedError') {
        stream = await navigator.mediaDevices.getDisplayMedia({
          video: {
            width: { ideal: preset.width, max: preset.width },
            height: { ideal: preset.height, max: preset.height },
            frameRate: { ideal: preset.fps, max: preset.fps }
          },
          audio: false
        });
      } else {
        throw err;
      }
    }

    activeStream = stream;
    activeTarget = { ip, port };
    previewVideo.srcObject = stream;

    const peer = new RTCPeerConnection({ iceServers: [] });
    activePeer = peer;

    for (const track of stream.getTracks()) {
      const sender = peer.addTrack(track, stream);
      if (track.kind === 'video') {
        try {
          const params = sender.getParameters();
          if (!params.encodings || params.encodings.length === 0) {
            params.encodings = [{}];
          }
          params.encodings[0].maxBitrate = preset.maxBitrate;
          params.encodings[0].maxFramerate = preset.fps;
          await sender.setParameters(params);
        } catch (_) {}
      }

      track.onended = () => {
        stopCasting(true);
      };
    }

    const handleDisconnect = () => {
      if (peer !== activePeer) return;
      const ice = peer.iceConnectionState;
      const conn = peer.connectionState;
      if (ice === 'failed' || ice === 'closed' || conn === 'failed' || conn === 'closed') {
        showError('Connection to Fire Stick ended.');
        stopCasting(false);
      }
    };
    peer.oniceconnectionstatechange = handleDisconnect;
    peer.onconnectionstatechange = handleDisconnect;

    const offer = await peer.createOffer();
    await peer.setLocalDescription(offer);
    await waitForIceGathering(peer, 1500);

    const response = await fetch(`http://${ip}:${port}/api/offer`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        type: 'offer',
        sdp: peer.localDescription?.sdp || offer.sdp,
        senderName: 'Firefox'
      })
    });

    if (!response.ok) {
      const text = await response.text().catch(() => '');
      throw new Error(`Fire Stick rejected stream (${response.status}): ${text}`);
    }

    const answer = await response.json();
    if (!answer?.sdp) {
      throw new Error('Fire Stick returned an empty WebRTC answer.');
    }

    await peer.setRemoteDescription({ type: 'answer', sdp: answer.sdp });
    startedAt = Date.now();
    const deviceName = probe.info?.name || `${ip}:${port}`;
    setUiCasting(true, deviceName);
    await setBadge(true);
  } catch (err) {
    await stopCasting(false);
    if (err?.name !== 'NotAllowedError') {
      showError(err?.message || 'Failed to start casting.');
    }
  } finally {
    isBusy = false;
    castBtn.disabled = false;
    castBtn.textContent = 'Choose Screen or Window to Cast';
  }
}

testBtn.addEventListener('click', async () => {
  const { ip, port } = getTarget();
  if (!ip) {
    probeStatus.textContent = 'Enter your Fire Stick IP address first.';
    probeStatus.className = 'hint bad';
    return;
  }
  await savePrefs();
  probeStatus.textContent = `Checking ${ip}:${port}...`;
  probeStatus.className = 'hint';
  const res = await probeReceiver(ip, port);
  if (res.ok) {
    probeStatus.textContent = `Ready: ${res.info?.name || 'FireCast Receiver'} (${ip}:${port})`;
    probeStatus.className = 'hint ok';
  } else {
    probeStatus.textContent = `Unreachable: ${res.error}`;
    probeStatus.className = 'hint bad';
  }
});

castBtn.addEventListener('click', () => {
  startCasting();
});

stopBtn.addEventListener('click', () => {
  stopCasting(true);
});

ipInput.addEventListener('change', savePrefs);
portInput.addEventListener('change', savePrefs);
qualitySelect.addEventListener('change', savePrefs);
audioCheckbox.addEventListener('change', savePrefs);

window.addEventListener('beforeunload', () => {
  if (activeTarget) {
    navigator.sendBeacon(`http://${activeTarget.ip}:${activeTarget.port}/api/stop`);
  }
});

(async () => {
  const prefs = await api.storage.local.get({
    savedIp: '192.168.1.161',
    savedPort: 8766,
    savedQuality: '1080p30',
    savedAudio: true
  });
  ipInput.value = prefs.savedIp;
  portInput.value = String(prefs.savedPort);
  qualitySelect.value = prefs.savedQuality;
  audioCheckbox.checked = Boolean(prefs.savedAudio);
})();
