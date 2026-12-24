import 'package:dual_cameras/dual_cameras.dart';
import 'package:flutter/material.dart';
import 'package:gal/gal.dart';
import 'package:permission_handler/permission_handler.dart';

void main() => runApp(const DemoApp());

class DemoApp extends StatelessWidget {
  const DemoApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'dual_cameras',
      theme: ThemeData.dark(useMaterial3: true),
      home: const DemoScreen(),
    );
  }
}

/// Opens both cameras, lets the inset be dragged, and saves clips and photos to
/// the gallery.
class DemoScreen extends StatefulWidget {
  const DemoScreen({super.key});

  @override
  State<DemoScreen> createState() => _DemoScreenState();
}

class _DemoScreenState extends State<DemoScreen> with WidgetsBindingObserver {
  static final Map<String, DualLayout> _layouts = {
    'Inset': DualLayout.pictureInPicture(insetScale: 0.32),
    'Circle': DualLayout.pictureInPicture(
      insetScale: 0.36,
      borderWidth: 0.006,
      circleInset: true,
    ),
    'Stacked': const DualLayout.splitVertical(),
    'Side by side': const DualLayout.splitHorizontal(),
  };

  DualCameraController? _camera;
  String _layoutName = _layouts.keys.first;
  bool _isTorchOn = false;
  String _status = 'Checking…';

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _checkSupport();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _camera?.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.paused) _close();
  }

  Future<void> _checkSupport() async {
    final CameraCapabilities capabilities =
        await DualCameraController.probeSupport();
    if (!mounted) return;
    setState(() {
      _status = capabilities.isSupported
          ? 'Both cameras can be open together'
          : 'Not supported: ${capabilities.reason?.name}';
    });
  }

  Future<void> _open() async {
    final statuses = await [Permission.camera, Permission.microphone].request();
    if (!mounted) return;
    if (statuses.values.any((status) => !status.isGranted)) {
      setState(() => _status = 'The camera or microphone is not allowed');
      return;
    }
    final camera = DualCameraController(layout: _layouts[_layoutName]);
    setState(() => _camera = camera);
    await _run('open', () => camera.initialize(reportStats: true));
    if (mounted && !camera.value.isInitialized) _close();
  }

  void _close() {
    final DualCameraController? camera = _camera;
    if (camera == null) return;
    setState(() {
      _camera = null;
      _isTorchOn = false;
    });
    camera.dispose();
  }

  Future<void> _run(String name, Future<void> Function() action) async {
    String status = '$name: done';
    try {
      await action();
    } catch (error) {
      status = '$name: $error';
    }
    if (mounted) setState(() => _status = status);
  }

  void _dragInset(DualCameraController camera, Offset delta, Size preview) {
    final DualLayout layout = camera.value.layout;
    camera.setLayout(
      layout.copyWith(
        secondaryRect: layout.secondaryRect.translate(
          delta.dx / preview.width,
          delta.dy / preview.height,
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final DualCameraController? camera = _camera;
    return Scaffold(
      appBar: AppBar(title: const Text('dual_cameras')),
      body: SafeArea(
        child: Column(
          children: [
            Expanded(
              child: camera == null
                  ? Center(
                      child: FilledButton(
                        onPressed: _open,
                        child: const Text('Open'),
                      ),
                    )
                  : _buildPreview(camera),
            ),
            Padding(
              padding: const EdgeInsets.all(12),
              child: Text(_status, textAlign: TextAlign.center),
            ),
            if (camera != null)
              ValueListenableBuilder<DualCameraValue>(
                valueListenable: camera,
                builder: (context, value, _) => value.isInitialized
                    ? _buildControls(camera, value)
                    : const SizedBox.shrink(),
              ),
          ],
        ),
      ),
    );
  }

  Widget _buildPreview(DualCameraController camera) {
    return Stack(
      children: [
        Center(
          child: AspectRatio(
            aspectRatio: DualLayout.pictureAspectRatio,
            child: LayoutBuilder(
              builder: (context, constraints) => GestureDetector(
                onPanUpdate: (details) =>
                    _dragInset(camera, details.delta, constraints.biggest),
                child: DualCameraPreview(
                  camera,
                  placeholder: const Center(child: CircularProgressIndicator()),
                ),
              ),
            ),
          ),
        ),
        Positioned(top: 8, left: 8, child: DualCameraStatsOverlay(camera)),
      ],
    );
  }

  Widget _buildControls(DualCameraController camera, DualCameraValue value) {
    final LensInfo primary = value[value.layout.primary]!;
    return Padding(
      padding: const EdgeInsets.fromLTRB(12, 0, 12, 12),
      child: Wrap(
        alignment: WrapAlignment.center,
        spacing: 8,
        children: [
          FilledButton(
            onPressed: () => value.isRecording
                ? _run('clip', () async {
                    await Gal.putVideo(await camera.stopRecording());
                  })
                : _run('record', camera.startRecording),
            child: Text(value.isRecording ? 'Stop' : 'Record'),
          ),
          FilledButton(
            onPressed: () => _run('photo', () async {
              await Gal.putImage(await camera.takePhoto());
            }),
            child: const Text('Photo'),
          ),
          FilledButton(
            onPressed: () => _run('swap', camera.swapPrimary),
            child: const Text('Swap'),
          ),
          FilledButton(
            onPressed: () => _run(
              'zoom',
              () => camera.setZoom(value.layout.primary, primary.maxZoom / 2),
            ),
            child: const Text('Zoom'),
          ),
          if (value.back!.hasTorch)
            FilledButton(
              onPressed: () => _run('torch', () async {
                await camera.setTorchEnabled(!_isTorchOn);
                _isTorchOn = !_isTorchOn;
              }),
              child: const Text('Torch'),
            ),
          FilledButton(onPressed: _close, child: const Text('Close')),
          for (final MapEntry(key: name, value: layout) in _layouts.entries)
            ChoiceChip(
              label: Text(name),
              selected: _layoutName == name,
              onSelected: (_) {
                setState(() => _layoutName = name);
                _run('layout', () => camera.setLayout(layout));
              },
            ),
        ],
      ),
    );
  }
}
