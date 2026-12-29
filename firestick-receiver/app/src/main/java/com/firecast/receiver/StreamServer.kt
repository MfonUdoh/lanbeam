package com.firecast.receiver

import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

data class SessionInfo(
    val senderName: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val sampleRate: Int,
    val channels: Int,
    val audioEnabled: Boolean,
)

class StreamServer(
    private val port: Int,
    private val videoDecoder: VideoDecoder,
    private val audioPlayer: AudioPlayer,
    private val listener: Listener,
) {
    interface Listener {
        fun onClientConnected(session: SessionInfo)
        fun onClientDisconnected(reason: String)
        fun onStatsUpdated(fps: Int, mbps: Double)
    }

    companion object {
        private const val TAG = "FireCastServer"
        private const val MAGIC = "FCST0001"
        private const val MAX_PACKET_BYTES = 16 * 1024 * 1024

        private const val PKT_VIDEO_CONFIG: Byte = 0x01
        private const val PKT_VIDEO_KEYFRAME: Byte = 0x02
        private const val PKT_VIDEO_DELTA: Byte = 0x03
        private const val PKT_AUDIO_PCM: Byte = 0x04
        private const val PKT_PING: Byte = 0x05
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var activeClientSocket: Socket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        acceptThread = Thread({
            try {
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                serverSocket = server
                Log.i(TAG, "Listening on TCP port $port")

                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (e: Exception) {
                        if (running.get()) Log.w(TAG, "Accept error: ${e.message}")
                        break
                    }

                    // Disconnect previous sender if a new one connects
                    disconnectCurrentClient()
                    activeClientSocket = client

                    Thread({
                        handleClient(client)
                    }, "FireCast-Client").start()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Server failed on port $port", e)
            }
        }, "FireCast-Accept").apply { start() }
    }

    fun disconnectCurrentClient() {
        val sock = activeClientSocket
        activeClientSocket = null
        try {
            sock?.close()
        } catch (_: Exception) {
        }
    }

    fun stop() {
        running.set(false)
        disconnectCurrentClient()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun handleClient(socket: Socket) {
        var session: SessionInfo? = null
        var disconnectReason = "Disconnected"
        try {
            socket.tcpNoDelay = true
            socket.receiveBufferSize = 512 * 1024
            socket.soTimeout = 10_000

            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 256 * 1024))

            // Read 8-byte protocol magic
            val magicBytes = ByteArray(8)
            input.readFully(magicBytes)
            val magic = String(magicBytes, StandardCharsets.US_ASCII)
            if (magic != MAGIC) {
                throw IllegalStateException("Unexpected protocol magic: $magic")
            }

            // Read JSON session header
            val headerLen = input.readInt()
            if (headerLen <= 0 || headerLen > 65536) {
                throw IllegalStateException("Invalid handshake length: $headerLen")
            }
            val headerBytes = ByteArray(headerLen)
            input.readFully(headerBytes)
            val json = JSONObject(String(headerBytes, StandardCharsets.UTF_8))

            session = SessionInfo(
                senderName = json.optString("senderName", "Mac"),
                width = json.optInt("width", 1920),
                height = json.optInt("height", 1080),
                fps = json.optInt("fps", 60),
                sampleRate = json.optInt("sampleRate", 48000),
                channels = json.optInt("channels", 2),
                audioEnabled = json.optBoolean("audioEnabled", true),
            )

            Log.i(TAG, "Connected: $session")
            videoDecoder.prepare(session.width, session.height)
            if (session.audioEnabled) {
                audioPlayer.start(session.sampleRate, session.channels)
            }
            listener.onClientConnected(session)

            var framesInWindow = 0
            var bytesInWindow = 0L
            var windowStartMs = System.currentTimeMillis()

            while (running.get() && activeClientSocket === socket) {
                val packetType = input.readByte()
                val ptsUs = input.readLong()
                val payloadLen = input.readInt()
                @Suppress("UNUSED_VARIABLE")
                val flags = input.readInt()

                if (payloadLen < 0 || payloadLen > MAX_PACKET_BYTES) {
                    throw IllegalStateException("Invalid packet length: $payloadLen")
                }

                val payload = if (payloadLen > 0) {
                    ByteArray(payloadLen).also { input.readFully(it) }
                } else {
                    ByteArray(0)
                }

                bytesInWindow += (17 + payloadLen)

                when (packetType) {
                    PKT_VIDEO_CONFIG -> {
                        videoDecoder.feedConfig(payload, session.width, session.height)
                    }
                    PKT_VIDEO_KEYFRAME -> {
                        videoDecoder.feedFrame(payload, ptsUs, isKeyframe = true)
                        framesInWindow++
                    }
                    PKT_VIDEO_DELTA -> {
                        videoDecoder.feedFrame(payload, ptsUs, isKeyframe = false)
                        framesInWindow++
                    }
                    PKT_AUDIO_PCM -> {
                        if (session.audioEnabled && payload.isNotEmpty()) {
                            audioPlayer.enqueue(payload)
                        }
                    }
                    PKT_PING -> {
                        // Keepalive packet; keeps soTimeout fresh
                    }
                }

                val now = System.currentTimeMillis()
                val elapsedMs = now - windowStartMs
                if (elapsedMs >= 1000L) {
                    val fps = ((framesInWindow * 1000L) / elapsedMs).toInt()
                    val mbps = (bytesInWindow * 8.0) / (elapsedMs * 1000.0)
                    listener.onStatsUpdated(fps, mbps)
                    framesInWindow = 0
                    bytesInWindow = 0L
                    windowStartMs = now
                }
            }
        } catch (_: EOFException) {
            disconnectReason = "Stream ended"
        } catch (e: Exception) {
            disconnectReason = e.message ?: "Connection closed"
            Log.i(TAG, "Client session ended: $disconnectReason")
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            if (activeClientSocket === socket) {
                activeClientSocket = null
                videoDecoder.stop()
                audioPlayer.stop()
                if (session != null) {
                    listener.onClientDisconnected(disconnectReason)
                }
            }
        }
    }
}
