import AVFoundation
import Flutter
import UIKit

/// iOS implementation of dual_cameras: answers the calls from Dart and keeps the one
/// `DualCameraSession` that can be open.
public final class DualCamerasPlugin: NSObject, FlutterPlugin {
  private let registry: FlutterTextureRegistry
  private let flutterApi: DualCameraFlutterApi
  private let cameraQueue = DispatchQueue(label: "dual-camera-lenses", qos: .userInitiated)
  private var session: DualCameraSession?
  private var lastSessionId: Int64 = 0

  init(registry: FlutterTextureRegistry, flutterApi: DualCameraFlutterApi) {
    self.registry = registry
    self.flutterApi = flutterApi
    super.init()
    NotificationCenter.default.addObserver(
      self, selector: #selector(reportThermalLevel),
      name: ProcessInfo.thermalStateDidChangeNotification, object: nil)
  }

  public static func register(with registrar: FlutterPluginRegistrar) {
    let plugin = DualCamerasPlugin(
      registry: registrar.textures(),
      flutterApi: DualCameraFlutterApi(binaryMessenger: registrar.messenger()))
    DualCameraHostApiSetup.setUp(binaryMessenger: registrar.messenger(), api: plugin)
    registrar.publish(plugin)
  }

  public func detachFromEngine(for registrar: FlutterPluginRegistrar) {
    DualCameraHostApiSetup.setUp(binaryMessenger: registrar.messenger(), api: nil)
    closeSession()
  }

  /// Closes the session, unless it is another one than `id`, and calls `onClosed` then.
  private func closeSession(_ id: Int64? = nil, _ onClosed: @escaping () -> Void = {}) {
    guard let session = session, id == nil || session.id == id else { return onClosed() }
    self.session = nil
    session.close(onClosed)
  }

  private func withSession<T>(
    _ id: Int64, _ completion: (Result<T, Error>) -> Void, _ block: (DualCameraSession) -> Void
  ) {
    guard let session = session, session.id == id else {
      return completion(.failure(cameraError("The cameras are closed")))
    }
    block(session)
  }

  /// Tells Dart how hot the phone is, once the cameras open and on every change.
  @objc private func reportThermalLevel() {
    DispatchQueue.main.async {
      guard let session = self.session else { return }
      let level: ThermalLevel
      switch ProcessInfo.processInfo.thermalState {
      case .fair: level = .fair
      case .serious: level = .serious
      case .critical: level = .critical
      default: level = .nominal
      }
      self.flutterApi.onThermal(sessionId: session.id, level: level) { _ in }
    }
  }

  /// shortcut: only while the screen is upright, as the pictures are; support others when an app
  /// needs clips on their side.
  private var isUpright: Bool {
    UIApplication.shared.connectedScenes
      .compactMap { ($0 as? UIWindowScene)?.interfaceOrientation }
      .allSatisfy { $0 == .portrait || $0 == .unknown }
  }
}

extension DualCamerasPlugin: DualCameraHostApi {
  func probeSupport(completion: @escaping (Result<CameraCapabilities, Error>) -> Void) {
    if !isUpright {
      return completion(
        .success(CameraCapabilities(isSupported: false, reason: .unsupportedOrientation)))
    }
    // The first look at the cameras can take a moment.
    cameraQueue.async {
      let isSupported = LensCamera.findPair() != nil
      DispatchQueue.main.async {
        completion(
          .success(
            CameraCapabilities(
              isSupported: isSupported, reason: isSupported ? nil : .noConcurrentCamera)))
      }
    }
  }

  func initialize(
    config: SessionConfig, completion: @escaping (Result<SessionInfo, Error>) -> Void
  ) {
    closeSession()
    guard isUpright, let devices = LensCamera.findPair() else {
      return completion(.failure(cameraError("The phone cannot open both cameras")))
    }
    lastSessionId += 1
    let session = DualCameraSession(
      id: lastSessionId, config: config, devices: devices, cameraQueue: cameraQueue,
      registry: registry, listener: self)
    self.session = session
    session.open { [weak self] result in
      switch result {
      case .success:
        self?.reportThermalLevel()
        completion(result)
      case .failure:
        guard let self = self else { return completion(result) }
        self.closeSession(session.id) { completion(result) }
      }
    }
  }

  func setAwake(
    sessionId: Int64, lens: CameraLens, isAwake: Bool,
    completion: @escaping (Result<Void, Error>) -> Void
  ) {
    withSession(sessionId, completion) { $0.setAwake(lens, isAwake, completion) }
  }

  func setLayout(
    sessionId: Int64, layout: LayoutMessage, completion: @escaping (Result<Void, Error>) -> Void
  ) {
    withSession(sessionId, completion) {
      $0.setLayout(layout)
      completion(.success(()))
    }
  }

  func setZoom(
    sessionId: Int64, lens: CameraLens, zoom: Double,
    completion: @escaping (Result<Void, Error>) -> Void
  ) {
    withSession(sessionId, completion) {
      $0.change(lens, completion) { try $0.setZoom(zoom) }
    }
  }

  func setFocusPoint(
    sessionId: Int64, lens: CameraLens, x: Double, y: Double,
    completion: @escaping (Result<Void, Error>) -> Void
  ) {
    withSession(sessionId, completion) {
      $0.change(lens, completion) { try $0.setFocusPoint(CGPoint(x: x, y: y)) }
    }
  }

  func setTorchEnabled(
    sessionId: Int64, isEnabled: Bool, completion: @escaping (Result<Void, Error>) -> Void
  ) {
    withSession(sessionId, completion) {
      $0.change(.back, completion) { try $0.setTorchEnabled(isEnabled) }
    }
  }

  func takePhoto(
    sessionId: Int64, mirrorFront: Bool, completion: @escaping (Result<String, Error>) -> Void
  ) {
    withSession(sessionId, completion) { $0.takePhoto(mirrorFront: mirrorFront, completion) }
  }

  func startRecording(sessionId: Int64, completion: @escaping (Result<Void, Error>) -> Void) {
    withSession(sessionId, completion) { $0.startRecording(completion) }
  }

  func stopRecording(sessionId: Int64, completion: @escaping (Result<String, Error>) -> Void) {
    withSession(sessionId, completion) { $0.stopRecording(completion) }
  }

  func dispose(sessionId: Int64, completion: @escaping (Result<Void, Error>) -> Void) {
    closeSession(sessionId) { completion(.success(())) }
  }
}

extension DualCamerasPlugin: DualCameraSessionListener {
  func onError(sessionId: Int64, code: String, message: String) {
    flutterApi.onError(sessionId: sessionId, code: code, message: message) { _ in }
  }

  func onMaxDurationReached(sessionId: Int64) {
    flutterApi.onMaxDurationReached(sessionId: sessionId) { _ in }
  }

  func onStats(sessionId: Int64, _ stats: FrameStats) {
    flutterApi.onFrameStats(sessionId: sessionId, stats: stats) { _ in }
  }
}
