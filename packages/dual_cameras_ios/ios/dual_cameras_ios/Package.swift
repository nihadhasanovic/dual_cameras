// swift-tools-version: 5.9

import PackageDescription

let package = Package(
  name: "dual_cameras_ios",
  platforms: [
    .iOS("15.0")
  ],
  products: [
    .library(name: "dual-cameras-ios", targets: ["dual_cameras_ios"])
  ],
  dependencies: [
    .package(name: "FlutterFramework", path: "../FlutterFramework")
  ],
  targets: [
    .target(
      name: "dual_cameras_ios",
      dependencies: [
        .product(name: "FlutterFramework", package: "FlutterFramework")
      ]
    )
  ]
)
