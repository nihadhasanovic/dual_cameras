import CoreGraphics
import Foundation

extension DualResolution {
  /// The upright size of a picture in this resolution, in pixels.
  var size: CGSize {
    switch self {
    case .sd480: return CGSize(width: 480, height: 854)
    case .hd720: return CGSize(width: 720, height: 1280)
    case .hd1080: return CGSize(width: 1080, height: 1920)
    }
  }
}

extension CameraLens {
  var other: CameraLens { self == .back ? .front : .back }
}

extension RectMessage {
  /// The rectangle in a picture of `size`, in pixels.
  func scaled(to size: CGSize) -> CGRect {
    CGRect(
      x: left * size.width,
      y: top * size.height,
      width: (right - left) * size.width,
      height: (bottom - top) * size.height)
  }
}

/// The part of a picture that fills a frame, as fractions of the picture's width and height. Keeps
/// the picture's center. Aspect ratios are width / height.
func coverCrop(pictureAspectRatio: CGFloat, frameAspectRatio: CGFloat) -> CGSize {
  frameAspectRatio > pictureAspectRatio
    ? CGSize(width: 1, height: pictureAspectRatio / frameAspectRatio)
    : CGSize(width: frameAspectRatio / pictureAspectRatio, height: 1)
}

/// Where a point of the upright picture lies on the sensor, which is mounted sideways. Both are
/// fractions from the top left corner.
func sensorPoint(of point: CGPoint, isMirrored: Bool) -> CGPoint {
  CGPoint(x: point.y, y: isMirrored ? point.x : 1 - point.x)
}

/// Picks the camera whose pictures set the pace of a clip. It stays the same when the cameras swap,
/// as they do not take their pictures at the same time, and a change of pace shows as a hitch. Only
/// a camera that falls behind hands over to the other one.
struct FramePacer {
  private static let maxFramesBehind = 2

  private var pace: CameraLens?
  private var framesSincePace = 0

  /// Whether the clip gets a frame now that `lens` has delivered a picture.
  mutating func isDue(_ lens: CameraLens, primary: CameraLens) -> Bool {
    let pace = self.pace ?? primary
    self.pace = pace
    if lens != pace {
      framesSincePace += 1
      if framesSincePace < Self.maxFramesBehind { return false }
    }
    self.pace = lens
    framesSincePace = 0
    return true
  }
}

/// Sums up how drawing went, once a second.
struct FrameMeter {
  private var windowStart: TimeInterval?
  private var frameCount = 0
  private var drawTime: TimeInterval = 0

  /// Counts a frame that took `drawTime` seconds and was done at `now`. Returns the numbers when a
  /// second is over.
  mutating func add(drawTime: TimeInterval, now: TimeInterval) -> FrameStats? {
    guard let windowStart = windowStart else {
      self.windowStart = now
      return nil
    }
    frameCount += 1
    self.drawTime += drawTime
    let window = now - windowStart
    if window < 1 { return nil }
    let stats = FrameStats(
      fps: Double(frameCount) / window,
      drawMs: self.drawTime * 1000 / Double(frameCount))
    self = FrameMeter(windowStart: now)
    return stats
  }

  init(windowStart: TimeInterval? = nil) {
    self.windowStart = windowStart
  }
}
