// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "LocalCall",
    platforms: [
        .macOS(.v13)
    ],
    products: [
        .executable(
            name: "LocalCall",
            targets: ["LocalCall"]
        )
    ],
    targets: [
        .binaryTarget(
            name: "YbridOpus",
            url: "https://github.com/element-hq/opus-swift/releases/download/0.8.4/YbridOpus.xcframework.zip",
            checksum: "50e48d35b8ec41302fa9214c01077575b4fcfe7d1f8fcb964cb60afa3028424a"
        ),
        .target(
            name: "COpusCtl",
            dependencies: ["YbridOpus"],
            path: "Sources/COpusCtl",
            publicHeadersPath: "include"
        ),
        .executableTarget(
            name: "LocalCall",
            dependencies: ["COpusCtl"],
            path: "Sources/LocalCall",
            linkerSettings: [
                .linkedFramework("Network"),
                .linkedFramework("AVFoundation"),
                .linkedFramework("CoreAudio"),
                .linkedFramework("AudioToolbox"),
                .linkedFramework("UserNotifications"),
                .linkedFramework("ServiceManagement"),
                .linkedFramework("IOKit"),
                .linkedFramework("CoreImage"),
                .linkedFramework("AppKit"),
                .linkedFramework("SystemConfiguration"),
                .linkedFramework("CoreWLAN")
            ]
        ),
        .testTarget(
            name: "LocalCallTests",
            dependencies: ["LocalCall"],
            path: "Tests/LocalCallTests"
        )
    ]
)
