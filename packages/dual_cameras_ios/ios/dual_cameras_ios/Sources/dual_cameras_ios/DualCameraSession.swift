import AVFoundation
import CoreImage
import Flutter

/// What happens on its own once the cameras are open. Called on the main queue.
protocol DualCameraSessionListener: AnyObject {
  func onError(sessionId: Int64, code: String, message: String)
  func onMaxDurationReached(sessionId: Int64)
  func onStats(sessionId: Int64, _ stats: FrameStats)
}

/// The front and the back camera, open at the same time. Used on the main queue, where the
/// callbacks are called too.
final class DualCameraSession: NSObject {
  private static let openTimeout = DispatchTimeInterval.seconds(5)

  let id: Int64
  private let config: SessionConfig
  private let registry: FlutterTextureRegistry
  private weak var listener: DualCameraSessionListener?

  /// The cameras take a while to open and close. All sessions share this queue to follow one
  /// another.
  private let cameraQueue: DispatchQueue

  /// Gets the pictures and the sound, and draws and records them.
  private let frameQueue = DispatchQueue(label: "dual-camera-frames", qos: .userInteractive)

  private let session = AVCaptureMultiCamSession()

  /// Apart from the cameras, so the pictures go on when a call takes the microphone.
  private let microphone = AVCaptureSession()
  private let cameras: [CameraLens: LensCamera]
  private let textureIds: [CameraLens: Int64]

  // Only used on the main queue.
  private var onOpened: ((Result<SessionInfo, Error>) -> Void)?
  private var isClosed = false
  private var isFrontMirrored: Bool
  private var notifications: [NSObjectProtocol] = []

  /// How hard the phone works, by the cameras' word. Followed as long as it is kept.
  private var pressures: [NSKeyValueObservation] = []

  // Only used on `frameQueue`.
  private var renderer: DualCameraRenderer?
  private var layout: LayoutMessage
  private var pictures: [CameraLens: CVPixelBuffer] = [:]
  private var recorder: DualCameraRecorder?
  private var pacer = FramePacer()
  private var meter = FrameMeter()
  private var awakeLenses: Set<CameraLens>

  /// The cameras that wake but have no picture yet, with what to call then.
  private var wakings:
    [CameraLens: (onDone: [(Result<Void, Error>) -> Void], timeout: DispatchWorkItem)] = [:]
  private var hasStarted = false

  init(
    id: Int64, config: SessionConfig, devices: [CameraLens: AVCaptureDevice],
    cameraQueue: DispatchQueue, registry: FlutterTextureRegistry,
    listener: DualCameraSessionListener
  ) {
    self.id = id
    self.config = config
    self.cameraQueue = cameraQueue
    self.registry = registry
    self.listener = listener
    layout = config.layout
    awakeLenses = config.isSecondaryAwake ? [.back, .front] : [config.layout.primary]
    isFrontMirrored = config.layout.mirrorFront
    let cameras = devices.mapValues { LensCamera($0, queue: cameraQueue) }
    self.cameras = cameras
    textureIds = cameras.mapValues { registry.register($0.texture) }
  }

  /// Opens both cameras and calls `onOpened` once those that are awake deliver pictures, or with
  /// what failed.
  func open(_ onOpened: @escaping (Result<SessionInfo, Error>) -> Void) {
    self.onOpened = onOpened
    observe()
    let size = config.resolution.size
    frameQueue.async {
      do {
        self.renderer = try DualCameraRenderer(size: size)
      } catch {
        self.onMain { self.fail("drawing_failed", error) }
      }
    }
    let isFrontMirrored = isFrontMirrored
    cameraQueue.async {
      // Counts from here, as the cameras of the session before may take a while to close.
      DispatchQueue.main.asyncAfter(deadline: .now() + Self.openTimeout) { [weak self] in
        self?.finishOpening(.failure(cameraError("The cameras did not start")))
      }
      do {
        try self.openCameras(isFrontMirrored: isFrontMirrored)
      } catch {
        return self.onMain { self.fail("camera_error", error) }
      }
      // Without it the cameras still show; recording then tells what is wrong.
      if self.config.recordAudio { try? self.openMicrophone() }
    }
  }

  private func openCameras(isFrontMirrored: Bool) throws {
    // Clips and Flutter hold the colors of ordinary video.
    session.automaticallyConfiguresCaptureDeviceForWideColor = false
    session.beginConfiguration()
    do {
      for (lens, camera) in cameras {
        try camera.connect(to: session, isMirrored: lens == .front && isFrontMirrored)
        camera.output.setSampleBufferDelegate(self, queue: frameQueue)
      }
      // Chosen for both, so the other one can wake at any time.
      try chooseFormats()
    } catch {
      session.commitConfiguration()
      throw error
    }
    if !config.isSecondaryAwake { cameras[config.layout.primary.other]?.startAsleep() }
    session.commitConfiguration()
    session.startRunning()
  }

  /// Takes the best pictures up to the asked for size that the phone can take with two cameras.
  private func chooseFormats() throws {
    let sizes = [config.resolution, .hd720, .sd480]
      .filter { $0.rawValue <= config.resolution.rawValue }
      .map(\.size)
    for size in sizes {
      let areFound = try cameras.values.allSatisfy { try $0.useFormat(for: size) }
      if areFound && session.hardwareCost <= 1 { return }
    }
    throw cameraError("The phone cannot open both cameras")
  }

  /// Turns the microphone on, unless it is. It stays on with the cameras, so a clip has sound from
  /// its first picture on.
  private func openMicrophone() throws {
    if !microphone.inputs.isEmpty { return }
    guard let device = AVCaptureDevice.default(for: .audio) else {
      throw cameraError("The phone has no microphone")
    }
    let input = try AVCaptureDeviceInput(device: device)
    let output = AVCaptureAudioDataOutput()
    output.setSampleBufferDelegate(self, queue: frameQueue)

    // Keeps what other plugins set up, which the capture session would not.
    microphone.automaticallyConfiguresApplicationAudioSession = false
    let audio = AVAudioSession.sharedInstance()
    if audio.category != .playAndRecord {
      try audio.setCategory(
        .playAndRecord,
        options: audio.categoryOptions.union(
          [.defaultToSpeaker, .allowBluetoothA2DP, .allowAirPlay]))
    }
    microphone.beginConfiguration()
    if microphone.canAddInput(input) { microphone.addInput(input) }
    if microphone.canAddOutput(output) { microphone.addOutput(output) }
    microphone.commitConfiguration()
    microphone.startRunning()
  }

  private func observe() {
    let center = NotificationCenter.default
    notifications = [
      center.addObserver(
        forName: .AVCaptureSessionRuntimeError, object: session, queue: .main
      ) { [weak self] notification in
        let error = notification.userInfo?[AVCaptureSessionErrorKey] as? Error
        self?.fail("camera_error", error ?? cameraError("The cameras stopped"))
      },
      center.addObserver(
        forName: .AVCaptureSessionWasInterrupted, object: session, queue: .main
      ) { [weak self] notification in
        let reason = (notification.userInfo?[AVCaptureSessionInterruptionReasonKey] as? Int)
          .flatMap(AVCaptureSession.InterruptionReason.init)
        // The cameras come back with the app.
        if reason == .videoDeviceNotAvailableInBackground { return }
        self?.fail(
          "camera_error", cameraError("The cameras were taken away: \(reason?.rawValue ?? 0)"))
      },
    ]
    pressures = cameras.values.map { camera in
      camera.device.observe(\.systemPressureState, options: .new) {
        [cameraQueue, weak camera] device, _ in
        let level = device.systemPressureState.level
        cameraQueue.async { camera?.slowDown(level == .serious || level == .critical) }
      }
    }
  }

  /// Wakes a camera or puts it to sleep, and calls `onDone` once it delivers pictures, or no
  /// longer does.
  func setAwake(
    _ lens: CameraLens, _ isAwake: Bool, _ onDone: @escaping (Result<Void, Error>) -> Void
  ) {
    frameQueue.async {
      if self.awakeLenses.contains(lens) == isAwake && self.wakings[lens] == nil {
        return self.onMain { onDone(.success(())) }
      }
      isAwake ? self.wake(lens, onDone) : self.putToSleep(lens, onDone)
    }
  }

  private func wake(_ lens: CameraLens, _ onDone: @escaping (Result<Void, Error>) -> Void) {
    if wakings[lens] != nil {
      wakings[lens]?.onDone.append(onDone)
      return
    }
    let timeout = DispatchWorkItem { [weak self] in
      self?.finishWaking(lens, .failure(cameraError("The camera did not start")))
      self?.putToSleep(lens) { _ in }
    }
    wakings[lens] = ([onDone], timeout)
    awakeLenses.insert(lens)
    cameraQueue.async { self.cameras[lens]?.setAwake(true) }
    frameQueue.asyncAfter(deadline: .now() + Self.openTimeout, execute: timeout)
  }

  private func putToSleep(_ lens: CameraLens, _ onDone: @escaping (Result<Void, Error>) -> Void) {
    finishWaking(lens, .failure(cameraError("The camera went back to sleep")))
    awakeLenses.remove(lens)
    // Its last picture must not show again when it wakes.
    pictures[lens] = nil
    // The clip goes on with the next picture of the other camera.
    pacer = FramePacer()
    cameraQueue.async {
      self.cameras[lens]?.setAwake(false)
      self.onMain { onDone(.success(())) }
    }
  }

  /// Tells who woke `lens` how it went.
  private func finishWaking(_ lens: CameraLens, _ result: Result<Void, Error>) {
    guard let (onDone, timeout) = wakings.removeValue(forKey: lens) else { return }
    timeout.cancel()
    onMain { onDone.forEach { $0(result) } }
  }

  func setLayout(_ layout: LayoutMessage) {
    if layout.mirrorFront != isFrontMirrored {
      isFrontMirrored = layout.mirrorFront
      cameraQueue.async { self.cameras[.front]?.setMirrored(layout.mirrorFront) }
    }
    frameQueue.async { self.layout = layout }
  }

  /// Changes a setting of `lens` with `change` and calls `onDone` then.
  func change(
    _ lens: CameraLens, _ onDone: @escaping (Result<Void, Error>) -> Void,
    _ change: @escaping (LensCamera) throws -> Void
  ) {
    cameraQueue.async {
      let result = Result { try change(self.cameras[lens]!) }
      self.onMain { onDone(result) }
    }
  }

  /// Saves the current picture and calls `onSaved` with the file's path.
  func takePhoto(mirrorFront: Bool, _ onSaved: @escaping (Result<String, Error>) -> Void) {
    frameQueue.async {
      let photo = Result {
        try self.drawPicture(turnsFrontAround: mirrorFront != self.layout.mirrorFront)
      }
      // Saving takes too long for the queue of the pictures.
      DispatchQueue.global(qos: .userInitiated).async {
        let path = Result { try Self.save(photo.get()) }
        self.onMain { onSaved(path) }
      }
    }
  }

  private static func save(_ photo: CVPixelBuffer) throws -> String {
    let file = temporaryFile(extension: "jpg")
    // The colors as the preview shows them.
    let colors = CGColorSpace(name: CGColorSpace.sRGB)!
    try CIContext().writeJPEGRepresentation(
      of: CIImage(cvPixelBuffer: photo, options: [.colorSpace: colors]),
      to: file,
      colorSpace: colors,
      options: [
        CIImageRepresentationOption(rawValue: kCGImageDestinationLossyCompressionQuality as String):
          0.95
      ])
    return file.path
  }

  func startRecording(_ onStarted: @escaping (Result<Void, Error>) -> Void) {
    // Starting an encoder takes too long for the queue of the pictures.
    cameraQueue.async {
      let recorder = Result {
        if self.config.recordAudio { try self.openMicrophone() }
        return try DualCameraRecorder(config: self.config)
      }
      self.frameQueue.async {
        let isStarted = recorder.flatMap { recorder -> Result<Void, Error> in
          if self.recorder != nil || self.renderer == nil {
            recorder.discard()
            return .failure(
              cameraError("A recording is already running, or the cameras are closed"))
          }
          self.recorder = recorder
          self.pacer = FramePacer()
          return .success(())
        }
        self.onMain { onStarted(isStarted) }
      }
    }
  }

  /// Ends the clip and calls `onSaved` with the file's path.
  func stopRecording(_ onSaved: @escaping (Result<String, Error>) -> Void) {
    frameQueue.async {
      guard let recorder = self.recorder else {
        return self.onMain { onSaved(.failure(cameraError("No recording is running"))) }
      }
      // A clip needs a picture, even one stopped before the cameras took the next.
      if recorder.isEmpty { self.record(at: CMClockGetTime(CMClockGetHostTimeClock())) }
      self.recorder = nil
      recorder.finish { file in self.onMain { onSaved(file.map(\.path)) } }
    }
  }

  /// Closes the cameras and calls `onClosed` once others can open them.
  func close(_ onClosed: @escaping () -> Void) {
    isClosed = true
    finishOpening(.failure(cameraError("The cameras were closed")))
    notifications.forEach(NotificationCenter.default.removeObserver)
    pressures = []
    textureIds.values.forEach(registry.unregisterTexture)
    cameraQueue.async {
      self.cameras.values.forEach { $0.close() }
      for session in [self.session, self.microphone] {
        session.stopRunning()
        // Other sessions get the cameras only once this one has let go of them.
        session.inputs.forEach(session.removeInput)
        session.outputs.forEach(session.removeOutput)
      }
      self.frameQueue.async {
        self.recorder?.discard()
        self.recorder = nil
        for lens in self.cameras.keys {
          self.finishWaking(lens, .failure(cameraError("The cameras were closed")))
        }
        self.pictures = [:]
        self.renderer = nil
        DispatchQueue.main.async(execute: onClosed)
      }
    }
  }

  /// Ends opening the cameras with `error`, or reports it once they are open.
  private func fail(_ code: String, _ error: Error) {
    if isClosed { return }
    if onOpened != nil { return finishOpening(.failure(error)) }
    let message = (error as? PigeonError)?.message ?? error.localizedDescription
    listener?.onError(sessionId: id, code: code, message: message)
  }

  private func finishOpening(_ result: Result<SessionInfo, Error>) {
    let onOpened = onOpened
    self.onOpened = nil
    onOpened?(result)
  }

  private func info(of lens: CameraLens) -> LensInfo {
    let camera = cameras[lens]!
    return LensInfo(
      textureId: textureIds[lens]!, minZoom: camera.minZoom, maxZoom: camera.maxZoom,
      hasTorch: camera.device.hasTorch)
  }

  private func onMain(_ block: @escaping () -> Void) {
    DispatchQueue.main.async(execute: block)
  }
}

extension DualCameraSession: AVCaptureVideoDataOutputSampleBufferDelegate,
  AVCaptureAudioDataOutputSampleBufferDelegate
{
  func captureOutput(
    _ output: AVCaptureOutput, didOutput sample: CMSampleBuffer,
    from connection: AVCaptureConnection
  ) {
    if output is AVCaptureAudioDataOutput {
      // Called `synchronizationClock` since iOS 15.4.
      if let clock = microphone.masterClock { recorder?.append(sound: sample, timedBy: clock) }
      return
    }
    guard let picture = CMSampleBufferGetImageBuffer(sample),
      let (lens, camera) = cameras.first(where: { $0.value.output === output }),
      awakeLenses.contains(lens)
    else { return }
    let start = CACurrentMediaTime()
    pictures[lens] = picture
    camera.texture.show(picture)
    onMain {
      if !self.isClosed { self.registry.textureFrameAvailable(self.textureIds[lens]!) }
    }
    if recorder != nil && pacer.isDue(lens, primary: layout.primary) {
      record(at: CMSampleBufferGetPresentationTimeStamp(sample))
    }
    if config.reportStats && lens == layout.primary {
      let now = CACurrentMediaTime()
      if let stats = meter.add(drawTime: now - start, now: now) {
        onMain { self.listener?.onStats(sessionId: self.id, stats) }
      }
    }
    finishWaking(lens, .success(()))
    if !hasStarted && pictures.count == awakeLenses.count {
      hasStarted = true
      onMain {
        self.finishOpening(
          .success(
            SessionInfo(id: self.id, back: self.info(of: .back), front: self.info(of: .front))))
      }
    }
  }

  /// Draws both pictures into the clip.
  private func record(at time: CMTime) {
    // A picture that cannot be drawn, as while the app leaves the screen, is only a gap.
    guard let recorder = recorder, let picture = try? drawPicture() else { return }
    switch recorder.append(picture, at: time) {
    case .recorded: break
    case .reachedMaxDuration:
      onMain { self.listener?.onMaxDurationReached(sessionId: self.id) }
    case .failed(let error):
      onMain { self.fail("recording_failed", error) }
    }
  }

  private func drawPicture(turnsFrontAround: Bool = false) throws -> CVPixelBuffer {
    guard let renderer = renderer, !pictures.isEmpty else {
      throw cameraError("The cameras are closed")
    }
    return try renderer.draw(layout, pictures, turnsFrontAround: turnsFrontAround)
  }
}
