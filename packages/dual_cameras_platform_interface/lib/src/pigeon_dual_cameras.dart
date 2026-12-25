import 'dart:async';

import 'dual_cameras_platform.dart';
import 'events.dart';
import 'messages.g.dart';

/// Default [DualCamerasPlatform] implementation backed by the Pigeon
/// channels. The same Dart code drives every platform; only the native side
/// differs. Implements [DualCameraFlutterApi] so what happens natively lands
/// in [events].
///
/// Channel setup is deferred until first use: `registerWith()` constructs this
/// during plugin registration, which can run *before* the Flutter binding is
/// initialized, and touching the [BinaryMessenger] there would throw.
class PigeonDualCameras extends DualCamerasPlatform
    implements DualCameraFlutterApi {
  final StreamController<DualCameraEvent> _events =
      StreamController<DualCameraEvent>.broadcast();

  late final DualCameraHostApi _api = () {
    DualCameraFlutterApi.setUp(this);
    return DualCameraHostApi();
  }();

  @override
  Stream<DualCameraEvent> get events {
    // Sets the channels up, so nothing is missed when the caller listens before
    // it issues a command.
    _api;
    return _events.stream;
  }

  @override
  Future<CameraCapabilities> probeSupport() => _api.probeSupport();

  @override
  Future<SessionInfo> initialize(SessionConfig config) =>
      _api.initialize(config);

  @override
  Future<void> setAwake(int sessionId, CameraLens lens, bool isAwake) =>
      _api.setAwake(sessionId, lens, isAwake);

  @override
  Future<void> setLayout(int sessionId, LayoutMessage layout) =>
      _api.setLayout(sessionId, layout);

  @override
  Future<void> setZoom(int sessionId, CameraLens lens, double zoom) =>
      _api.setZoom(sessionId, lens, zoom);

  @override
  Future<void> setFocusPoint(
    int sessionId,
    CameraLens lens,
    double x,
    double y,
  ) =>
      _api.setFocusPoint(sessionId, lens, x, y);

  @override
  Future<void> setTorchEnabled(int sessionId, bool isEnabled) =>
      _api.setTorchEnabled(sessionId, isEnabled);

  @override
  Future<String> takePhoto(int sessionId, {required bool mirrorFront}) =>
      _api.takePhoto(sessionId, mirrorFront);

  @override
  Future<void> startRecording(int sessionId) => _api.startRecording(sessionId);

  @override
  Future<String> stopRecording(int sessionId) => _api.stopRecording(sessionId);

  @override
  Future<void> dispose(int sessionId) => _api.dispose(sessionId);

  // --- DualCameraFlutterApi (native -> Dart) ---

  @override
  void onError(int sessionId, String code, String message) =>
      _events.add(DualCameraErrorEvent(sessionId, code, message));

  @override
  void onMaxDurationReached(int sessionId) =>
      _events.add(DualCameraMaxDurationEvent(sessionId));

  @override
  void onThermal(int sessionId, ThermalLevel level) =>
      _events.add(DualCameraThermalEvent(sessionId, level));

  @override
  void onFrameStats(int sessionId, FrameStats stats) =>
      _events.add(DualCameraStatsEvent(sessionId, stats));
}
