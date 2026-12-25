## 0.2.0

Fork of 0.1.2, with a new engine on Android and on iOS. The API changed.

New:

* The secondary camera can be anywhere, at any size, also moving while a clip
  records: `DualLayout` takes rectangles, round corners, a border and an opacity.
* One camera can sleep: `initialize(isSecondaryAwake: false)` and `setAwake` turn
  the second one on and off, also while a clip records.
* `takePhoto(mirrorFront: false)` for a front camera photo that is no mirror.
* Zoom and focus for each camera, and the torch.
* Each camera is a Flutter texture of its own, for smooth previews made of
  widgets.
* Android phones can use both cameras together also when their maker does not
  promise it. CameraX refuses those, so Camera2 is used now. As no phone tells for
  sure, each of them counts as supported once both cameras ran on it, and as
  `untested` before.
* On Android 13 and later, Xiaomi phones, which halve the frame rate of a preview
  in a dim room, keep 30 frames per second, as they do while recording with one
  camera.
* Clips are as good as those of the phone's own camera app: its bit rates, and
  stereo sound. They keep an even pace when the cameras swap.
* A much reduced picture, such as a small bubble, does not flicker in clips and
  photos.
* A phone that fails to run both cameras three times in a row, or once crashes
  doing so, counts as unsupported until its system is updated.
* `DualCameraValue.errorCode` tells a lost camera from a failed recording, whose
  clip so far can still be fetched.
* `stopRecording` waits for a recording that is still starting, cameras that
  open after `dispose` are closed again, and late calls cannot reach cameras
  opened after them.
* `package:dual_cameras/platform_interface.dart`, to fake the cameras in tests.

Fixed on Android:

* Closing the cameras could crash, as the drawing context went before they had
  let go of it.
* Short clips could come back broken or empty as if they were fine. The end of a
  clip is not cut off anymore, and an empty one is an error.
* A recording that could not start crashed or was reported as started.
* `initialize` completed before the cameras were open; now it waits for the first
  pictures of both, and fails when they do not come.
* Pictures are turned by what the camera says, not by fixed angles.
* `maxDuration` was ignored.
* A bit rate that fits the size, instead of 4 Mbps for all of them, and a smaller
  size when the phone cannot encode the asked one.
* Clips keep their sound in step on phones whose cameras count time differently
  than the microphone.
* A camera that fails while in use is reported.
* The preview comes back after the system took its memory.

Removed: the debug channel, the made-up size limits in `CameraCapabilities`, and
the dropped frames in `FrameStats`, which were not measured.

## 0.1.2

* Require `dual_cameras_ios` ^0.1.1: crisp full-frame back camera, immediate
  camera/mic release on dispose, and true circular picture-in-picture.

## 0.1.1

* Docs: use an absolute banner image URL in the README so it renders on pub.dev.

## 0.1.0

* Initial release: front+back simultaneous capture with a unified manual GPU
  compositor (GLES on Android, Metal on iOS), single composited `.mp4` +
  composited photo, live preview, capability detection, and thermal telemetry.
