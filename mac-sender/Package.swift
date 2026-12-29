// swift-tools-version: 5.10
import PackageDescription

let package = Package(
    name: "FireCast",
    platforms: [
        .macOS(.v13)
    ],
    products: [
        .executable(name: "FireCast", targets: ["FireCast"])
    ],
    targets: [
        .executableTarget(
            name: "FireCast",
            path: "Sources/FireCast",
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
