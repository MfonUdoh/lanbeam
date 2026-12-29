package com.firecast.receiver

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

class VideoDecoder(
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit,
) {
    companion object {
        private const val TAG = "FireCastVideo"
        private const val MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC
    }

    private val lock = Any()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var outputThread: Thread? = null
    private val running = AtomicBoolean(false)

    private var configuredWidth = 1920
    private var configuredHeight = 1080
    private var pendingConfig: ByteArray? = null
    private var awaitingKeyframe = true

    fun attachSurface(newSurface: Surface?) {
        synchronized(lock) {
            surface = newSurface
            if (newSurface == null) {
                releaseCodecLocked()
            } else if (pendingConfig != null && codec == null) {
                startCodecLocked(configuredWidth, configuredHeight, pendingConfig!!)
            }
        }
    }

    fun prepare(width: Int, height: Int) {
        synchronized(lock) {
            releaseCodecLocked()
            configuredWidth = width.coerceIn(160, 3840)
            configuredHeight = height.coerceIn(160, 2160)
            pendingConfig = null
            awaitingKeyframe = true
        }
    }

    fun feedConfig(annexBSpsPps: ByteArray, width: Int, height: Int) {
        synchronized(lock) {
            if (width > 0 && height > 0) {
                configuredWidth = width
                configuredHeight = height
            }
            pendingConfig = annexBSpsPps
            val activeSurface = surface ?: return

            if (codec == null) {
                startCodecLocked(configuredWidth, configuredHeight, annexBSpsPps)
            } else {
                queueBufferLocked(annexBSpsPps, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
            }
        }
    }

    fun feedFrame(annexBData: ByteArray, ptsUs: Long, isKeyframe: Boolean) {
        synchronized(lock) {
            if (codec == null) {
                val cfg = pendingConfig
                if (cfg != null && surface != null) {
                    startCodecLocked(configuredWidth, configuredHeight, cfg)
                } else {
                    return
                }
            }
            if (awaitingKeyframe && !isKeyframe) {
                return
            }
            if (isKeyframe) {
                awaitingKeyframe = false
            }
            val flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            queueBufferLocked(annexBData, ptsUs, flags)
        }
    }

    fun stop() {
        synchronized(lock) {
            pendingConfig = null
            awaitingKeyframe = true
            releaseCodecLocked()
        }
    }

    private fun startCodecLocked(width: Int, height: Int, spsPps: ByteArray) {
        val targetSurface = surface ?: return
        if (!targetSurface.isValid) return

        releaseCodecLocked()

        try {
            val format = MediaFormat.createVideoFormat(MIME_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }

            val decoder = MediaCodec.createDecoderByType(MIME_AVC)
            try {
                decoder.configure(format, targetSurface, null, 0)
            } catch (e: Exception) {
                // Retry without optional low-latency key on older vendor decoders
                Log.w(TAG, "Retrying configure without optional keys: ${e.message}")
                val basicFormat = MediaFormat.createVideoFormat(MIME_AVC, width, height)
                decoder.configure(basicFormat, targetSurface, null, 0)
            }

            decoder.start()
            codec = decoder
            running.set(true)
            awaitingKeyframe = true

            // Feed SPS/PPS codec config immediately
            queueBufferLocked(spsPps, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)

            outputThread = Thread({
                drainLoop(decoder)
            }, "FireCast-VideoOut").apply { start() }

            Log.i(TAG, "Hardware H.264 decoder started (${width}x${height})")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start MediaCodec", e)
            releaseCodecLocked()
        }
    }

    private fun queueBufferLocked(data: ByteArray, ptsUs: Long, flags: Int) {
        val decoder = codec ?: return
        try {
            val inputIndex = decoder.dequeueInputBuffer(15_000L)
            if (inputIndex >= 0) {
                val buffer = decoder.getInputBuffer(inputIndex) ?: return
                buffer.clear()
                if (data.size > buffer.capacity()) {
                    Log.w(TAG, "Frame larger than input buffer (${data.size} > ${buffer.capacity()})")
                    decoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                    return
                }
                buffer.put(data)
                decoder.queueInputBuffer(inputIndex, 0, data.size, ptsUs, flags)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to queue input buffer: ${e.message}")
        }
    }

    private fun drainLoop(decoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            try {
                val outIndex = decoder.dequeueOutputBuffer(info, 20_000L)
                when {
                    outIndex >= 0 -> {
                        // Render immediately to SurfaceView for lowest latency
                        decoder.releaseOutputBuffer(outIndex, true)
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = decoder.outputFormat
                        val w = outFormat.getInteger(MediaFormat.KEY_WIDTH)
                        val h = outFormat.getInteger(MediaFormat.KEY_HEIGHT)
                        Log.i(TAG, "Decoder output format changed: ${w}x${h}")
                        onVideoSizeChanged(w, h)
                    }
                }
            } catch (_: IllegalStateException) {
                break
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "Output drain error: ${e.message}")
                }
                break
            }
        }
    }

    private fun releaseCodecLocked() {
        running.set(false)
        outputThread?.interrupt()
        outputThread = null

        val decoder = codec
        codec = null
        if (decoder != null) {
            try {
                decoder.stop()
            } catch (_: Exception) {
            }
            try {
                decoder.release()
            } catch (_: Exception) {
            }
        }
    }
}
