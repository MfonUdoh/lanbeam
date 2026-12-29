package com.firecast.receiver

import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WebSignalingServer(
    private val port: Int,
    private val deviceNameProvider: () -> String,
    private val lanIpProvider: () -> String?,
    private val isCastingProvider: () -> Boolean,
    private val onOfferReceived: (sdp: String, senderName: String) -> CompletableFuture<String>,
    private val onStopRequested: () -> Unit,
) {
    companion object {
        private const val TAG = "FireCastWeb"
        private val MDNS_CANDIDATE_REGEX = Regex("""[a-zA-Z0-9-]+\.local\b""")
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        acceptThread = Thread({
            try {
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                serverSocket = server
                Log.i(TAG, "Browser WebRTC signaling server listening on HTTP port $port")

                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (e: Exception) {
                        if (running.get()) Log.w(TAG, "Accept error: ${e.message}")
                        break
                    }
                    Thread({
                        handleHttpClient(client)
                    }, "FireCast-Http").start()
                }
            } catch (e: Exception) {
                Log.e(TAG, "HTTP signaling server failed on port $port", e)
            }
        }, "FireCast-HttpAccept").apply { start() }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun handleHttpClient(socket: Socket) {
        try {
            socket.soTimeout = 12_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                writeResponse(output, 400, "application/json", """{"error":"Bad request"}""")
                return
            }
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore("?")

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] =
                        line.substring(idx + 1).trim()
                }
            }

            if (method == "OPTIONS") {
                writeCorsPreflight(output)
                return
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val bodyBytes = if (contentLength > 0 && contentLength <= 2 * 1024 * 1024) {
                readExactly(input, contentLength)
            } else {
                ByteArray(0)
            }
            val bodyText = String(bodyBytes, StandardCharsets.UTF_8)

            when {
                method == "GET" && (path == "/" || path == "/receiver.html") -> {
                    writeResponse(output, 200, "text/html; charset=utf-8", RECEIVER_HTML)
                }

                method == "GET" && path == "/info" -> {
                    val info = JSONObject().apply {
                        put("app", "FireCast")
                        put("name", deviceNameProvider())
                        put("ip", lanIpProvider() ?: "")
                        put("tcpPort", MainActivity.LISTEN_PORT)
                        put("webPort", port)
                        put("status", if (isCastingProvider()) "casting" else "idle")
                        put("version", "1.1.0")
                    }
                    writeResponse(output, 200, "application/json", info.toString())
                }

                method == "POST" && path == "/api/offer" -> {
                    val req = JSONObject(bodyText)
                    val offerSdp = req.optString("sdp", "")
                    val senderName = req.optString("senderName", "Browser")
                    if (offerSdp.isEmpty()) {
                        writeResponse(output, 400, "application/json", """{"error":"Missing SDP offer"}""")
                        return
                    }

                    val future = onOfferReceived(offerSdp, senderName)
                    val rawAnswerSdp = try {
                        future.get(10, TimeUnit.SECONDS)
                    } catch (e: Exception) {
                        Log.e(TAG, "Timed out waiting for WebView SDP answer", e)
                        writeResponse(
                            output,
                            504,
                            "application/json",
                            """{"error":"Fire Stick receiver timed out creating WebRTC answer"}""",
                        )
                        return
                    }

                    // Replace any obfuscated .local mDNS hostname with real LAN IPv4
                    // so Chrome/Firefox connect directly over LAN UDP even on Fire OS 7 (Android 9).
                    val lanIp = lanIpProvider()
                    val finalAnswerSdp = if (!lanIp.isNullOrBlank()) {
                        MDNS_CANDIDATE_REGEX.replace(rawAnswerSdp, lanIp)
                    } else {
                        rawAnswerSdp
                    }

                    val resp = JSONObject().apply {
                        put("type", "answer")
                        put("sdp", finalAnswerSdp)
                    }
                    writeResponse(output, 200, "application/json", resp.toString())
                }

                method == "POST" && path == "/api/stop" -> {
                    onStopRequested()
                    writeResponse(output, 200, "application/json", """{"ok":true}""")
                }

                else -> {
                    writeResponse(output, 404, "application/json", """{"error":"Not found"}""")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "HTTP handler error: ${e.message}")
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("UTF-8")
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.UTF_8)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun readExactly(input: BufferedInputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n <= 0) break
            offset += n
        }
        return buf
    }

    private fun writeCorsPreflight(output: OutputStream) {
        val resp = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Access-Control-Allow-Private-Network: true\r\n")
            append("Access-Control-Max-Age: 86400\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(resp.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun writeResponse(output: OutputStream, status: Int, contentType: String, body: String) {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val statusText = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            504 -> "Gateway Timeout"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Access-Control-Allow-Private-Network: true\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }
}

private const val RECEIVER_HTML = """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>FireCast WebRTC Receiver</title>
<style>
  html, body {
    margin: 0;
    padding: 0;
    width: 100%;
    height: 100%;
    background: #000;
    overflow: hidden;
  }
  video {
    width: 100vw;
    height: 100vh;
    object-fit: contain;
    background: #000;
  }
</style>
</head>
<body>
<video id="remoteVideo" autoplay playsinline></video>
<script>
(function () {
  const video = document.getElementById('remoteVideo');
  let pc = null;
  let statsTimer = null;
  let lastBytes = 0;
  let lastTs = 0;

  function clearStats() {
    if (statsTimer) {
      clearInterval(statsTimer);
      statsTimer = null;
    }
    lastBytes = 0;
    lastTs = 0;
  }

  function closePeer(notifyNative) {
    clearStats();
    if (pc) {
      try { pc.oniceconnectionstatechange = null; } catch (_) {}
      try { pc.onconnectionstatechange = null; } catch (_) {}
      try { pc.ontrack = null; } catch (_) {}
      try { pc.close(); } catch (_) {}
      pc = null;
    }
    if (video.srcObject) {
      try { video.srcObject.getTracks().forEach(t => t.stop()); } catch (_) {}
      video.srcObject = null;
    }
    if (notifyNative && window.FireCastBridge) {
      window.FireCastBridge.onWebRtcDisconnected('Stream ended');
    }
  }

  window.firecastStop = function () {
    closePeer(false);
  };

  window.firecastHandleOffer = async function (requestId, offerSdp, senderName) {
    try {
      closePeer(false);

      const peer = new RTCPeerConnection({ iceServers: [] });
      pc = peer;

      const remoteStream = new MediaStream();
      video.srcObject = remoteStream;

      peer.ontrack = (event) => {
        if (event.streams && event.streams[0]) {
          video.srcObject = event.streams[0];
        } else {
          remoteStream.addTrack(event.track);
        }
        video.muted = false;
        video.play().catch(() => {});
      };

      const checkDisconnected = () => {
        const s = peer.iceConnectionState;
        const c = peer.connectionState;
        if (s === 'connected' || s === 'completed' || c === 'connected') {
          if (window.FireCastBridge) {
            window.FireCastBridge.onWebRtcConnected(senderName || 'Browser');
          }
          startStats(peer);
        } else if (s === 'disconnected' || s === 'failed' || s === 'closed' || c === 'failed' || c === 'closed') {
          if (pc === peer) {
            closePeer(true);
          }
        }
      };

      peer.oniceconnectionstatechange = checkDisconnected;
      peer.onconnectionstatechange = checkDisconnected;

      await peer.setRemoteDescription({ type: 'offer', sdp: offerSdp });
      const answer = await peer.createAnswer();
      await peer.setLocalDescription(answer);

      // Wait briefly for host ICE candidates to finish gathering
      await new Promise((resolve) => {
        if (peer.iceGatheringState === 'complete') {
          resolve();
          return;
        }
        let done = false;
        const finish = () => {
          if (done) return;
          done = true;
          peer.removeEventListener('icegatheringstatechange', onState);
          resolve();
        };
        const onState = () => {
          if (peer.iceGatheringState === 'complete') finish();
        };
        peer.addEventListener('icegatheringstatechange', onState);
        setTimeout(finish, 1500);
      });

      const localSdp = peer.localDescription ? peer.localDescription.sdp : answer.sdp;
      if (window.FireCastBridge) {
        window.FireCastBridge.onWebRtcAnswer(requestId, localSdp, '');
      }
    } catch (err) {
      if (window.FireCastBridge) {
        window.FireCastBridge.onWebRtcAnswer(requestId, '', String(err && err.message ? err.message : err));
      }
    }
  };

  function startStats(peer) {
    if (statsTimer) return;
    statsTimer = setInterval(async () => {
      if (!pc || pc !== peer) return;
      try {
        const reports = await peer.getStats();
        reports.forEach((r) => {
          if (r.type === 'inbound-rtp' && r.kind === 'video') {
            const w = r.frameWidth || video.videoWidth || 0;
            const h = r.frameHeight || video.videoHeight || 0;
            const fps = Math.round(r.framesPerSecond || 0);
            let mbps = 0;
            if (lastTs > 0 && r.timestamp > lastTs && r.bytesReceived >= lastBytes) {
              const dtSec = (r.timestamp - lastTs) / 1000.0;
              mbps = ((r.bytesReceived - lastBytes) * 8.0) / (dtSec * 1000000.0);
            }
            lastBytes = r.bytesReceived || 0;
            lastTs = r.timestamp || 0;
            if (window.FireCastBridge && w > 0 && h > 0) {
              window.FireCastBridge.onWebRtcStats(w, h, fps, mbps);
            }
          }
        });
      } catch (_) {}
    }, 1000);
  }
})();
</script>
</body>
</html>
"""
