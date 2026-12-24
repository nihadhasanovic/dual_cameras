import 'dart:ui';

import 'package:dual_cameras_platform_interface/dual_cameras_platform_interface.dart';
import 'package:flutter/foundation.dart';

/// The corner a picture-in-picture inset sits in.
enum InsetCorner { topLeft, topRight, bottomLeft, bottomRight }

/// Where the two cameras sit in the picture, the same in the preview, clips and
/// photos.
///
/// Rectangles are fractions of the picture's width and height from its top left
/// corner; other sizes are fractions of its width. Each camera is cropped to
/// fill its rectangle.
@immutable
class DualLayout {
  /// Puts [primary] in [primaryRect] and the other camera over it in
  /// [secondaryRect], wherever that is.
  const DualLayout({
    this.primary = CameraLens.back,
    this.primaryRect = wholePicture,
    required this.secondaryRect,
    this.cornerRadius = 0,
    this.borderWidth = 0,
    this.borderColor = const Color(0xFFFFFFFF),
    this.opacity = 1,
    this.mirrorFront = true,
  });

  /// [primary] fills the picture, the other camera sits in [insetCorner].
  ///
  /// [insetScale] is the inset's width. It has the shape of the picture, or is
  /// a circle with [circleInset].
  factory DualLayout.pictureInPicture({
    CameraLens primary = CameraLens.back,
    InsetCorner insetCorner = InsetCorner.bottomRight,
    double insetScale = 0.28,
    double cornerRadius = 0.03,
    double margin = 0.03,
    double borderWidth = 0,
    bool mirrorFront = true,
    bool circleInset = false,
  }) {
    assert(insetScale > 0 && insetScale <= 1, 'insetScale must be in (0, 1]');
    final double height =
        circleInset ? insetScale * pictureAspectRatio : insetScale;
    final double marginY = margin * pictureAspectRatio;
    final bool isLeft = insetCorner == InsetCorner.topLeft ||
        insetCorner == InsetCorner.bottomLeft;
    final bool isTop = insetCorner == InsetCorner.topLeft ||
        insetCorner == InsetCorner.topRight;
    return DualLayout(
      primary: primary,
      secondaryRect: Rect.fromLTWH(
        isLeft ? margin : 1 - margin - insetScale,
        isTop ? marginY : 1 - marginY - height,
        insetScale,
        height,
      ),
      cornerRadius: circleInset ? insetScale / 2 : cornerRadius,
      borderWidth: borderWidth,
      mirrorFront: mirrorFront,
    );
  }

  /// Two equal halves, [primary] on top.
  const DualLayout.splitVertical({
    this.primary = CameraLens.back,
    this.mirrorFront = true,
  })  : primaryRect = const Rect.fromLTRB(0, 0, 1, 0.5),
        secondaryRect = const Rect.fromLTRB(0, 0.5, 1, 1),
        cornerRadius = 0,
        borderWidth = 0,
        borderColor = const Color(0xFFFFFFFF),
        opacity = 1;

  /// Two equal halves side by side, [primary] on the left.
  const DualLayout.splitHorizontal({
    this.primary = CameraLens.back,
    this.mirrorFront = true,
  })  : primaryRect = const Rect.fromLTRB(0, 0, 0.5, 1),
        secondaryRect = const Rect.fromLTRB(0.5, 0, 1, 1),
        cornerRadius = 0,
        borderWidth = 0,
        borderColor = const Color(0xFFFFFFFF),
        opacity = 1;

  static const Rect wholePicture = Rect.fromLTRB(0, 0, 1, 1);

  /// Width / height of every preview, clip and photo.
  static const double pictureAspectRatio = 9 / 16;

  /// The camera drawn first, below the other one.
  final CameraLens primary;
  final Rect primaryRect;

  /// Where the other camera is. It may reach past the picture, e.g. while it
  /// slides in.
  final Rect secondaryRect;

  /// How round the corners of [secondaryRect] are; half its width makes a
  /// square one a circle.
  final double cornerRadius;

  /// The line just inside the edge of [secondaryRect].
  final double borderWidth;
  final Color borderColor;

  /// The opacity of the camera in [secondaryRect]; 0 hides it.
  final double opacity;

  /// Whether the front camera shows and records like a mirror.
  final bool mirrorFront;

  /// The camera that is not [primary].
  CameraLens get secondary =>
      primary == CameraLens.back ? CameraLens.front : CameraLens.back;

  DualLayout copyWith({
    CameraLens? primary,
    Rect? primaryRect,
    Rect? secondaryRect,
    double? cornerRadius,
    double? borderWidth,
    Color? borderColor,
    double? opacity,
    bool? mirrorFront,
  }) =>
      DualLayout(
        primary: primary ?? this.primary,
        primaryRect: primaryRect ?? this.primaryRect,
        secondaryRect: secondaryRect ?? this.secondaryRect,
        cornerRadius: cornerRadius ?? this.cornerRadius,
        borderWidth: borderWidth ?? this.borderWidth,
        borderColor: borderColor ?? this.borderColor,
        opacity: opacity ?? this.opacity,
        mirrorFront: mirrorFront ?? this.mirrorFront,
      );

  LayoutMessage toMessage() => LayoutMessage(
        primary: primary,
        primaryRect: _toRectMessage(primaryRect),
        secondaryRect: _toRectMessage(secondaryRect),
        cornerRadius: cornerRadius,
        borderWidth: borderWidth,
        borderColor: borderColor.toARGB32(),
        opacity: opacity,
        mirrorFront: mirrorFront,
      );

  static RectMessage _toRectMessage(Rect rect) => RectMessage(
        left: rect.left,
        top: rect.top,
        right: rect.right,
        bottom: rect.bottom,
      );

  @override
  bool operator ==(Object other) =>
      other is DualLayout &&
      other.primary == primary &&
      other.primaryRect == primaryRect &&
      other.secondaryRect == secondaryRect &&
      other.cornerRadius == cornerRadius &&
      other.borderWidth == borderWidth &&
      other.borderColor == borderColor &&
      other.opacity == opacity &&
      other.mirrorFront == mirrorFront;

  @override
  int get hashCode => Object.hash(
        primary,
        primaryRect,
        secondaryRect,
        cornerRadius,
        borderWidth,
        borderColor,
        opacity,
        mirrorFront,
      );
}
