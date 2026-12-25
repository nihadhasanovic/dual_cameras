# dual_cameras (fork)

A fork of [RomanSlack/dual_cameras](https://github.com/RomanSlack/dual_cameras): record the front and
back camera at the same time in Flutter, into one portrait video or photo.

Version 0.2 is on the branch `v0.2`, with new engines for Android and iOS. Their unit tests pass, and
each ran on one phone so far: Android 15 with two `LEVEL_3` cameras and no concurrent camera feature,
and an iPhone 13.

How to use it: [packages/dual_cameras](packages/dual_cameras/README.md). What changed and why:
[packages/dual_cameras/CHANGELOG.md](packages/dual_cameras/CHANGELOG.md).

```
packages/dual_cameras/                     the Dart API, and the example app
packages/dual_cameras_platform_interface/  the contract with the native side (Pigeon)
packages/dual_cameras_android/             Camera2 -> OpenGL ES -> MediaRecorder
packages/dual_cameras_ios/                 AVCaptureMultiCamSession -> Metal -> AVAssetWriter
```

`ARCHITECTURE.md`, `MASTER_PLAN.md`, `SCOPE.md`, `BUILD_STATUS.md`, `IOS_HANDOFF.md` and `website/` come
from the original and describe 0.1.

## Tests

```sh
cd packages/dual_cameras && flutter test
cd example && flutter build apk --debug && cd android
./gradlew :dual_cameras_android:testDebugUnitTest
# On a phone or emulator, also one that cannot open two cameras:
./gradlew :dual_cameras_android:connectedDebugAndroidTest

# iOS, on a simulator:
cd packages/dual_cameras/example && flutter build ios --simulator --debug && cd ios
xcodebuild test -workspace Runner.xcworkspace -scheme Runner \
  -destination "platform=iOS Simulator,name=<a simulator>" -only-testing:RunnerTests
```

## License

[MIT](LICENSE) © [Roman Slack](https://romanslack.com)
