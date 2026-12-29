package com.firecast.receiver

import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity(), SurfaceHolder.Callback, StreamServer.Listener {

    companion object {
        private const val TAG = "FireCastMain"
        const val LISTEN_PORT = 8765
        const val WEB_PORT = 8766
    }

    private enum class CastMode {
        NONE,
        NATIVE_TCP,
        BROWSER_WEBRTC,
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var videoSurface: SurfaceView
    private lateinit var webReceiverView: WebView
    private lateinit var standbyOverlay: LinearLayout
    private lateinit var hudOverlay: LinearLayout
    private lateinit var deviceNameText: TextView
    private lateinit var ipAddressText: TextView
    private lateinit var hudTitle: TextView
    private lateinit var hudDetail: TextView

    private lateinit var videoDecoder: VideoDecoder
    private lateinit var audioPlayer: AudioPlayer
    private lateinit var streamServer: StreamServer
    private lateinit var webSignalingServer: WebSignalingServer
    private lateinit var nsdAdvertiser: NsdAdvertiser

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingOffers = ConcurrentHashMap<Int, CompletableFuture<String>>()
    private val offerIdCounter = AtomicInteger(1)

    @Volatile
    private var activeMode: CastMode = CastMode.NONE
    private var currentSession: SessionInfo? = null
    private var videoWidth = 1920
    private var videoHeight = 1080
    private var webPageLoaded = false

    private val hideHudRunnable = Runnable {
        hudOverlay.visibility = View.GONE
    }

    private val refreshIpRunnable = object : Runnable {
        override fun run() {
            updateNetworkInfo()
            mainHandler.postDelayed(this, 5000L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        rootContainer = findViewById(R.id.rootContainer)
        videoSurface = findViewById(R.id.videoSurface)
        webReceiverView = findViewById(R.id.webReceiverView)
        standbyOverlay = findViewById(R.id.standbyOverlay)
        hudOverlay = findViewById(R.id.hudOverlay)
        deviceNameText = findViewById(R.id.deviceNameText)
        ipAddressText = findViewById(R.id.ipAddressText)
        hudTitle = findViewById(R.id.hudTitle)
        hudDetail = findViewById(R.id.hudDetail)

        videoSurface.holder.addCallback(this)

        audioPlayer = AudioPlayer()
        videoDecoder = VideoDecoder { w, h ->
            mainHandler.post {
                videoWidth = w
                videoHeight = h
                fitVideoSurface()
            }
        }
        streamServer = StreamServer(LISTEN_PORT, videoDecoder, audioPlayer, this)
        nsdAdvertiser = NsdAdvertiser(this, LISTEN_PORT)

        webSignalingServer = WebSignalingServer(
            port = WEB_PORT,
            deviceNameProvider = { nsdAdvertiser.deviceDisplayName() },
            lanIpProvider = { findLanIpv4Address() },
            isCastingProvider = { activeMode != CastMode.NONE },
            onOfferReceived = { sdp, senderName -> dispatchOfferToWebView(sdp, senderName) },
            onStopRequested = { mainHandler.post { stopBrowserCast() } },
        )

        setupWebReceiverView()

        deviceNameText.text = nsdAdvertiser.deviceDisplayName()
        updateNetworkInfo()

        rootContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            fitVideoSurface()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebReceiverView() {
        webReceiverView.setBackgroundColor(android.graphics.Color.BLACK)
        webReceiverView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
        }
        webReceiverView.webChromeClient = WebChromeClient()
        webReceiverView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                webPageLoaded = true
                Log.i(TAG, "Embedded WebRTC receiver page loaded")
            }
        }
        webReceiverView.addJavascriptInterface(WebBridge(), "FireCastBridge")
    }

    private fun dispatchOfferToWebView(sdp: String, senderName: String): CompletableFuture<String> {
        val future = CompletableFuture<String>()
        val reqId = offerIdCounter.getAndIncrement()
        pendingOffers[reqId] = future

        mainHandler.post {
            // Stop any native TCP session before starting browser WebRTC
            if (activeMode == CastMode.NATIVE_TCP) {
                streamServer.disconnectCurrentClient()
            }
            if (!webPageLoaded) {
                webReceiverView.loadUrl("http://127.0.0.1:$WEB_PORT/receiver.html")
            }
            val quotedSdp = JSONObject.quote(sdp)
            val quotedName = JSONObject.quote(senderName)
            val js = "window.firecastHandleOffer && window.firecastHandleOffer($reqId, $quotedSdp, $quotedName);"
            webReceiverView.evaluateJavascript(js, null)
        }

        return future
    }

    private fun stopBrowserCast() {
        webReceiverView.evaluateJavascript("window.firecastStop && window.firecastStop();", null)
        if (activeMode == CastMode.BROWSER_WEBRTC) {
            activeMode = CastMode.NONE
            webReceiverView.visibility = View.GONE
            videoSurface.visibility = View.VISIBLE
            hudOverlay.visibility = View.GONE
            standbyOverlay.visibility = View.VISIBLE
            updateNetworkInfo()
        }
    }

    inner class WebBridge {
        @JavascriptInterface
        fun onWebRtcAnswer(requestId: Int, answerSdp: String, error: String) {
            val future = pendingOffers.remove(requestId) ?: return
            if (error.isNotEmpty() || answerSdp.isEmpty()) {
                future.completeExceptionally(IllegalStateException(error.ifEmpty { "Empty SDP answer" }))
            } else {
                future.complete(answerSdp)
            }
        }

        @JavascriptInterface
        fun onWebRtcConnected(senderName: String) {
            mainHandler.post {
                activeMode = CastMode.BROWSER_WEBRTC
                videoSurface.visibility = View.GONE
                webReceiverView.visibility = View.VISIBLE
                standbyOverlay.visibility = View.GONE
                hudTitle.text = "Casting from $senderName"
                hudDetail.text = "WebRTC • Connected"
                showHudTemporarily(4000L)
            }
        }

        @JavascriptInterface
        fun onWebRtcStats(width: Int, height: Int, fps: Int, mbps: Double) {
            mainHandler.post {
                if (activeMode != CastMode.BROWSER_WEBRTC) return@post
                hudDetail.text = String.format(Locale.US, "%d×%d • %d fps • %.1f Mbps • WebRTC", width, height, fps, mbps)
            }
        }

        @JavascriptInterface
        fun onWebRtcDisconnected(reason: String) {
            mainHandler.post {
                if (activeMode == CastMode.BROWSER_WEBRTC) {
                    activeMode = CastMode.NONE
                    webReceiverView.visibility = View.GONE
                    videoSurface.visibility = View.VISIBLE
                    hudOverlay.visibility = View.GONE
                    standbyOverlay.visibility = View.VISIBLE
                    updateNetworkInfo()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        streamServer.start()
        webSignalingServer.start()
        webReceiverView.loadUrl("http://127.0.0.1:$WEB_PORT/receiver.html")
        nsdAdvertiser.start { registeredName ->
            mainHandler.post {
                deviceNameText.text = registeredName
            }
        }
        mainHandler.post(refreshIpRunnable)
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveMode()
    }

    override fun onStop() {
        super.onStop()
        mainHandler.removeCallbacks(refreshIpRunnable)
        mainHandler.removeCallbacks(hideHudRunnable)
        stopBrowserCast()
        nsdAdvertiser.stop()
        streamServer.stop()
        webSignalingServer.stop()
        videoDecoder.stop()
        audioPlayer.stop()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        videoDecoder.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        videoDecoder.attachSurface(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        videoDecoder.attachSurface(null)
    }

    override fun onClientConnected(session: SessionInfo) {
        mainHandler.post {
            if (activeMode == CastMode.BROWSER_WEBRTC) {
                stopBrowserCast()
            }
            activeMode = CastMode.NATIVE_TCP
            currentSession = session
            videoWidth = session.width
            videoHeight = session.height
            webReceiverView.visibility = View.GONE
            videoSurface.visibility = View.VISIBLE
            fitVideoSurface()
            standbyOverlay.visibility = View.GONE
            hudTitle.text = "Casting from ${session.senderName}"
            hudDetail.text = "${session.width}×${session.height} • ${session.fps} fps"
            showHudTemporarily(4000L)
        }
    }

    override fun onClientDisconnected(reason: String) {
        mainHandler.post {
            if (activeMode == CastMode.NATIVE_TCP) {
                activeMode = CastMode.NONE
                currentSession = null
                hudOverlay.visibility = View.GONE
                standbyOverlay.visibility = View.VISIBLE
                updateNetworkInfo()
            }
        }
    }

    override fun onStatsUpdated(fps: Int, mbps: Double) {
        mainHandler.post {
            if (activeMode != CastMode.NATIVE_TCP) return@post
            val session = currentSession
            val res = "${videoWidth}×${videoHeight}"
            val audioTag = if (session?.audioEnabled == true) " • Audio" else ""
            hudDetail.text = String.format(Locale.US, "%s • %d fps • %.1f Mbps%s", res, fps, mbps, audioTag)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                when (activeMode) {
                    CastMode.NATIVE_TCP -> {
                        streamServer.disconnectCurrentClient()
                        true
                    }
                    CastMode.BROWSER_WEBRTC -> {
                        stopBrowserCast()
                        true
                    }
                    CastMode.NONE -> super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> {
                if (activeMode != CastMode.NONE) {
                    if (hudOverlay.visibility == View.VISIBLE) {
                        mainHandler.removeCallbacks(hideHudRunnable)
                        hudOverlay.visibility = View.GONE
                    } else {
                        showHudTemporarily(5000L)
                    }
                    true
                } else {
                    updateNetworkInfo()
                    true
                }
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun showHudTemporarily(durationMs: Long) {
        mainHandler.removeCallbacks(hideHudRunnable)
        hudOverlay.visibility = View.VISIBLE
        mainHandler.postDelayed(hideHudRunnable, durationMs)
    }

    private fun fitVideoSurface() {
        val containerW = rootContainer.width
        val containerH = rootContainer.height
        if (containerW <= 0 || containerH <= 0 || videoWidth <= 0 || videoHeight <= 0) return

        val containerAspect = containerW.toFloat() / containerH.toFloat()
        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()

        val targetW: Int
        val targetH: Int
        if (videoAspect > containerAspect) {
            targetW = containerW
            targetH = (containerW / videoAspect).toInt()
        } else {
            targetH = containerH
            targetW = (containerH * videoAspect).toInt()
        }

        val lp = videoSurface.layoutParams as FrameLayout.LayoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            videoSurface.layoutParams = lp
        }
    }

    private fun updateNetworkInfo() {
        val ip = findLanIpv4Address()
        ipAddressText.text = ip ?: "No Wi-Fi / Ethernet IP"
    }

    private fun findLanIpv4Address(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val priority = when {
                    iface.name.startsWith("wlan") -> 1
                    iface.name.startsWith("eth") -> 2
                    else -> 3
                }
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        addr.hostAddress?.let { candidates.add(priority to it) }
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun enableImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        }
    }
}
