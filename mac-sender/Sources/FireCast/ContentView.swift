import SwiftUI

struct ContentView: View {
    @ObservedObject var browser: BonjourBrowser
    @ObservedObject var streamer: ScreenStreamer

    @AppStorage("manualIP") private var manualIP: String = ""
    @AppStorage("manualPort") private var manualPort: String = "8765"
    @State private var selectedTargetID: String?

    private var activeTarget: FireCastTarget? {
        if let id = selectedTargetID,
           let match = browser.discoveredDevices.first(where: { $0.id == id }) {
            return match
        }
        let trimmed = manualIP.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty {
            let port = UInt16(manualPort.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 8765
            return .manual(host: trimmed, port: port)
        }
        return browser.discoveredDevices.first
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            headerView

            if streamer.needsScreenPermission {
                permissionBanner
            }

            deviceSection

            settingsSection

            Spacer(minLength: 4)

            statusAndActionSection
        }
        .padding(20)
        .frame(width: 420, height: 530)
        .task {
            await streamer.refreshDisplays()
        }
        .onChange(of: browser.discoveredDevices) { devices in
            if selectedTargetID == nil, let first = devices.first {
                selectedTargetID = first.id
            }
        }
    }

    private var headerView: some View {
        HStack(spacing: 12) {
            ZStack {
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .fill(Color.orange.gradient)
                    .frame(width: 38, height: 38)
                Image(systemName: "tv.and.mediabox")
                    .font(.system(size: 18, weight: .semibold))
                    .foregroundColor(.white)
            }

            VStack(alignment: .leading, spacing: 2) {
                Text("FireCast")
                    .font(.title2.weight(.bold))
                Text("Mirror your Mac screen to Amazon Fire Stick")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Spacer()

            Button {
                browser.start()
                Task { await streamer.refreshDisplays() }
            } label: {
                Image(systemName: "arrow.clockwise")
            }
            .buttonStyle(.borderless)
            .help("Refresh Fire Sticks & Displays")
        }
    }

    private var permissionBanner: some View {
        HStack(spacing: 10) {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundColor(.orange)
            VStack(alignment: .leading, spacing: 2) {
                Text("Screen Recording Permission Required")
                    .font(.caption.weight(.semibold))
                Text("Allow FireCast in Privacy & Security, then refresh.")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
            Spacer()
            Button("Open Settings") {
                streamer.openScreenRecordingSettings()
            }
            .controlSize(.small)
        }
        .padding(10)
        .background(Color.orange.opacity(0.12), in: RoundedRectangle(cornerRadius: 10))
    }

    private var deviceSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("Fire Stick Receivers")
                    .font(.headline)
                Spacer()
                if browser.isSearching {
                    HStack(spacing: 4) {
                        ProgressView()
                            .controlSize(.mini)
                        Text("Scanning Wi-Fi")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
            }

            if browser.discoveredDevices.isEmpty {
                Text("No Fire Sticks discovered yet. Open FireCast on your Fire Stick, or enter its IP below.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .padding(10)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color.primary.opacity(0.05), in: RoundedRectangle(cornerRadius: 8))
            } else {
                VStack(spacing: 6) {
                    ForEach(browser.discoveredDevices) { device in
                        let isSelected = activeTarget?.id == device.id
                        Button {
                            selectedTargetID = device.id
                        } label: {
                            HStack {
                                Circle()
                                    .fill(isSelected ? Color.orange : Color.green)
                                    .frame(width: 8, height: 8)
                                VStack(alignment: .leading, spacing: 1) {
                                    Text(device.displayName)
                                        .font(.subheadline.weight(.medium))
                                    Text(device.subtitle)
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                if isSelected {
                                    Image(systemName: "checkmark.circle.fill")
                                        .foregroundColor(.orange)
                                }
                            }
                            .padding(.horizontal, 10)
                            .padding(.vertical, 8)
                            .background(
                                isSelected ? Color.orange.opacity(0.14) : Color.primary.opacity(0.05),
                                in: RoundedRectangle(cornerRadius: 8)
                            )
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            HStack(spacing: 8) {
                TextField("Manual IP (e.g. 192.168.1.42)", text: $manualIP)
                    .textFieldStyle(.roundedBorder)
                    .onChange(of: manualIP) { newVal in
                        if !newVal.trimmingCharacters(in: .whitespaces).isEmpty {
                            selectedTargetID = nil
                        }
                    }

                TextField("Port", text: $manualPort)
                    .textFieldStyle(.roundedBorder)
                    .frame(width: 68)
            }
        }
    }

    private var settingsSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Stream Settings")
                .font(.headline)

            if !streamer.displays.isEmpty {
                Picker("Display", selection: Binding(
                    get: { streamer.selectedDisplayID ?? streamer.displays.first?.id ?? 0 },
                    set: { streamer.selectedDisplayID = $0 }
                )) {
                    ForEach(streamer.displays) { option in
                        Text(option.title).tag(option.id)
                    }
                }
                .disabled(streamer.state.isBusy)
            }

            Picker("Quality", selection: $streamer.quality) {
                ForEach(QualityPreset.allCases) { preset in
                    Text(preset.rawValue).tag(preset)
                }
            }
            .disabled(streamer.state.isBusy)

            Toggle("Stream Mac System Audio", isOn: $streamer.captureAudio)
                .disabled(streamer.state.isBusy)
        }
        .padding(12)
        .background(Color.primary.opacity(0.04), in: RoundedRectangle(cornerRadius: 10))
    }

    private var statusAndActionSection: some View {
        VStack(spacing: 10) {
            switch streamer.state {
            case .idle:
                EmptyView()
            case .connecting(let name):
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text("Connecting to \(name)...")
                        .font(.caption)
                }
            case .casting(let name):
                HStack {
                    Circle().fill(Color.green).frame(width: 8, height: 8)
                    Text("Casting to \(name)")
                        .font(.caption.weight(.semibold))
                    Spacer()
                    Text(formattedStats)
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(.secondary)
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 8)
                .background(Color.green.opacity(0.12), in: RoundedRectangle(cornerRadius: 8))
            case .error(let msg):
                Text(msg)
                    .font(.caption)
                    .foregroundColor(.red)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }

            if streamer.state.isBusy {
                Button(role: .destructive) {
                    Task { await streamer.stopCasting() }
                } label: {
                    Label("Stop Casting", systemImage: "stop.circle.fill")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 6)
                }
                .buttonStyle(.borderedProminent)
                .tint(.red)
            } else {
                Button {
                    guard let target = activeTarget else { return }
                    Task { await streamer.startCasting(to: target) }
                } label: {
                    Label(
                        activeTarget != nullLabel ? "Mirror to \(activeTarget?.displayName ?? "Fire Stick")" : "Enter Fire Stick IP or Launch Receiver",
                        systemImage: "play.tv.fill"
                    )
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 6)
                }
                .buttonStyle(.borderedProminent)
                .tint(.orange)
                .disabled(activeTarget == nil)
            }
        }
    }

    private var nullLabel: FireCastTarget? { nil }

    private var formattedStats: String {
        let mins = streamer.stats.elapsedSeconds / 60
        let secs = streamer.stats.elapsedSeconds % 60
        return String(
            format: "%d fps • %.1f Mbps • %02d:%02d",
            streamer.stats.fps,
            streamer.stats.mbps,
            mins,
            secs
        )
    }
}
