// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "JingtouKit",
    platforms: [.iOS(.v15), .macOS(.v13)],
    products: [
        .library(name: "MirrorKit", targets: ["MirrorKit"]),
        .library(name: "MirrorMedia", targets: ["MirrorMedia"]),
    ],
    targets: [
        // 协议、发现、会话；不碰采集和编码，能在 Mac 上直接测。
        .target(name: "MirrorKit"),
        // 采集、编码、声音。
        .target(name: "MirrorMedia", dependencies: ["MirrorKit"]),
        // 电脑上的投屏工具：发假画面和声音，对着 tools/testreceiver 跑。
        .executableTarget(name: "jingtou-cast", dependencies: ["MirrorKit", "MirrorMedia"]),
        .target(name: "PropertySupport", path: "Tests/PropertySupport"),
        .testTarget(name: "MirrorKitTests", dependencies: ["MirrorKit", "PropertySupport"], exclude: ["Golden"]),
        .testTarget(name: "MirrorMediaTests", dependencies: ["MirrorMedia", "PropertySupport"]),
    ]
)
