import 'dart:ui';

import 'package:dual_cameras/dual_cameras.dart';
import 'package:flutter_test/flutter_test.dart';

/// [rect] in pixels of a 1080x1920 picture.
Rect _inPixels(Rect rect) => Rect.fromLTRB(
      rect.left * 1080,
      rect.top * 1920,
      rect.right * 1080,
      rect.bottom * 1920,
    );

void main() {
  test('a circle inset is as high as it is wide, with even margins', () {
    final layout = DualLayout.pictureInPicture(
      insetCorner: InsetCorner.topRight,
      insetScale: 0.3,
      margin: 0.05,
      circleInset: true,
    );
    final Rect inset = _inPixels(layout.secondaryRect);

    expect(inset.width, closeTo(324, 0.01));
    expect(inset.height, closeTo(324, 0.01));
    expect(1080 - inset.right, closeTo(54, 0.01));
    expect(inset.top, closeTo(54, 0.01));
    expect(layout.cornerRadius, 0.15);
  });

  test('an inset keeps the shape of the picture', () {
    final Rect inset = _inPixels(
      DualLayout.pictureInPicture(insetScale: 0.25).secondaryRect,
    );

    expect(inset.width / inset.height, closeTo(9 / 16, 0.0001));
    expect(1080 - inset.right, closeTo(1920 - inset.bottom, 0.01));
  });

  test('split layouts share the picture', () {
    for (final layout in const [
      DualLayout.splitVertical(),
      DualLayout.splitHorizontal(),
    ]) {
      expect(layout.primaryRect.overlaps(layout.secondaryRect), isFalse);
      expect(
        layout.primaryRect.expandToInclude(layout.secondaryRect),
        DualLayout.wholePicture,
      );
    }
  });
}
