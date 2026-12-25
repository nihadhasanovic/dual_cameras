# dual_cameras

Record the front and back camera at the same time into one portrait `.mp4` or
photo, with a live preview. Android and iOS.

Only some phones can open both cameras together. Always check `isSupported()`
and keep a single camera to fall back to.

## Install

```yaml
dependencies:
  dual_cameras:
    git:
      url: https://github.com/nihadhasanovic/dual_cameras.git
      ref: v0.2
      path: packages/dual_cameras
```

- **Android:** the `CAMERA` permission, and `RECORD_AUDIO` for clips with sound,
  in the manifest. `minSdk` is 24.
- **iOS:** `NSCameraUsageDescription`, and `NSMicrophoneUsageDescription` for
  clips with sound, in `Info.plist`. iOS 15 or later.

Ask for the permissions before `initialize`; the package does not.

## Usage

```dart
import 'package:dual_cameras/dual_cameras.dart';

if (!await DualCameraController.isSupported()) {
  // Use a single camera.
}

final camera = DualCameraController(
  layout: DualLayout.pictureInPicture(circleInset: true, borderWidth: 0.006),
);
await camera.initialize();

// Shows both cameras.
DualCameraPreview(camera);

await camera.startRecording();
await camera.swapPrimary();
final String clip = await camera.stopRecording();
final String photo = await camera.takePhoto();
await camera.dispose();
```

`setZoom` and `setFocusPoint` work on each camera, `setTorchEnabled` on the back
one.

### One camera, and the other one later

`initialize(isSecondaryAwake: false)` opens the primary camera alone. `setAwake`
wakes the other one and lets it sleep again, also while recording, so a clip can
begin with one camera and get the second one on the way:

```dart
await camera.setAwake(CameraLens.front, true);
```

It completes once the camera delivers pictures. A sleeping camera leaves its
place in the layout empty, so give the layout an opacity of 0 meanwhile. To flip
between single cameras, wake the other one, `swapPrimary`, and let the first one
sleep. On iOS, a camera that was awake from the start only slows down to sleep, so
it saves less power.

### Layouts

`DualLayout.pictureInPicture`, `DualLayout.splitVertical` and
`DualLayout.splitHorizontal` cover the usual ones. `DualLayout` itself puts the
two cameras anywhere, with round corners, a border and an opacity. Sizes are
fractions of the picture, so one layout fits the preview, clips and photos.

`setLayout` works while recording. Call it for every frame of a drag or an
animation and the clip shows the same movement.

### Your own preview

Each camera is a Flutter texture of its own. Build any preview from
`camera.value.back!.textureId` and `camera.value.front!.textureId`, e.g. to
animate them with widgets, and send what it shows with `setLayout`.

### Good to know

- Close the cameras when the app goes to the background, and close other cameras
  of the app, also those of the `camera` plugin, before `initialize`.
- iPhones and iPads that can run both cameras together are supported: iPhone XS,
  XR and later.
- An Android phone is supported once both cameras ran together on it: many can
  without their maker promising it, and some cannot although it does. Until then
  `isSupported` is false and `probeSupport` says `untested`. To find out, open
  one camera and wake the other one for a moment:

  ```dart
  await camera.initialize(isSecondaryAwake: false);
  // Throws when the phone cannot. The first camera mostly runs on; when it does
  // not, `errorCode` says so.
  await camera.setAwake(CameraLens.front, true);
  await camera.setAwake(CameraLens.front, false);
  ```

  The answer stays until the phone's system is updated. After three failures in a
  row, a crash while both started, or a first camera that stopped as the second
  one opened, `isSupported` is false for as long, so ask it again after a failure.
- Some Android phones run both cameras only when both opened before one of them
  started. The camera that runs closes and opens again there when the other one
  wakes, for which its picture stands still for about a second.
- Android phones their system calls short of memory (`isLowRamDevice`) are not
  supported, unless their maker promises both cameras.
- The cameras are asked for a steady 30 frames per second. Some phones before
  Android 13 still slow one down in the dark; the clip then follows the faster
  one. An iPhone that gets too hot goes down to 20.
- When a camera stops while in use, e.g. as another app takes it,
  `value.errorCode` is `camera_error`. End the clip and `dispose`; a new
  controller can open the cameras again. With `recording_failed` only the clip
  ended, and `stopRecording` returns what it has on Android, while iOS leaves no
  clip then.
- Clips are 1080p unless asked otherwise, or the next smaller size the phone can
  encode while two cameras are open.
- `maxDuration` ends a clip by itself. `value.isRecording` turns false and
  `stopRecording` still returns the clip.
- `stopRecording` throws a `PlatformException` with the code `nothing_recorded`
  when the clip ended before its first frame.
- The pictures come upright only while the screen is in its natural orientation;
  otherwise `probeSupport` says `unsupportedOrientation`.
- To fake the cameras in tests, extend `DualCamerasPlatform` from
  `package:dual_cameras/platform_interface.dart` and set it as its `instance`.
- `DualCameraStatsOverlay` shows the frame rate and the drawing time. It needs
  `initialize(reportStats: true)`.

## License

MIT © RomanSlack
