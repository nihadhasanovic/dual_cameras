# dual_cameras_android

The Android implementation of [`dual_cameras`](../dual_cameras/README.md). An app
does not need to depend on it directly.

| File | Does |
| --- | --- |
| `DualCamerasPlugin` | Answers the calls from Dart, keeps the one open session |
| `DualCameraSession` | Opens and closes both cameras, takes photos and records |
| `LensCamera` | One camera, through Camera2: frames, zoom, focus, torch |
| `DualCameraRenderer` | Draws each camera into its Flutter texture, and both into clips and photos, on a thread of its own |
| `DualCameraRecorder` | Records what is drawn, with the microphone, through `MediaRecorder` |
| `DualCameraLayout` | Sizes, cropping and frame times |
