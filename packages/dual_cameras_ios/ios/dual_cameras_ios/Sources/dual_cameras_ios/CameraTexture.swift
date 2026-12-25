import CoreVideo
import Flutter

/// Hands the latest picture of one camera to Flutter, as it came from the camera.
final class CameraTexture: NSObject, FlutterTexture {
  private let lock = NSLock()
  private var picture: CVPixelBuffer?

  func show(_ picture: CVPixelBuffer) {
    lock.lock()
    defer { lock.unlock() }
    self.picture = picture
  }

  /// Flutter keeps the picture it took last, so each one is handed over once and the camera soon
  /// gets its memory back.
  func copyPixelBuffer() -> Unmanaged<CVPixelBuffer>? {
    lock.lock()
    defer { lock.unlock() }
    guard let picture = picture else { return nil }
    self.picture = nil
    return Unmanaged.passRetained(picture)
  }
}
