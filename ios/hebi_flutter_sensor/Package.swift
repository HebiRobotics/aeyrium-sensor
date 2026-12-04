// swift-tools-version: 5.9
// The swift-tools-version declares the minimum version of Swift required to build this package.

import PackageDescription

let package = Package(
    name: "hebi_flutter_sensor",
    platforms: [
        .iOS("15.0")
    ],
    products: [
        .library(name: "hebi-flutter-sensor", targets: ["hebi_flutter_sensor"])
    ],
    dependencies: [
        .package(name: "FlutterFramework", path: "../FlutterFramework")
    ],
    targets: [
        .target(
            name: "hebi_flutter_sensor",
            dependencies: [
                .product(name: "FlutterFramework", package: "FlutterFramework")
            ],
            resources: [
                // The plugin uses no required-reason APIs, so the privacy
                // manifest is empty. Bundle it if that changes:
                // .process("PrivacyInfo.xcprivacy"),
            ],
            linkerSettings: [
                .linkedFramework("ARKit"),
                .linkedFramework("AVFoundation"),
                .linkedFramework("CoreMotion"),
            ]
        )
    ]
)
