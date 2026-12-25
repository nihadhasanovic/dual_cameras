// Pigeon contract for dual_cameras.
//
// Regenerate with:
//   dart run pigeon --input pigeons/messages.dart
//
// Generated outputs are checked in (lib/src/messages.g.dart, and Messages.g.kt
// and Messages.g.swift in the implementation packages).
import 'package:pigeon/pigeon.dart';

@ConfigurePigeon(
  PigeonOptions(
    dartOut: 'lib/src/messages.g.dart',
    dartPackageName: 'dual_cameras_platform_interface',
    kotlinOut:
        '../dual_cameras_android/android/src/main/kotlin/com/romanslack/dual_cameras_android/Messages.g.kt',
    kotlinOptions: KotlinOptions(
      package: 'com.romanslack.dual_cameras_android',
    ),
    swiftOut:
        '../dual_cameras_ios/ios/dual_cameras_ios/Sources/dual_cameras_ios/Messages.g.swift',
  ),
)

/// Which physical camera a feed comes from.
enum CameraLens { back, front }

/// The size of clips and photos, upright. Clips fall back to a smaller size when
/// the phone cannot encode this one next to two open cameras.
enum DualResolution { sd480, hd720, hd1080 }

/// The video codec to record with. [hevc] falls back to [h264].
enum VideoCodec { h264, hevc }

/// Thermal pressure buckets, normalized across platforms.
enum ThermalLevel { nominal, fair, serious, critical }

/// Why this device cannot open both cameras right now.
enum UnsupportedReason {
  /// The device cannot run its front and back camera together.
  noConcurrentCamera,

  /// The screen is turned away from its natural orientation, in which the
  /// pictures come upright.
  unsupportedOrientation,

  /// There is no implementation for this platform.
  unsupportedPlatform,

  /// Nobody knows yet, as Android phones do not tell for sure. Waking the second
  /// camera once next to the first one finds out.
  untested,
}

/// Whether this device can open its front and back camera together.
class CameraCapabilities {
  CameraCapabilities({required this.isSupported, this.reason});

  bool isSupported;

  /// Set only when [isSupported] is false.
  UnsupportedReason? reason;
}

/// A rectangle in the picture, as fractions of its width and height from its
/// top left corner. It may reach past the picture.
class RectMessage {
  RectMessage({
    required this.left,
    required this.top,
    required this.right,
    required this.bottom,
  });

  double left;
  double top;
  double right;
  double bottom;
}

/// Where the two cameras sit in the picture.
class LayoutMessage {
  LayoutMessage({
    required this.primary,
    required this.primaryRect,
    required this.secondaryRect,
    required this.cornerRadius,
    required this.borderWidth,
    required this.borderColor,
    required this.opacity,
    required this.mirrorFront,
  });

  /// The camera drawn first, below the other one.
  CameraLens primary;
  RectMessage primaryRect;
  RectMessage secondaryRect;

  /// The secondary camera's corners, as a fraction of the picture's width.
  double cornerRadius;

  /// The line just inside the secondary camera's edge, as a fraction of the
  /// picture's width.
  double borderWidth;

  /// ARGB.
  int borderColor;

  /// The secondary camera's opacity.
  double opacity;

  /// Whether the front camera shows and records like a mirror.
  bool mirrorFront;
}

/// Everything needed to open the cameras.
class SessionConfig {
  SessionConfig({
    required this.layout,
    required this.isSecondaryAwake,
    required this.resolution,
    required this.codec,
    required this.recordAudio,
    required this.maxDurationMs,
    required this.reportStats,
  });

  LayoutMessage layout;

  /// Whether the camera that is not [LayoutMessage.primary] delivers frames from
  /// the start, or sleeps until [DualCameraHostApi.setAwake].
  bool isSecondaryAwake;
  DualResolution resolution;
  VideoCodec codec;
  bool recordAudio;

  /// The longest a clip can get; 0 for no limit.
  int maxDurationMs;

  /// Whether to send [DualCameraFlutterApi.onFrameStats].
  bool reportStats;
}

/// One open camera.
class LensInfo {
  LensInfo({
    required this.textureId,
    required this.minZoom,
    required this.maxZoom,
    required this.hasTorch,
  });

  /// The camera's live picture for Flutter's `Texture`: upright, cut to the
  /// shape of the whole picture (9:16).
  int textureId;
  double minZoom;
  double maxZoom;
  bool hasTorch;
}

/// The open cameras. Every other call names them by [id], so a late call for
/// cameras that are closed cannot reach the ones opened after them.
class SessionInfo {
  SessionInfo({required this.id, required this.back, required this.front});

  int id;
  LensInfo back;
  LensInfo front;
}

/// How drawing went over the last second.
class FrameStats {
  FrameStats({required this.fps, required this.drawMs});

  /// Frames of the primary camera drawn per second.
  double fps;

  /// Mean time the drawing thread spent on such a frame, in ms.
  double drawMs;
}

/// Commands: Dart -> native. Each one completes once its work is done.
@HostApi()
abstract class DualCameraHostApi {
  /// Checks the device without opening a camera.
  @async
  CameraCapabilities probeSupport();

  /// Opens the cameras. Completes once those that are awake deliver frames, and
  /// closes cameras that were still open.
  @async
  SessionInfo initialize(SessionConfig config);

  /// Wakes a camera, or puts it to sleep, without a gap in the frames of the
  /// other one. Completes once it delivers frames, or no longer does.
  @async
  void setAwake(int sessionId, CameraLens lens, bool isAwake);

  @async
  void setLayout(int sessionId, LayoutMessage layout);

  @async
  void setZoom(int sessionId, CameraLens lens, double zoom);

  /// Focuses on a point of the camera's upright picture, given as fractions of
  /// its width and height.
  @async
  void setFocusPoint(int sessionId, CameraLens lens, double x, double y);

  /// Turns the back camera's torch on or off.
  @async
  void setTorchEnabled(int sessionId, bool isEnabled);

  /// Returns the path of a JPEG laid out like the preview. [mirrorFront] stands
  /// in for [LayoutMessage.mirrorFront] in it.
  @async
  String takePhoto(int sessionId, bool mirrorFront);

  @async
  void startRecording(int sessionId);

  /// Returns the path of the finished .mp4.
  @async
  String stopRecording(int sessionId);

  @async
  void dispose(int sessionId);
}

/// What happens on its own: native -> Dart.
@FlutterApi()
abstract class DualCameraFlutterApi {
  /// A camera or the recording failed while in use.
  void onError(int sessionId, String code, String message);

  /// The clip reached its longest duration and ended. It still has to be
  /// fetched with [DualCameraHostApi.stopRecording].
  void onMaxDurationReached(int sessionId);
  void onThermal(int sessionId, ThermalLevel level);
  void onFrameStats(int sessionId, FrameStats stats);
}
