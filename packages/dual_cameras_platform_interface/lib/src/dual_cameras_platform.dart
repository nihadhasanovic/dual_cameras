import 'package:plugin_platform_interface/plugin_platform_interface.dart';

import 'events.dart';
import 'messages.g.dart';
import 'pigeon_dual_cameras.dart';

/// The interface that platform implementations of dual_cameras must
/// implement.
///
/// Platform implementations should extend this class rather than implement it
/// as `dual_cameras` does not consider newly added methods to be
/// breaking changes. Extending this class (using `extends`) ensures that the
/// subclass will get the default implementation, while platform implementations
/// that `implements` this interface will be broken by newly added
/// [DualCamerasPlatform] methods.
abstract class DualCamerasPlatform extends PlatformInterface {
  DualCamerasPlatform() : super(token: _token);

  static final Object _token = Object();

  static DualCamerasPlatform _instance = PigeonDualCameras();

  /// The default instance to use.
  ///
  /// Defaults to the Pigeon-backed implementation, which works identically on
  /// every platform that registers the native side.
  static DualCamerasPlatform get instance => _instance;

  static set instance(DualCamerasPlatform value) {
    PlatformInterface.verify(value, _token);
    _instance = value;
  }

  /// What happens on its own on the native side, as a broadcast stream.
  Stream<DualCameraEvent> get events =>
      throw UnimplementedError('events has not been implemented.');

  /// Checks whether this device can open its front and back camera together,
  /// without opening them.
  Future<CameraCapabilities> probeSupport() =>
      throw UnimplementedError('probeSupport() has not been implemented.');

  /// Opens the cameras; completes once those that are awake deliver frames.
  Future<SessionInfo> initialize(SessionConfig config) =>
      throw UnimplementedError('initialize() has not been implemented.');

  /// Wakes [lens] or puts it to sleep; completes once it delivers frames, or no
  /// longer does.
  Future<void> setAwake(int sessionId, CameraLens lens, bool isAwake) =>
      throw UnimplementedError('setAwake() has not been implemented.');

  Future<void> setLayout(int sessionId, LayoutMessage layout) =>
      throw UnimplementedError('setLayout() has not been implemented.');

  Future<void> setZoom(int sessionId, CameraLens lens, double zoom) =>
      throw UnimplementedError('setZoom() has not been implemented.');

  /// [x] and [y] are fractions of the camera's upright picture.
  Future<void> setFocusPoint(
    int sessionId,
    CameraLens lens,
    double x,
    double y,
  ) =>
      throw UnimplementedError('setFocusPoint() has not been implemented.');

  Future<void> setTorchEnabled(int sessionId, bool isEnabled) =>
      throw UnimplementedError('setTorchEnabled() has not been implemented.');

  /// Takes a photo laid out like the preview; resolves to its path.
  /// [mirrorFront] stands in for that of the layout.
  Future<String> takePhoto(int sessionId, {required bool mirrorFront}) =>
      throw UnimplementedError('takePhoto() has not been implemented.');

  Future<void> startRecording(int sessionId) =>
      throw UnimplementedError('startRecording() has not been implemented.');

  /// Ends the clip; resolves to its path.
  Future<String> stopRecording(int sessionId) =>
      throw UnimplementedError('stopRecording() has not been implemented.');

  Future<void> dispose(int sessionId) =>
      throw UnimplementedError('dispose() has not been implemented.');
}
