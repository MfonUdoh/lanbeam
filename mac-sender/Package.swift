// swift-tools-version: 5.10
import PackageDescription

let package = Package(
    name: "LanBeam",
    platforms: [
        .macOS(.v13)
    ],
    products: [
        .executable(name: "LanBeam", targets: ["LanBeam"])
    ],
    targets: [
        .executableTarget(
            name: "LanBeam",
            path: "Sources/LanBeam",
            linkerSettings: [
                .linkedFramework("ScreenCaptureKit"),
                .linkedFramework("VideoToolbox"),
                .linkedFramework("CoreMedia"),
                .linkedFramework("CoreVideo"),
                .linkedFramework("AudioToolbox"),
                .linkedFramework("Network"),
                .linkedFramework("AppKit"),
                .linkedFramework("SwiftUI")
            ]
        )
    ]
)
