import Foundation
import Network
import ScreenCaptureKit

enum FireCastTarget: Identifiable, Hashable {
    case bonjour(name: String, endpoint: NWEndpoint)
    case manual(host: String, port: UInt16)

    var id: String {
        switch self {
        case .bonjour(let name, _):
            return "bonjour:\(name)"
        case .manual(let host, let port):
            return "manual:\(host):\(port)"
        }
    }

    var displayName: String {
        switch self {
        case .bonjour(let name, _):
            return name
        case .manual(let host, let port):
            return "\(host):\(port)"
        }
    }

    var subtitle: String {
        switch self {
        case .bonjour:
            return "Auto-discovered on Wi-Fi"
        case .manual(let host, let port):
            return "Manual IP • \(host):\(port)"
        }
    }

    var endpoint: NWEndpoint {
        switch self {
        case .bonjour(_, let endpoint):
            return endpoint
        case .manual(let host, let port):
            return NWEndpoint.hostPort(
                host: NWEndpoint.Host(host),
                port: NWEndpoint.Port(rawValue: port) ?? 8765
            )
        }
    }
}

enum QualityPreset: String, CaseIterable, Identifiable {
    case p1080_60 = "1080p • 60 fps"
    case p1080_30 = "1080p • 30 fps"
    case p720_60 = "720p • 60 fps"
    case p720_30 = "720p • 30 fps"

    var id: String { rawValue }

    var maxWidth: Int {
        switch self {
        case .p1080_60, .p1080_30: return 1920
        case .p720_60, .p720_30: return 1280
        }
    }

    var maxHeight: Int {
        switch self {
        case .p1080_60, .p1080_30: return 1080
        case .p720_60, .p720_30: return 720
        }
    }

    var fps: Int {
        switch self {
        case .p1080_60, .p720_60: return 60
        case .p1080_30, .p720_30: return 30
        }
    }

    var bitRate: Int {
        switch self {
        case .p1080_60: return 10_000_000
        case .p1080_30: return 6_000_000
        case .p720_60: return 5_500_000
        case .p720_30: return 3_500_000
        }
    }

    func fittedSize(for displayWidth: Int, height displayHeight: Int) -> (width: Int, height: Int) {
        let srcW = max(displayWidth, 1)
        let srcH = max(displayHeight, 1)
        let scale = min(Double(maxWidth) / Double(srcW), Double(maxHeight) / Double(srcH), 1.0)
        // H.264 requires even dimensions
        let w = max(2, (Int((Double(srcW) * scale).rounded()) / 2) * 2)
        let h = max(2, (Int((Double(srcH) * scale).rounded()) / 2) * 2)
        return (w, h)
    }
}

struct DisplayOption: Identifiable, Hashable {
    let display: SCDisplay
    let index: Int

    var id: UInt32 { display.displayID }

    var title: String {
        if index == 0 {
            return "Main Display (\(display.width)×\(display.height))"
        }
        return "Display \(index + 1) (\(display.width)×\(display.height))"
    }

    static func == (lhs: DisplayOption, rhs: DisplayOption) -> Bool {
        lhs.id == rhs.id
    }

    func hash(into hasher: inout Hasher) {
        hasher.combine(id)
    }
}

struct StreamStats {
    var width: Int = 0
    var height: Int = 0
    var fps: Int = 0
    var mbps: Double = 0
    var elapsedSeconds: Int = 0
}

enum CastState: Equatable {
    case idle
    case connecting(String)
    case casting(String)
    case error(String)

    var isCasting: Bool {
        if case .casting = self { return true }
        return false
    }

    var isBusy: Bool {
        switch self {
        case .connecting, .casting: return true
        default: return false
        }
    }
}
