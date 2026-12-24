import 'package:dual_cameras_platform_interface/dual_cameras_platform_interface.dart';
import 'package:flutter/widgets.dart';

import 'dual_camera_controller.dart';
import 'dual_layout.dart';

/// Shows both cameras of [controller] laid out as its [DualLayout] says, which
/// is what clips and photos show too.
///
/// Each camera is a Flutter texture of its own ([LensInfo.textureId]), so an
/// app can also build its own preview from them.
class DualCameraPreview extends StatelessWidget {
  const DualCameraPreview(this.controller, {super.key, this.placeholder});

  final DualCameraController controller;

  /// Shown until the cameras deliver pictures.
  final Widget? placeholder;

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<DualCameraValue>(
      valueListenable: controller,
      builder: (context, value, _) {
        if (!value.isInitialized) return placeholder ?? const SizedBox.shrink();
        final DualLayout layout = value.layout;
        return Center(
          child: AspectRatio(
            aspectRatio: DualLayout.pictureAspectRatio,
            child: ClipRect(
              child: LayoutBuilder(
                builder: (context, constraints) {
                  final Size size = constraints.biggest;
                  return Stack(
                    clipBehavior: Clip.none,
                    children: [
                      const Positioned.fill(
                        child: ColoredBox(color: Color(0xFF000000)),
                      ),
                      Positioned.fromRect(
                        rect: _scale(layout.primaryRect, size),
                        child: _LensPicture(value[layout.primary]!),
                      ),
                      Positioned.fromRect(
                        rect: _scale(layout.secondaryRect, size),
                        child: _buildSecondary(
                          layout,
                          pictureWidth: size.width,
                          child: _LensPicture(value[layout.secondary]!),
                        ),
                      ),
                    ],
                  );
                },
              ),
            ),
          ),
        );
      },
    );
  }

  Widget _buildSecondary(
    DualLayout layout, {
    required double pictureWidth,
    required Widget child,
  }) {
    final BorderRadius radius =
        BorderRadius.circular(layout.cornerRadius * pictureWidth);
    return Opacity(
      opacity: layout.opacity,
      child: DecoratedBox(
        position: DecorationPosition.foreground,
        decoration: BoxDecoration(
          borderRadius: radius,
          border: layout.borderWidth == 0
              ? null
              : Border.all(
                  color: layout.borderColor,
                  width: layout.borderWidth * pictureWidth,
                ),
        ),
        child: ClipRRect(borderRadius: radius, child: child),
      ),
    );
  }

  static Rect _scale(Rect rect, Size size) => Rect.fromLTRB(
        rect.left * size.width,
        rect.top * size.height,
        rect.right * size.width,
        rect.bottom * size.height,
      );
}

/// A camera's picture, cropped to fill the space it gets.
class _LensPicture extends StatelessWidget {
  const _LensPicture(this.lens);

  final LensInfo lens;

  @override
  Widget build(BuildContext context) {
    return FittedBox(
      fit: BoxFit.cover,
      clipBehavior: Clip.hardEdge,
      child: SizedBox(
        width: 9,
        height: 16,
        child: Texture(textureId: lens.textureId),
      ),
    );
  }
}
