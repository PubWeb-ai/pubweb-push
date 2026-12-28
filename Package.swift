// swift-tools-version: 5.9
import PackageDescription

let strict: [SwiftSetting] = [.enableExperimentalFeature("StrictConcurrency")]

let package = Package(
    name: "PubWebPush",
    platforms: [
        .iOS(.v15),
        .macOS(.v13),
    ],
    products: [
        .library(name: "PubWebPush", targets: ["PubWebPush"]),
    ],
    dependencies: [
        .package(url: "https://github.com/PubWeb-ai/pubweb-analytics.git", from: "0.4.0"),
    ],
    targets: [
        .target(
            name: "PubWebPush",
            dependencies: [.product(name: "PubWebAnalytics", package: "pubweb-analytics")],
            path: "ios/Sources/PubWebPush",
            resources: [.copy("PrivacyInfo.xcprivacy")],
            swiftSettings: strict
        ),
        .testTarget(
            name: "PubWebPushTests",
            dependencies: ["PubWebPush", .product(name: "PubWebAnalytics", package: "pubweb-analytics")],
            path: "ios/Tests/PubWebPushTests",
            swiftSettings: strict
        ),
    ]
)
