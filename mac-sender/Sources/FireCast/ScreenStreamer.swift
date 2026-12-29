import AppKit
import CoreMedia
import Foundation
import ScreenCaptureKit

@MainActor
final class ScreenStreamer: NSObject, ObservableObject {
    @Published private(set) var state: CastState = .idle
    @Published private(set) var displays: [DisplayOption] = []
    @Published var selectedDisplayID: UInt32?
    @Published var quality: QualityPreset = .p1080_60
    @Published var captureAudio: Bool = true
    @Published private(set) var stats = StreamStats()
    @Published private(set) var needsScreenPermission: Bool = false

    private var stream: SCStream?
    private var outputHandler: StreamOutputHandler?
    private var encoder: VideoEncoder?
    private var client: StreamClient?
    private var elapsedTimer: Timer?
    private var streamStartDate: Date?

    private let videoQueue = DispatchQueue(label: "com.firecast.capture.video", qos: .userInteractive)
    private let audioQueue = DispatchQueue(label: "com.firecast.capture.audio", qos: .userInteractive)

    func refreshDisplays() async {
        do {
            let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
            let mapped = content.displays.enumerated().map { DisplayOption(display: $0.element, index: $0.offset) }
            displays = mapped
            needsScreenPermission = false
            if selectedDisplayID == nil || !mapped.contains(where: { $0.id == selectedDisplayID }) {
                selectedDisplayID = mapped.first?.id
            }
        } catch {
            needsScreenPermission = true
            displays = []
        }
    }

    func openScreenRecordingSettings() {
        if let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture") {
            NSWorkspace.shared.open(url)
        }
    }

    func startCasting(to target: FireCastTarget) async {
        guard !state.isBusy else { return }

        if displays.isEmpty {
            await refreshDisplays()
        }

        guard let displayOption = displays.first(where: { $0.id == selectedDisplayID }) ?? displays.first else {
            needsScreenPermission = true
            state = .error("Grant Screen & System Audio Recording permission in System Settings, then retry.")
            return
        }

        state = .connecting(target.displayName)

        let fitted = quality.fittedSize(
            for: displayOption.display.width,
            height: displayOption.display.height
        )
        let targetFPS = quality.fps
        let audioOn = captureAudio

        let streamClient = StreamClient()
        let videoEncoder = VideoEncoder(
            width: fitted.width,
            height: fitted.height,
            fps: targetFPS,
            bitRate: quality.bitRate,
            onConfig: { [weak streamClient] spsPps in
                streamClient?.sendPacket(type: .videoConfig, ptsUs: 0, payload: spsPps)
            },
            onFrame: { [weak streamClient] isKeyframe, annexB, ptsUs in
                streamClient?.sendPacket(
                    type: isKeyframe ? .videoKeyframe : .videoDelta,
                    ptsUs: ptsUs,
                    payload: annexB
                )
            }
        )

        do {
            try videoEncoder.start()
        } catch {
            state = .error(error.localizedDescription)
            return
        }

        self.client = streamClient
        self.encoder = videoEncoder

        streamClient.onStats = { [weak self] fps, mbps in
            Task { @MainActor in
                guard let self else { return }
                self.stats.width = fitted.width
                self.stats.height = fitted.height
                self.stats.fps = fps
                self.stats.mbps = mbps
            }
        }

        streamClient.onDisconnected = { [weak self] reason in
            Task { @MainActor in
                guard let self else { return }
                let wasCasting = self.state.isBusy
                await self.teardown()
                if wasCasting && reason != "Disconnected" {
                    self.state = .error(reason)
                } else {
                    self.state = .idle
                }
            }
        }

        streamClient.onReady = { [weak self] in
            Task { @MainActor in
                guard let self else { return }
                do {
                    try await self.startScreenCapture(
                        display: displayOption.display,
                        width: fitted.width,
                        height: fitted.height,
                        fps: targetFPS,
                        captureAudio: audioOn
                    )
                    self.stats = StreamStats(width: fitted.width, height: fitted.height, fps: 0, mbps: 0, elapsedSeconds: 0)
                    self.streamStartDate = Date()
                    self.startElapsedTimer()
                    self.state = .casting(target.displayName)
                } catch {
                    await self.teardown()
                    self.state = .error("Screen capture failed: \(error.localizedDescription)")
                }
            }
        }

        let hostName = Host.current().localizedName ?? "Mac"
        let handshake = HandshakeConfig(
            senderName: hostName,
            width: fitted.width,
            height: fitted.height,
            fps: targetFPS,
            sampleRate: 48000,
            channels: 2,
            audioEnabled: audioOn
        )

        streamClient.connect(to: target.endpoint, handshake: handshake)
    }

    func stopCasting() async {
        await teardown()
        state = .idle
    }

    private func startScreenCapture(
        display: SCDisplay,
        width: Int,
        height: Int,
        fps: Int,
        captureAudio: Bool
    ) async throws {
        let filter = SCContentFilter(display: display, excludingWindows: [])
        let config = SCStreamConfiguration()
        config.width = width
        config.height = height
        config.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(fps))
        config.queueDepth = 4
        config.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        config.showsCursor = true
        config.capturesAudio = captureAudio
        if captureAudio {
            config.sampleRate = 48000
            config.channelCount = 2
            config.excludesCurrentProcessAudio = true
        }

        guard let encoder, let client else { return }
        let handler = StreamOutputHandler(
            encoder: encoder,
            client: client,
            onError: { [weak self] error in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    await self.teardown()
                    self.state = .error("Capture stopped: \(error.localizedDescription)")
                }
            }
        )
        self.outputHandler = handler

        let scStream = SCStream(filter: filter, configuration: config, delegate: handler)
        try scStream.addStreamOutput(handler, type: .screen, sampleHandlerQueue: videoQueue)
        if captureAudio {
            try scStream.addStreamOutput(handler, type: .audio, sampleHandlerQueue: audioQueue)
        }
        try await scStream.startCapture()
        self.stream = scStream
    }

    private func teardown() async {
        elapsedTimer?.invalidate()
        elapsedTimer = nil
        streamStartDate = nil

        if let scStream = stream {
            stream = nil
            try? await scStream.stopCapture()
        }
        outputHandler = nil

        encoder?.stop()
        encoder = nil

        client?.disconnect()
        client = nil
    }

    private func startElapsedTimer() {
        elapsedTimer?.invalidate()
        elapsedTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
            Task { @MainActor in
                guard let self, let start = self.streamStartDate else { return }
                self.stats.elapsedSeconds = Int(Date().timeIntervalSince(start))
            }
        }
    }
}

private final class StreamOutputHandler: NSObject, SCStreamOutput, SCStreamDelegate {
    private let encoder: VideoEncoder
    private let client: StreamClient
    private let onError: (Error) -> Void

    init(encoder: VideoEncoder, client: StreamClient, onError: @escaping (Error) -> Void) {
        self.encoder = encoder
        self.client = client
        self.onError = onError
    }

    func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
        guard CMSampleBufferIsValid(sampleBuffer) else { return }

        switch type {
        case .screen:
            guard let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
            let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
            let duration = CMSampleBufferGetDuration(sampleBuffer)
            encoder.encode(pixelBuffer: pixelBuffer, pts: pts, duration: duration)

        case .audio:
            guard let pcmData = AudioConverter.toInt16StereoPCM(sampleBuffer), !pcmData.isEmpty else { return }
            let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
            let ptsUs = pts.isValid && pts.timescale > 0
                ? Int64((Double(pts.value) / Double(pts.timescale)) * 1_000_000.0)
                : 0
            client.sendPacket(type: .audioPCM, ptsUs: ptsUs, payload: pcmData)

        default:
            break
        }
    }

    func stream(_ stream: SCStream, didStopWithError error: Error) {
        onError(error)
    }
}
