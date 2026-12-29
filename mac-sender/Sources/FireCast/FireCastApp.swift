import AppKit
import SwiftUI

@main
struct FireCastApp: App {
    @StateObject private var browser = BonjourBrowser()
    @StateObject private var streamer = ScreenStreamer()

    init() {
        NSApplication.shared.setActivationPolicy(.regular)
    }

    var body: some Scene {
        WindowGroup("FireCast") {
            ContentView(browser: browser, streamer: streamer)
                .onAppear {
                    browser.start()
                    NSApp.activate(ignoringOtherApps: true)
                }
        }
        .windowResizability(.contentSize)

        MenuBarExtra {
            VStack(alignment: .leading, spacing: 8) {
                switch streamer.state {
                case .casting(let name):
                    Text("Casting to \(name)")
                        .font(.headline)
                    Text("\(streamer.stats.fps) fps • \(String(format: "%.1f", streamer.stats.mbps)) Mbps")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Divider()
                    Button("Stop Casting") {
                        Task { await streamer.stopCasting() }
                    }
                case .connecting(let name):
                    Text("Connecting to \(name)...")
                    Button("Cancel") {
                        Task { await streamer.stopCasting() }
                    }
                default:
                    if browser.discoveredDevices.isEmpty {
                        Text("No Fire Sticks found on Wi-Fi")
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(browser.discoveredDevices) { device in
                            Button("Mirror to \(device.displayName)") {
                                Task { await streamer.startCasting(to: device) }
                            }
                        }
                    }
                }
                Divider()
                Button("Open FireCast Window") {
                    NSApp.activate(ignoringOtherApps: true)
                }
                Button("Quit FireCast") {
                    Task {
                        await streamer.stopCasting()
                        NSApp.terminate(nil)
                    }
                }
            }
            .padding(6)
        } label: {
            Image(systemName: streamer.state.isCasting ? "tv.fill" : "tv")
        }
    }
}
