import 'dart:async';

import 'package:dual_cameras/dual_cameras.dart';
import 'package:dual_cameras/platform_interface.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';

/// Two cameras that open when told to and record nothing.
class _FakePlatform extends DualCamerasPlatform {
  final StreamController<DualCameraEvent> eventController =
      StreamController<DualCameraEvent>.broadcast();

  /// While set, opening the cameras waits for it.
  Completer<void>? opening;

  /// While set, starting a recording waits for it.
  Completer<void>? recordingStart;
  Exception? openError;
  Exception? stopError;

  /// What was asked for, in order.
  final List<String> calls = [];
  final List<LayoutMessage> layouts = [];

  @override
  Stream<DualCameraEvent> get events => eventController.stream;

  @override
  Future<CameraCapabilities> probeSupport() async =>
      CameraCapabilities(isSupported: true);

  @override
  Future<SessionInfo> initialize(SessionConfig config) async {
    calls.add(config.isSecondaryAwake ? 'initialize' : 'initialize one');
    layouts.add(config.layout);
    await opening?.future;
    final Exception? error = openError;
    if (error != null) throw error;
    LensInfo lens(int textureId) => LensInfo(
          textureId: textureId,
          minZoom: 1,
          maxZoom: 4,
          hasTorch: true,
        );
    return SessionInfo(id: 7, back: lens(1), front: lens(2));
  }

  @override
  Future<void> setAwake(int sessionId, CameraLens lens, bool isAwake) async =>
      calls.add('${lens.name} awake: $isAwake');

  @override
  Future<void> setLayout(int sessionId, LayoutMessage layout) async =>
      layouts.add(layout);

  @override
  Future<void> startRecording(int sessionId) async {
    calls.add('start $sessionId');
    await recordingStart?.future;
  }

  @override
  Future<String> stopRecording(int sessionId) async {
    calls.add('stop $sessionId');
    final Exception? error = stopError;
    if (error != null) throw error;
    return '/tmp/clip.mp4';
  }

  @override
  Future<String> takePhoto(int sessionId, {required bool mirrorFront}) async {
    calls.add('photo, mirrored: $mirrorFront');
    return '/tmp/shot.jpg';
  }

  @override
  Future<void> dispose(int sessionId) async => calls.add('dispose $sessionId');
}

void main() {
  late _FakePlatform platform;
  late DualCameraController camera;

  setUp(() {
    DualCamerasPlatform.instance = platform = _FakePlatform();
    camera = DualCameraController();
  });

  test('a platform without an implementation is not supported', () async {
    TestWidgetsFlutterBinding.ensureInitialized();
    DualCamerasPlatform.instance = PigeonDualCameras();

    final capabilities = await DualCameraController.probeSupport();

    expect(capabilities.isSupported, isFalse);
    expect(capabilities.reason, UnsupportedReason.unsupportedPlatform);
  });

  test('is initialized once both cameras are open', () async {
    expect(camera.value.isInitialized, isFalse);

    await camera.initialize();

    expect(camera.value.isInitialized, isTrue);
    expect(camera.value[CameraLens.back]!.textureId, 1);
    expect(camera.value[CameraLens.front]!.textureId, 2);
  });

  test('one camera can sleep from the start and wake later', () async {
    await camera.initialize(isSecondaryAwake: false);
    await camera.setAwake(CameraLens.front, true);
    await camera.setAwake(CameraLens.back, false);

    expect(platform.calls,
        ['initialize one', 'front awake: true', 'back awake: false']);
  });

  test('a photo is mirrored like the preview unless told otherwise', () async {
    await camera.initialize();
    await camera.takePhoto();
    await camera.takePhoto(mirrorFront: false);

    expect(platform.calls.skip(1),
        ['photo, mirrored: true', 'photo, mirrored: false']);
  });

  test('can be opened again after it failed, but not twice', () async {
    platform.openError = PlatformException(code: 'in_use');
    await expectLater(camera.initialize(), throwsA(isA<PlatformException>()));
    expect(camera.value.isInitialized, isFalse);

    platform.openError = null;
    await camera.initialize();

    expect(camera.value.isInitialized, isTrue);
    await expectLater(camera.initialize(), throwsStateError);
  });

  test('closes cameras that open after it was disposed', () async {
    platform.opening = Completer<void>();
    final Future<void> opened = camera.initialize();
    bool isClosed = false;
    final Future<void> closed = camera.dispose().then((_) => isClosed = true);
    await pumpEventQueue();
    expect(isClosed, isFalse, reason: 'the phone is still opening them');
    platform.opening!.complete();

    await expectLater(opened, throwsStateError);
    await closed;
    expect(platform.calls, ['initialize', 'dispose 7']);
  });

  test('a layout set while the cameras open is not lost', () async {
    platform.opening = Completer<void>();
    final Future<void> opened = camera.initialize();
    await camera.setLayout(const DualLayout.splitVertical());
    platform.opening!.complete();
    await opened;

    expect(platform.layouts, hasLength(2));
    expect(platform.layouts.last.primaryRect.bottom, 0.5);
  });

  test('swapping changes the primary camera and nothing else', () async {
    await camera.initialize();
    final DualLayout before = camera.value.layout;

    await camera.swapPrimary();

    expect(camera.value.layout, before.copyWith(primary: CameraLens.front));
    expect(platform.layouts.last.primary, CameraLens.front);
  });

  test('a stop waits for the recording to start', () async {
    await camera.initialize();
    platform.recordingStart = Completer<void>();
    final Future<void> started = camera.startRecording();
    final Future<String> clip = camera.stopRecording();
    await pumpEventQueue();
    expect(platform.calls, isNot(contains('stop 7')));

    platform.recordingStart!.complete();
    await started;

    expect(await clip, '/tmp/clip.mp4');
    expect(camera.value.isRecording, isFalse);
  });

  test('is not recording anymore after a stop that failed', () async {
    await camera.initialize();
    await camera.startRecording();
    expect(camera.value.isRecording, isTrue);
    platform.stopError = PlatformException(code: 'nothing_recorded');

    await expectLater(
      camera.stopRecording(),
      throwsA(isA<PlatformException>()),
    );

    expect(camera.value.isRecording, isFalse);
  });

  test('follows the events of its own cameras only', () async {
    await camera.initialize();
    await camera.startRecording();

    platform.eventController
      ..add(const DualCameraThermalEvent(6, ThermalLevel.critical))
      ..add(const DualCameraMaxDurationEvent(6));
    await pumpEventQueue();
    expect(camera.value.thermal, ThermalLevel.nominal);
    expect(camera.value.isRecording, isTrue);

    platform.eventController
      ..add(const DualCameraThermalEvent(7, ThermalLevel.serious))
      ..add(const DualCameraErrorEvent(7, 'camera_error', 'in use'))
      ..add(const DualCameraMaxDurationEvent(7));
    await pumpEventQueue();
    expect(camera.value.thermal, ThermalLevel.serious);
    expect(camera.value.errorCode, 'camera_error');
    expect(camera.value.errorMessage, 'in use');
    expect(camera.value.isRecording, isFalse);
  });

  test('a recording that failed has ended, but not one whose camera did',
      () async {
    await camera.initialize();
    await camera.startRecording();

    platform.eventController
        .add(const DualCameraErrorEvent(7, 'camera_error', 'in use'));
    await pumpEventQueue();
    expect(camera.value.isRecording, isTrue);

    platform.eventController
        .add(const DualCameraErrorEvent(7, 'recording_failed', 'disk full'));
    await pumpEventQueue();
    expect(camera.value.isRecording, isFalse);
    expect(camera.value.errorCode, 'recording_failed');
    expect(await camera.stopRecording(), '/tmp/clip.mp4');
  });

  test('calls after dispose fail', () async {
    await camera.initialize();
    await camera.dispose();
    await camera.dispose();

    expect(platform.calls, ['initialize', 'dispose 7']);
    expect(camera.takePhoto, throwsStateError);
  });

  test('an animation may set layouts after dispose', () async {
    await camera.initialize();
    await camera.dispose();

    await camera.setLayout(const DualLayout.splitVertical());

    expect(platform.layouts, hasLength(1), reason: 'only the one to open with');
  });

  testWidgets('the preview puts the cameras where the layout says',
      (tester) async {
    tester.view.physicalSize = const Size(900, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await camera.initialize();
    await camera.setLayout(
      const DualLayout(secondaryRect: Rect.fromLTRB(0.5, 0.1, 0.9, 0.325)),
    );
    await tester.pumpWidget(
      Directionality(
        textDirection: TextDirection.ltr,
        child: DualCameraPreview(camera),
      ),
    );
    Rect rectOf(int textureId) => tester.getRect(
          find.ancestor(
            of: find.byWidgetPredicate(
              (widget) => widget is Texture && widget.textureId == textureId,
            ),
            matching: find.byType(FittedBox),
          ),
        );

    expect(rectOf(1), const Rect.fromLTRB(0, 0, 900, 1600));
    expect(rectOf(2),
        rectMoreOrLessEquals(const Rect.fromLTRB(450, 160, 810, 520)));

    await camera.swapPrimary();
    await tester.pump();

    expect(rectOf(2), const Rect.fromLTRB(0, 0, 900, 1600));
  });
}
