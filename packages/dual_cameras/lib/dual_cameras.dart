/// Record the front and back camera together into one video or photo, with a
/// live preview.
library dual_cameras;

export 'package:dual_cameras_platform_interface/dual_cameras_platform_interface.dart'
    show
        CameraCapabilities,
        CameraLens,
        DualResolution,
        FrameStats,
        LensInfo,
        ThermalLevel,
        UnsupportedReason,
        VideoCodec;

export 'src/dual_camera_controller.dart'
    show DualCameraController, DualCameraValue;
export 'src/dual_camera_hud.dart' show DualCameraStatsOverlay;
export 'src/dual_camera_preview.dart' show DualCameraPreview;
export 'src/dual_layout.dart' show DualLayout, InsetCorner;
