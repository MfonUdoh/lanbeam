package com.firecast.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AudioPlayer {
    companion object {
        private const val TAG = "FireCastAudio"
        private const val MAX_QUEUED_CHUNKS = 8
    }

    private val queue = ArrayBlockingQueue<ByteArray>(MAX_QUEUED_CHUNKS)
    private val running = AtomicBoolean(false)
    private var audioTrack: AudioTrack? = null
    private var workerThread: Thread? = null

    @Synchronized
    fun start(sampleRate: Int = 48000, channels: Int = 2) {
        stop()

        val channelMask = if (channels == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }

        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            Log.e(TAG, "Invalid AudioTrack min buffer size: $minBuf")
            return
        }

        val bufferSize = (minBuf * 2).coerceAtLeast(16384)
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        audioTrack = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } else {
                AudioTrack(
                    attributes,
                    format,
                    bufferSize,
                    AudioTrack.MODE_STREAM,
                    AudioManager.AUDIO_SESSION_ID_GENERATE,
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create AudioTrack", e)
            return
        }

        queue.clear()
        running.set(true)

        try {
            audioTrack?.play()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start AudioTrack", e)
            stop()
            return
        }

        workerThread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            while (running.get()) {
                try {
                    val chunk = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                    val track = audioTrack ?: break
                    track.write(chunk, 0, chunk.size)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "Audio write failed: ${e.message}")
                }
            }
        }, "FireCast-Audio").apply { start() }
    }

    fun enqueue(pcmBytes: ByteArray) {
        if (!running.get()) return
        // Drop oldest frame if queue is full to keep latency tight
        while (!queue.offer(pcmBytes)) {
            queue.poll()
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        workerThread?.interrupt()
        workerThread = null
        queue.clear()
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
        } catch (_: Exception) {
        }
        try {
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
    }
}
