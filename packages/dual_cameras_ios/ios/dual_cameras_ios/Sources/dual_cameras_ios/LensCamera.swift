import AVFoundation

/// One of the two cameras: its settings, and where its pictures go. Used on the cameras' queue.
final class LensCamera {
  static let frameRate: Int32 = 30

  /// Fewer pictures a second keep a hot phone going.
  private static let hotFrameRate: Int32 = 20

  /// What a dozing camera goes on with. Fewer would make it wake later, as the picture on its way
  /// comes first.
  private static let dozingFrameRate: Int32 = 10

  /// How long the camera stays focused on a point.
  private static let focusHold = DispatchTimeInterval.seconds(5)

  private static let center = CGPoint(x: 0.5, y: 0.5)

  let output = AVCaptureVideoDataOutput()
  let texture = CameraTexture()
  let device: AVCaptureDevice
  private let queue: DispatchQueue
  private var connection: AVCaptureConnection?
  private var ports: [AVCaptureInput.Port] = []
  private var resetFocus: DispatchWorkItem?
  private var isAwake = true
  private var isHot = false

  /// Whether the camera turns off to sleep. The one the session started with only dozes: it slows
  /// down. Once it had stopped, an iPhone 13 lost every tenth picture of both cameras in a clip.
  private var turnsOff = false

  init(_ device: AVCaptureDevice, queue: DispatchQueue) {
    self.device = device
    self.queue = queue
  }

  /// The main camera on each side of the phone, if both can be open together.
  static func findPair() -> [CameraLens: AVCaptureDevice]? {
    guard AVCaptureMultiCamSession.isMultiCamSupported,
      let back = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
      let front = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .front)
    else { return nil }
    let pairs = AVCaptureDevice.DiscoverySession(
      deviceTypes: [.builtInWideAngleCamera], mediaType: .video, position: .unspecified
    ).supportedMultiCamDeviceSets
    guard pairs.contains(where: { $0.isSuperset(of: [back, front]) }) else { return nil }
    return [.back: back, .front: front]
  }

  /// Adds the camera to `session`, which is being configured. Its pictures come upright, and like
  /// a mirror if asked for, in the colors Flutter and the drawing read.
  func connect(to session: AVCaptureMultiCamSession, isMirrored: Bool) throws {
    let input = try AVCaptureDeviceInput(device: device)
    guard session.canAddInput(input), session.canAddOutput(output) else { throw Self.refused }
    session.addInputWithNoConnections(input)
    session.addOutputWithNoConnections(output)
    // Counts for what the phone can bear: the cameras could do more.
    input.videoMinFrameDurationOverride = CMTime(value: 1, timescale: Self.frameRate)
    output.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA]
    ports = input.ports(
      for: .video, sourceDeviceType: device.deviceType, sourceDevicePosition: device.position)
    let connection = AVCaptureConnection(inputPorts: ports, output: output)
    guard session.canAddConnection(connection) else { throw Self.refused }
    session.addConnection(connection)
    connection.videoOrientation = .portrait
    self.connection = connection
    setMirrored(isMirrored)
  }

  /// Keeps the camera off until it wakes for the first time. Only before the session runs.
  func startAsleep() {
    isAwake = false
    turnsOff = true
    ports.forEach { $0.isEnabled = false }
  }

  /// Wakes the camera with its settings as new, or puts it to sleep. Its pictures may still come
  /// then.
  func setAwake(_ isAwake: Bool) {
    self.isAwake = isAwake
    // Without an enabled port the camera itself stops, and with it what it needs of the phone.
    if turnsOff { ports.forEach { $0.isEnabled = isAwake } }
    try? configure(updateFrameRate)
    if isAwake { return }
    resetFocus?.cancel()
    try? focus(on: Self.center, mode: .continuousAutoFocus)
    try? configure {
      device.videoZoomFactor = 1
      if device.hasTorch { device.torchMode = .off }
    }
  }

  /// Leaves the camera alone, which another session may open next.
  func close() {
    resetFocus?.cancel()
  }

  func setMirrored(_ isMirrored: Bool) {
    connection?.automaticallyAdjustsVideoMirroring = false
    connection?.isVideoMirrored = isMirrored
  }

  /// Takes pictures of 16:9 with at least the pixels of `size`, but no more than needed. Returns
  /// false when the camera has none that work next to another camera.
  func useFormat(for size: CGSize) throws -> Bool {
    let formats = device.formats.filter { format in
      let pixels = format.formatDescription.dimensions
      return format.isMultiCamSupported
        && pixels.width * 9 == pixels.height * 16
        && pixels.height >= Int32(size.width)
        && Self.pixelFormats.contains(format.formatDescription.mediaSubType.rawValue)
        && format.videoSupportedFrameRateRanges.contains {
          $0.minFrameRate <= Double(Self.dozingFrameRate)
            && $0.maxFrameRate >= Double(Self.frameRate)
        }
    }
    // Binned ones leave out detail, so they only win when there is no other one of that size.
    let best = formats.min { a, b in
      let (aWidth, bWidth) = (
        a.formatDescription.dimensions.width, b.formatDescription.dimensions.width
      )
      return aWidth != bWidth ? aWidth < bWidth : !a.isVideoBinned && b.isVideoBinned
    }
    guard let best = best else { return false }
    try configure {
      device.activeFormat = best
      device.videoZoomFactor = 1
      updateFrameRate()
    }
    return true
  }

  func slowDown(_ isHot: Bool) {
    self.isHot = isHot
    try? configure(updateFrameRate)
  }

  func setZoom(_ zoom: Double) throws {
    try configure {
      device.videoZoomFactor = min(max(zoom, minZoom), maxZoom)
    }
  }

  var minZoom: Double { device.minAvailableVideoZoomFactor }

  var maxZoom: Double {
    min(device.maxAvailableVideoZoomFactor, device.activeFormat.videoMaxZoomFactor)
  }

  func setTorchEnabled(_ isEnabled: Bool) throws {
    guard device.hasTorch else { throw cameraError("The phone has no torch") }
    try configure { device.torchMode = isEnabled ? .on : .off }
  }

  /// Focuses on a point of the upright picture, given as fractions of its size, and sets the
  /// brightness by it. Goes back to the whole picture after a while.
  func setFocusPoint(_ point: CGPoint) throws {
    guard device.isFocusPointOfInterestSupported || device.isExposurePointOfInterestSupported
    else { throw cameraError("The lens cannot focus") }
    try focus(
      on: sensorPoint(of: point, isMirrored: connection?.isVideoMirrored ?? false),
      mode: .autoFocus)
    resetFocus?.cancel()
    let resetFocus = DispatchWorkItem { [weak self] in
      try? self?.focus(on: Self.center, mode: .continuousAutoFocus)
    }
    self.resetFocus = resetFocus
    queue.asyncAfter(deadline: .now() + Self.focusHold, execute: resetFocus)
  }

  private func focus(on sensorPoint: CGPoint, mode: AVCaptureDevice.FocusMode) throws {
    try configure {
      if device.isFocusPointOfInterestSupported && device.isFocusModeSupported(mode) {
        device.focusPointOfInterest = sensorPoint
        device.focusMode = mode
      }
      if device.isExposurePointOfInterestSupported
        && device.isExposureModeSupported(.continuousAutoExposure)
      {
        device.exposurePointOfInterest = sensorPoint
        device.exposureMode = .continuousAutoExposure
      }
    }
  }

  /// Only while the camera is locked for changes.
  private func updateFrameRate() {
    let awakeFrameRate = isHot ? Self.hotFrameRate : Self.frameRate
    let duration = CMTime(value: 1, timescale: isAwake ? awakeFrameRate : Self.dozingFrameRate)
    // The camera would also take fewer in a dim room.
    device.activeVideoMinFrameDuration = duration
    device.activeVideoMaxFrameDuration = duration
  }

  private func configure(_ change: () -> Void) throws {
    try device.lockForConfiguration()
    defer { device.unlockForConfiguration() }
    change()
  }

  /// Those without high dynamic range, whose colors a clip could not hold.
  private static let pixelFormats = [
    kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
    kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
  ]

  private static let refused = cameraError("The phone cannot open both cameras")
}

func cameraError(_ message: String) -> PigeonError {
  PigeonError(code: "camera_error", message: message, details: nil)
}
