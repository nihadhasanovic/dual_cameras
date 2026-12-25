# dual_cameras_ios

The iOS implementation of [`dual_cameras`](../dual_cameras/README.md). An app does
not need to depend on it directly. It works with Swift Package Manager and
CocoaPods.

| File | Does |
| --- | --- |
| `DualCamerasPlugin` | Answers the calls from Dart, keeps the one open session |
| `DualCameraSession` | Opens and closes both cameras and the microphone, takes photos and records |
| `LensCamera` | One camera of the `AVCaptureMultiCamSession`: format, zoom, focus, torch |
| `CameraTexture` | Hands a camera's pictures to Flutter as they are |
| `DualCameraRenderer` | Draws both cameras together with Metal, for clips and photos |
| `DualCameraRecorder` | Records what is drawn, with the sound, through `AVAssetWriter` |
| `DualCameraLayout` | Sizes, cropping and the pace of a clip |
