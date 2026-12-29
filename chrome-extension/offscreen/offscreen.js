const QUALITY_PRESETS = {
  '1080p60': { width: 1920, height: 1080, fps: 60, maxBitrate: 8_000_000 },
  '1080p30': { width: 1920, height: 1080, fps: 30, maxBitrate: 5_000_000 },
  '720p30': { width: 1280, height: 720, fps: 30, maxBitrate: 3_000_000 }
};

let activePeer = null;
let activeStream = null;
let activeTarget = null;
let intentionalStop = false;

async function cleanup(notifyRemote) {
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

  if (notifyRemote && target) {
    try {
      await fetch(`http://${target.ip}:${target.port}/api/stop`, { method: 'POST' });
    } catch (_) {
      // Ignore if receiver is unreachable
    }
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

async function startCast(payload) {
  intentionalStop = false;
  await cleanup(false);

  const preset = QUALITY_PRESETS[payload.quality] || QUALITY_PRESETS['1080p30'];
  const mediaSource = payload.sourceType === 'tab' ? 'tab' : 'desktop';

  const videoConstraints = {
    mandatory: {
      chromeMediaSource: mediaSource,
      chromeMediaSourceId: payload.streamId,
      maxWidth: preset.width,
      maxHeight: preset.height,
      maxFrameRate: preset.fps
    }
  };

  const audioConstraints = payload.canRequestAudio
    ? {
        mandatory: {
          chromeMediaSource: mediaSource,
          chromeMediaSourceId: payload.streamId
        }
      }
    : false;

  const stream = await navigator.mediaDevices.getUserMedia({
    video: videoConstraints,
    audio: audioConstraints
  });
  activeStream = stream;
  activeTarget = { ip: payload.ip, port: payload.port };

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
      } catch (_) {
        // Non-fatal if browser ignores encoding hint
      }
    }

    track.onended = async () => {
      if (intentionalStop) return;
      intentionalStop = true;
      await cleanup(true);
      try {
        await chrome.runtime.sendMessage({ type: 'OFFSCREEN_CAST_ENDED', error: '' });
      } catch (_) {}
    };
  }

  const handleStateChange = async () => {
    if (intentionalStop || peer !== activePeer) return;
    const ice = peer.iceConnectionState;
    const conn = peer.connectionState;
    if (ice === 'failed' || ice === 'closed' || conn === 'failed' || conn === 'closed') {
      intentionalStop = true;
      await cleanup(false);
      try {
        await chrome.runtime.sendMessage({
          type: 'OFFSCREEN_CAST_ENDED',
          error: 'Connection to Fire Stick ended.'
        });
      } catch (_) {}
    }
  };

  peer.oniceconnectionstatechange = handleStateChange;
  peer.onconnectionstatechange = handleStateChange;

  const offer = await peer.createOffer();
  await peer.setLocalDescription(offer);
  await waitForIceGathering(peer, 1500);

  const response = await fetch(`http://${payload.ip}:${payload.port}/api/offer`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      type: 'offer',
      sdp: peer.localDescription?.sdp || offer.sdp,
      senderName: payload.senderName || 'Chrome'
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
  return { ok: true };
}

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  if (message?.target !== 'offscreen') return false;

  (async () => {
    try {
      if (message.type === 'OFFSCREEN_START_CAST') {
        const res = await startCast(message.payload);
        sendResponse(res);
      } else if (message.type === 'OFFSCREEN_STOP_CAST') {
        intentionalStop = true;
        await cleanup(true);
        sendResponse({ ok: true });
      } else {
        sendResponse({ ok: false, error: 'Unsupported offscreen command' });
      }
    } catch (err) {
      intentionalStop = true;
      await cleanup(false);
      sendResponse({ ok: false, error: err?.message || 'Cast failed' });
    }
  })();

  return true;
});
