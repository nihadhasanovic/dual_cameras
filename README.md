# dual_cameras (fork)

A fork of [RomanSlack/dual_cameras](https://github.com/RomanSlack/dual_cameras): record the front and
back camera at the same time in Flutter, into one portrait video or photo.

- **Android:** version 0.2 on the branch `v0.2`, with a new engine. Its unit tests pass, and it ran on
  one phone so far (Android 15, two `LEVEL_3` cameras, no concurrent camera feature).
- **iOS:** not part of 0.2 yet. `packages/dual_cameras_ios` is the original 0.1 code, which does not
  speak the new platform contract.

How to use it: [packages/dual_cameras](packages/dual_cameras/README.md). What changed and why:
[packages/dual_cameras/CHANGELOG.md](packages/dual_cameras/CHANGELOG.md).

```
packages/dual_cameras/                     the Dart API, and the example app
packages/dual_cameras_platform_interface/  the contract with the native side (Pigeon)
packages/dual_cameras_android/             Camera2 -> OpenGL ES -> MediaRecorder
packages/dual_cameras_ios/                 the original iOS code, not used by 0.2 yet
```

`ARCHITECTURE.md`, `MASTER_PLAN.md`, `SCOPE.md`, `BUILD_STATUS.md`, `IOS_HANDOFF.md` and `website/` come
from the original and describe 0.1. They still apply to the iOS code.

## Tests

```sh
cd packages/dual_cameras && flutter test
cd example && flutter build apk --debug && cd android
./gradlew :dual_cameras_android:testDebugUnitTest
# On a phone or emulator, also one that cannot open two cameras:
./gradlew :dual_cameras_android:connectedDebugAndroidTest
```

## License

[MIT](LICENSE) © [Roman Slack](https://romanslack.com)
