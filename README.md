# FireCast — Open-Source Screen Mirroring to Amazon Fire TV Stick

Low-latency, local-network screen and audio mirroring to any Amazon Fire TV Stick (Fire OS 5–8 / Android API 22+) from a **native macOS app**, **Google Chrome**, or **Mozilla Firefox**—with zero cloud servers, zero ads, and zero subscriptions.

## Components

| Directory | Platform | Transport | Features |
|-----------|----------|-----------|----------|
| [`firestick-receiver/`](firestick-receiver) | Fire TV Stick / Android TV (Kotlin, API 22+) | TCP `:8765` (H.264 + PCM) & HTTP/WebRTC `:8766` | Dual-mode receiver: hardware `MediaCodec` + `AudioTrack` for native Mac casting, embedded Chromium WebView WebRTC for Chrome/Firefox extensions, mDNS (`_firecast._tcp`) auto-discovery, 10-foot standby UI, remote HUD controls |
| [`mac-sender/`](mac-sender) | macOS 13+ (SwiftUI, `ScreenCaptureKit`, `VideoToolbox`) | Direct LAN TCP (`:8765`) | Hardware H.264 encoding (no B-frames), 48 kHz stereo system audio, Bonjour auto-discovery, menu bar & window controls, 1080p/720p at 30/60 fps |
| [`chrome-extension/`](chrome-extension) | Google Chrome (Manifest V3) | LAN WebRTC (`:8766`) | One-click **Cast Current Tab** (with audio via `tabCapture` + offscreen WebRTC) or **Cast Screen / Window** (`desktopCapture`), live `LIVE` badge |
| [`firefox-extension/`](firefox-extension) | Mozilla Firefox 115+ (Manifest V3) | LAN WebRTC (`:8766`) | Compact controller window using `getDisplayMedia` + LAN WebRTC with live preview and audio support |

---

## Quick Start

### 1. Build & Sideload the Fire Stick Receiver APK

On your Fire Stick:
1. Open **Settings → My Fire TV → Developer Options** *(if hidden, click **About → [Your Fire TV Stick]** 7 times)*.
2. Enable **ADB Debugging** and **Apps from Unknown Sources** / **Install unknown apps**.
3. Note your Fire Stick's IP under **Settings → My Fire TV → About → Network**.

Build and sideload from your computer:
```bash
cd firestick-receiver
./gradlew assembleDebug   # or: gradle assembleDebug
adb connect <FIRESTICK_IP>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.firecast.receiver/.MainActivity
```

### 2. Native macOS Sender App (`FireCast.app`)

```bash
cd mac-sender
./build-app.sh
cp -R dist/FireCast.app /Applications/FireCast.app
open /Applications/FireCast.app
```
Grant **Local Network** and **Screen & System Audio Recording** on first launch, select your Fire Stick (auto-discovered over Wi-Fi, or enter its IP), and click **Mirror**.

### 3. Chrome Extension (Manifest V3)

1. Open `chrome://extensions` in Chrome.
2. Enable **Developer mode** (top right).
3. Click **Load unpacked** and select the `chrome-extension/` folder.
4. Pin **FireCast**, enter your Fire Stick's IP (port `8766`), and click **Cast Current Tab** or **Cast Screen / Window**.

### 4. Firefox Extension (Manifest V3)

1. Open `about:debugging#/runtime/this-firefox` in Firefox.
2. Click **Load Temporary Add-on...** and select `firefox-extension/manifest.json`.
3. Click the **FireCast** toolbar icon, enter your Fire Stick's IP (port `8766`), and click **Choose Screen or Window to Cast**.

---

## Fire TV Remote Controls

- **Select / Menu:** Toggle the live stats overlay (resolution, FPS, bitrate) while casting.
- **Back:** Stop the active cast (native or browser) and return to the standby screen.

## License

MIT — see [LICENSE](LICENSE).
