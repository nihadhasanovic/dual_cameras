import 'dart:async';

import 'package:dual_cameras_platform_interface/dual_cameras_platform_interface.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'dual_layout.dart';

/// Immutable snapshot of the controller's state, exposed via [ValueListenable].
@immutable
class DualCameraValue {
  const DualCameraValue({
    required this.layout,
    this.back,
    this.front,
    this.isRecording = false,
    this.thermal = ThermalLevel.nominal,
    this.stats,
    this.errorCode,
    this.errorMessage,
  });

  /// Where the two cameras sit in the picture.
  final DualLayout layout;

  /// The open cameras; null until [isInitialized].
  final LensInfo? back;
  final LensInfo? front;

  /// Whether a clip is recording. Turns false when the clip reaches its longest
  /// duration, or when the recording fails.
  final bool isRecording;

  final ThermalLevel thermal;

  /// How drawing goes; null unless [DualCameraController.initialize] was asked
  /// to report it.
  final FrameStats? stats;

  /// What went wrong last while the cameras were open:
  ///
  /// * `camera_error`: a camera stopped, e.g. as another app took it. Its
  ///   picture stands still until both are opened again.
  /// * `drawing_failed`: the same, as the phone could not draw a picture.
  /// * `recording_failed`: the clip ended, e.g. as the storage is full. What it
  ///   has so far can be fetched with [DualCameraController.stopRecording].
  final String? errorCode;

  /// The details of [errorCode], for logs.
  final String? errorMessage;

  /// Whether the cameras are open and deliver pictures.
  bool get isInitialized => back != null && front != null;

  /// The open camera [lens]; null until [isInitialized].
  LensInfo? operator [](CameraLens lens) =>
      lens == CameraLens.back ? back : front;

  DualCameraValue copyWith({
    DualLayout? layout,
    LensInfo? back,
    LensInfo? front,
    bool? isRecording,
    ThermalLevel? thermal,
    FrameStats? stats,
    String? errorCode,
    String? errorMessage,
  }) {
    return DualCameraValue(
      layout: layout ?? this.layout,
      back: back ?? this.back,
      front: front ?? this.front,
      isRecording: isRecording ?? this.isRecording,
      thermal: thermal ?? this.thermal,
      stats: stats ?? this.stats,
      errorCode: errorCode ?? this.errorCode,
      errorMessage: errorMessage ?? this.errorMessage,
    );
  }
}

/// Opens the front and the back camera together and records both into one clip
/// or photo. One of them can sleep, for pictures of a single camera; it wakes
/// without a gap in the clip, see [setAwake].
///
/// ```dart
/// if (!await DualCameraController.isSupported()) { /* use one camera */ }
/// final camera = DualCameraController();
/// await camera.initialize();
/// // DualCameraPreview(camera) shows both cameras.
/// await camera.startRecording();
/// await camera.swapPrimary();
/// final clip = await camera.stopRecording();
/// await camera.dispose();
/// ```
///
/// Only one can be open at a time; opening another one closes it. Close it when
/// the app goes to the background, and close other cameras of the app first.
/// Calls that fail throw a [PlatformException].
class DualCameraController extends ValueNotifier<DualCameraValue> {
  DualCameraController({DualLayout? layout})
      : super(
          DualCameraValue(layout: layout ?? DualLayout.pictureInPicture()),
        );

  final DualCamerasPlatform _platform = DualCamerasPlatform.instance;
  StreamSubscription<DualCameraEvent>? _events;
  int? _sessionId;
  Future<void>? _recordingStart;

  /// Set while [initialize] runs.
  Completer<void>? _opening;
  bool _isDisposed = false;

  /// Checks whether this device can open its front and back camera together,
  /// without opening them, and why it cannot.
  static Future<CameraCapabilities> probeSupport() async {
    try {
      return await DualCamerasPlatform.instance.probeSupport();
    } on PlatformException catch (error) {
      if (error.code != 'channel-error') rethrow;
      return CameraCapabilities(
        isSupported: false,
        reason: UnsupportedReason.unsupportedPlatform,
      );
    }
  }

  /// Convenience wrapper over [probeSupport].
  static Future<bool> isSupported() async => (await probeSupport()).isSupported;

  /// Opens both cameras; completes once both deliver pictures. The camera and,
  /// with [recordAudio], the microphone permission must be granted. After a
  /// failure it can be tried again.
  ///
  /// Without [isSecondaryAwake], [DualLayout.secondary] sleeps until
  /// [setAwake] wakes it. The pictures are then those of one camera.
  ///
  /// With [maxDuration], a clip ends by itself at that length. It still has to
  /// be fetched with [stopRecording]. [reportStats] fills
  /// [DualCameraValue.stats].
  Future<void> initialize({
    bool isSecondaryAwake = true,
    DualResolution resolution = DualResolution.hd1080,
    VideoCodec codec = VideoCodec.h264,
    bool recordAudio = true,
    Duration? maxDuration,
    bool reportStats = false,
  }) async {
    if (_isDisposed || _opening != null || _sessionId != null) {
      throw StateError('The cameras are open already, or were closed for good');
    }
    final Completer<void> opening = _opening = Completer<void>();
    try {
      // Listens first, as the first events come right after the cameras open.
      _events ??= _platform.events.listen(_onEvent);
      final DualLayout openedLayout = value.layout;
      final SessionInfo session = await _platform.initialize(
        SessionConfig(
          layout: openedLayout.toMessage(),
          isSecondaryAwake: isSecondaryAwake,
          resolution: resolution,
          codec: codec,
          recordAudio: recordAudio,
          maxDurationMs: maxDuration?.inMilliseconds ?? 0,
          reportStats: reportStats,
        ),
      );
      if (_isDisposed) {
        await _platform.dispose(session.id);
        throw StateError('The cameras were closed while they opened');
      }
      _sessionId = session.id;
      value = value.copyWith(back: session.back, front: session.front);
      // Moved while the cameras opened.
      if (value.layout != openedLayout) await setLayout(value.layout);
    } finally {
      _opening = null;
      opening.complete();
    }
  }

  /// Wakes [lens] or puts it to sleep, also while recording: the other camera
  /// goes on without a gap, except on some Android phones, where its picture
  /// stands still for about a second as [lens] wakes. Completes once [lens]
  /// delivers pictures, or no longer does.
  ///
  /// A sleeping camera saves power. It leaves its place in the layout empty,
  /// so hide it there, or make the other one [DualLayout.primary], first.
  Future<void> setAwake(CameraLens lens, bool isAwake) =>
      _platform.setAwake(_openSessionId, lens, isAwake);

  /// Moves the cameras in the picture, also while recording. Call it for every
  /// frame of an animation to have the clip show it too. Does nothing after
  /// [dispose], as an animation may run on for a moment.
  Future<void> setLayout(DualLayout layout) async {
    if (_isDisposed) return;
    value = value.copyWith(layout: layout);
    final int? sessionId = _sessionId;
    if (sessionId == null) return;
    await _platform.setLayout(sessionId, layout.toMessage());
  }

  /// Lets the two cameras trade places.
  Future<void> swapPrimary() =>
      setLayout(value.layout.copyWith(primary: value.layout.secondary));

  /// Zooms [lens], within [LensInfo.minZoom] and [LensInfo.maxZoom].
  Future<void> setZoom(CameraLens lens, double zoom) =>
      _platform.setZoom(_openSessionId, lens, zoom);

  /// Focuses [lens] on [point], a fraction of the width and height of its
  /// texture.
  Future<void> setFocusPoint(CameraLens lens, Offset point) =>
      _platform.setFocusPoint(_openSessionId, lens, point.dx, point.dy);

  /// Turns the back camera's torch on or off, whichever camera is
  /// [DualLayout.primary].
  Future<void> setTorchEnabled(bool isEnabled) =>
      _platform.setTorchEnabled(_openSessionId, isEnabled);

  /// Takes a photo laid out like the preview; returns the path of a JPEG. With
  /// [mirrorFront], the front camera comes as a mirror or not, whatever
  /// [DualLayout.mirrorFront] says: a mirror turns writing around.
  Future<String> takePhoto({bool? mirrorFront}) => _platform.takePhoto(
        _openSessionId,
        mirrorFront: mirrorFront ?? value.layout.mirrorFront,
      );

  Future<void> startRecording() async {
    final Future<void> start = _platform.startRecording(_openSessionId);
    _recordingStart = start;
    await start;
    if (_isDisposed) return;
    value = value.copyWith(isRecording: true);
  }

  /// Ends the clip; returns the path of the .mp4.
  ///
  /// Throws a [PlatformException] with the code `nothing_recorded` when it
  /// ended before it had a frame.
  Future<String> stopRecording() async {
    // A short press can end before the recording has started.
    await _recordingStart;
    try {
      return await _platform.stopRecording(_openSessionId);
    } finally {
      if (!_isDisposed) value = value.copyWith(isRecording: false);
    }
  }

  int get _openSessionId =>
      _sessionId ?? (throw StateError('The cameras are closed'));

  void _onEvent(DualCameraEvent event) {
    if (event.sessionId != _sessionId) return;
    value = switch (event) {
      DualCameraErrorEvent(:final code, :final message) => value.copyWith(
          errorCode: code,
          errorMessage: message,
          isRecording: code == 'recording_failed' ? false : null,
        ),
      DualCameraMaxDurationEvent() => value.copyWith(isRecording: false),
      DualCameraThermalEvent(:final level) => value.copyWith(thermal: level),
      DualCameraStatsEvent(:final stats) => value.copyWith(stats: stats),
    };
  }

  /// Closes the cameras; completes once others can open them. A clip that is
  /// still recording is thrown away.
  @override
  Future<void> dispose() async {
    if (_isDisposed) return;
    _isDisposed = true;
    final int? sessionId = _sessionId;
    _sessionId = null;
    _events?.cancel();
    super.dispose();
    // Cameras that are still opening close as soon as they are open.
    await _opening?.future;
    if (sessionId != null) await _platform.dispose(sessionId);
  }
}
