import Foundation
import Network

enum PacketType: UInt8 {
    case videoConfig = 0x01
    case videoKeyframe = 0x02
    case videoDelta = 0x03
    case audioPCM = 0x04
    case ping = 0x05
}

struct HandshakeConfig: Codable {
    let senderName: String
    let width: Int
    let height: Int
    let fps: Int
    let sampleRate: Int
    let channels: Int
    let audioEnabled: Bool
}

final class StreamClient {
    private let queue = DispatchQueue(label: "com.firecast.stream.net")
    private var connection: NWConnection?
    private var keepaliveTimer: DispatchSourceTimer?
    private var inFlightPackets = 0
    private let maxInFlightPackets = 12
    private var isConnected = false
    private var closed = false

    private var bytesSentWindow: Int64 = 0
    private var framesSentWindow: Int = 0
    private var windowStart = Date()

    var onReady: (() -> Void)?
    var onDisconnected: ((String) -> Void)?
    var onStats: ((Int, Double) -> Void)?

    func connect(to endpoint: NWEndpoint, handshake: HandshakeConfig) {
        queue.async { [weak self] in
            guard let self else { return }
            self.closed = false
            self.inFlightPackets = 0
            self.bytesSentWindow = 0
            self.framesSentWindow = 0
            self.windowStart = Date()

            let tcpOptions = NWProtocolTCP.Options()
            tcpOptions.noDelay = true
            tcpOptions.enableKeepalive = true
            tcpOptions.connectionTimeout = 6

            let params = NWParameters(tls: nil, tcp: tcpOptions)
            let conn = NWConnection(to: endpoint, using: params)
            self.connection = conn

            conn.stateUpdateHandler = { [weak self] state in
                guard let self else { return }
                switch state {
                case .ready:
                    self.isConnected = true
                    self.sendHandshake(handshake)
                    self.startKeepalive()
                    self.onReady?()
                case .failed(let error):
                    self.handleDisconnect("Connection failed: \(error.localizedDescription)")
                case .waiting(let error):
                    self.handleDisconnect("Unable to reach Fire Stick: \(error.localizedDescription)")
                case .cancelled:
                    self.handleDisconnect("Disconnected")
                default:
                    break
                }
            }

            conn.start(queue: self.queue)
        }
    }

    func sendPacket(type: PacketType, ptsUs: Int64, payload: Data, flags: UInt32 = 0) {
        queue.async { [weak self] in
            guard let self, self.isConnected, !self.closed, let conn = self.connection else { return }

            // Drop non-essential delta video or audio packets if network backs up
            if (type == .videoDelta || type == .audioPCM) && self.inFlightPackets >= self.maxInFlightPackets {
                return
            }

            var frame = Data(capacity: 17 + payload.count)
            frame.append(type.rawValue)

            var ptsBE = ptsUs.bigEndian
            withUnsafeBytes(of: &ptsBE) { frame.append(contentsOf: $0) }

            var lenBE = UInt32(payload.count).bigEndian
            withUnsafeBytes(of: &lenBE) { frame.append(contentsOf: $0) }

            var flagsBE = flags.bigEndian
            withUnsafeBytes(of: &flagsBE) { frame.append(contentsOf: $0) }

            if !payload.isEmpty {
                frame.append(payload)
            }

            self.inFlightPackets += 1
            self.bytesSentWindow += Int64(frame.count)
            if type == .videoKeyframe || type == .videoDelta {
                self.framesSentWindow += 1
            }

            self.maybeEmitStats()

            conn.send(content: frame, completion: .contentProcessed { [weak self] error in
                guard let self else { return }
                self.inFlightPackets = max(0, self.inFlightPackets - 1)
                if let error, !self.closed {
                    self.handleDisconnect("Send error: \(error.localizedDescription)")
                }
            })
        }
    }

    func disconnect() {
        queue.async { [weak self] in
            guard let self else { return }
            self.closed = true
            self.isConnected = false
            self.keepaliveTimer?.cancel()
            self.keepaliveTimer = nil
            self.connection?.stateUpdateHandler = nil
            self.connection?.cancel()
            self.connection = nil
        }
    }

    private func sendHandshake(_ config: HandshakeConfig) {
        guard let conn = connection else { return }
        guard let jsonData = try? JSONEncoder().encode(config) else {
            handleDisconnect("Failed to encode handshake")
            return
        }

        var packet = Data(capacity: 12 + jsonData.count)
        packet.append(contentsOf: "FCST0001".utf8)
        var lenBE = UInt32(jsonData.count).bigEndian
        withUnsafeBytes(of: &lenBE) { packet.append(contentsOf: $0) }
        packet.append(jsonData)

        conn.send(content: packet, completion: .contentProcessed { [weak self] error in
            if let error, let self, !self.closed {
                self.handleDisconnect("Handshake failed: \(error.localizedDescription)")
            }
        })
    }

    private func startKeepalive() {
        keepaliveTimer?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 2.5, repeating: 2.5)
        timer.setEventHandler { [weak self] in
            guard let self, self.isConnected, !self.closed else { return }
            self.sendPacket(type: .ping, ptsUs: 0, payload: Data())
        }
        timer.resume()
        keepaliveTimer = timer
    }

    private func maybeEmitStats() {
        let now = Date()
        let elapsed = now.timeIntervalSince(windowStart)
        if elapsed >= 1.0 {
            let fps = Int((Double(framesSentWindow) / elapsed).rounded())
            let mbps = (Double(bytesSentWindow) * 8.0) / (elapsed * 1_000_000.0)
            onStats?(fps, mbps)
            framesSentWindow = 0
            bytesSentWindow = 0
            windowStart = now
        }
    }

    private func handleDisconnect(_ reason: String) {
        if closed { return }
        closed = true
        isConnected = false
        keepaliveTimer?.cancel()
        keepaliveTimer = nil
        connection?.stateUpdateHandler = nil
        connection?.cancel()
        connection = nil
        onDisconnected?(reason)
    }
}
