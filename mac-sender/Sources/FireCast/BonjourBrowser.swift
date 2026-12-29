import Foundation
import Network

@MainActor
final class BonjourBrowser: ObservableObject {
    @Published private(set) var discoveredDevices: [FireCastTarget] = []
    @Published private(set) var isSearching: Bool = false

    private var browser: NWBrowser?
    private let queue = DispatchQueue(label: "com.firecast.bonjour")

    func start() {
        stop()
        let descriptor = NWBrowser.Descriptor.bonjour(type: "_firecast._tcp", domain: nil)
        let params = NWParameters()
        params.includePeerToPeer = true

        let browser = NWBrowser(for: descriptor, using: params)
        browser.stateUpdateHandler = { [weak self] state in
            Task { @MainActor in
                switch state {
                case .ready:
                    self?.isSearching = true
                case .failed, .cancelled:
                    self?.isSearching = false
                default:
                    break
                }
            }
        }

        browser.browseResultsChangedHandler = { [weak self] results, _ in
            var devices: [FireCastTarget] = []
            for result in results {
                if case let .service(name, _, _, _) = result.endpoint {
                    devices.append(.bonjour(name: name, endpoint: result.endpoint))
                }
            }
            devices.sort { $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending }
            Task { @MainActor in
                self?.discoveredDevices = devices
            }
        }

        self.browser = browser
        browser.start(queue: queue)
    }

    func stop() {
        browser?.cancel()
        browser = nil
        isSearching = false
    }
}
