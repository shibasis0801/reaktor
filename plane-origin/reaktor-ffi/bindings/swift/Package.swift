// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "ReaktorFfi",
    platforms: [
        .iOS(.v16),
        .macOS(.v13),
    ],
    products: [
        .library(
            name: "ReaktorFfi",
            targets: ["ReaktorFfi"]
        ),
    ],
    targets: [
        .target(
            name: "CReaktorFfi",
            path: "Sources/CReaktorFfi",
            publicHeadersPath: "include"
        ),
        .target(
            name: "ReaktorFfi",
            dependencies: ["CReaktorFfi"],
            path: "Sources/ReaktorFfi"
        ),
    ]
)
