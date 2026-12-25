import AVFoundation
import XCTest

@testable import dual_cameras_ios

final class LayoutTests: XCTestCase {
  func testCropFillsTheFrameAroundTheCenter() {
    XCTAssertEqual(
      coverCrop(pictureAspectRatio: 0.5, frameAspectRatio: 1), CGSize(width: 1, height: 0.5))
    XCTAssertEqual(
      coverCrop(pictureAspectRatio: 0.5, frameAspectRatio: 0.25), CGSize(width: 0.5, height: 1))
  }

  func testSensorPointFollowsTheSidewaysSensor() {
    let topLeft = CGPoint(x: 0.1, y: 0.2)
    XCTAssertEqual(sensorPoint(of: topLeft, isMirrored: false), CGPoint(x: 0.2, y: 0.9))
    XCTAssertEqual(sensorPoint(of: topLeft, isMirrored: true), CGPoint(x: 0.2, y: 0.1))
  }

  func testPaceStaysWithTheSameCameraWhenTheySwap() {
    var pacer = FramePacer()
    XCTAssertTrue(pacer.isDue(.back, primary: .back))
    for _ in 0..<5 {
      XCTAssertFalse(pacer.isDue(.front, primary: .front))
      XCTAssertTrue(pacer.isDue(.back, primary: .front))
    }
  }

  func testPaceMovesOnWhenItsCameraFallsBehind() {
    var pacer = FramePacer()
    XCTAssertTrue(pacer.isDue(.back, primary: .back))
    XCTAssertFalse(pacer.isDue(.front, primary: .back))
    XCTAssertTrue(pacer.isDue(.front, primary: .back))
    XCTAssertTrue(pacer.isDue(.front, primary: .back))
    XCTAssertFalse(pacer.isDue(.back, primary: .back))
  }

  func testMeterSumsUpASecond() throws {
    var meter = FrameMeter()
    XCTAssertNil(meter.add(drawTime: 0.002, now: 10))
    for frame in 1..<4 {
      XCTAssertNil(meter.add(drawTime: 0.002, now: 10 + Double(frame) * 0.25))
    }
    let stats = try XCTUnwrap(meter.add(drawTime: 0.006, now: 11))
    XCTAssertEqual(stats.fps, 4, accuracy: 0.001)
    XCTAssertEqual(stats.drawMs, 3, accuracy: 0.001)
    XCTAssertNil(meter.add(drawTime: 0.002, now: 11.25))
  }
}

final class DrawingTests: XCTestCase {
  private let size = DualResolution.hd720.size

  func testDrawsTheBubbleOverTheFullPicture() throws {
    let drawn = try draw(
      layout(corner: 0.1, border: 0.02), back: { _, _ in .green }, front: { _, _ in .red })
    XCTAssertEqual(drawn.color(0.1, 0.1), .green)
    XCTAssertEqual(drawn.color(0.75, 0.75), .red)
    // The bubble reaches from 0.5 to 1 in both ways. Its corner is round, its edge has a line.
    XCTAssertEqual(drawn.color(0.505, 0.503), .green)
    XCTAssertEqual(drawn.color(0.51, 0.75), .white)
  }

  func testSwapsHidesAndFades() throws {
    var layout = self.layout()
    layout.primary = .front
    var drawn = try draw(layout, back: { _, _ in .green }, front: { _, _ in .red })
    XCTAssertEqual(drawn.color(0.1, 0.1), .red)
    XCTAssertEqual(drawn.color(0.75, 0.75), .green)

    layout.opacity = 0
    drawn = try draw(layout, back: { _, _ in .green }, front: { _, _ in .red })
    XCTAssertEqual(drawn.color(0.75, 0.75), .red)

    layout.opacity = 0.5
    drawn = try draw(layout, back: { _, _ in .green }, front: { _, _ in .red })
    XCTAssertEqual(drawn.color(0.75, 0.75), Color(red: 128, green: 128, blue: 0))
  }

  func testTurnsOnlyTheFrontPictureAround() throws {
    var layout = self.layout()
    layout.opacity = 0
    let half: (Double, Double) -> Color = { x, _ in x < 0.5 ? .red : .blue }
    for (lens, left) in [(CameraLens.front, Color.blue), (.back, .red)] {
      layout.primary = lens
      let drawn = try DualCameraRenderer(size: size).draw(
        layout, [.back: picture(half), .front: picture(half)], turnsFrontAround: true)
      XCTAssertEqual(drawn.color(0.1, 0.5), left)
    }
  }

  func testKeepsPicturesUprightAndCutsThemAroundTheirCenter() throws {
    var layout = self.layout()
    // A square: of the front picture, it shows the middle of its height.
    layout.secondaryRect = RectMessage(left: 0, top: 0, right: 0.5, bottom: 0.5 * 9 / 16)
    let drawn = try draw(
      layout,
      back: { x, y in y < 0.5 ? (x < 0.5 ? .red : .green) : (x < 0.5 ? .blue : .white) },
      front: { _, y in y < 0.2 || y > 0.8 ? .red : .blue })
    XCTAssertEqual(drawn.color(0.9, 0.1), .green)
    XCTAssertEqual(drawn.color(0.1, 0.9), .blue)
    XCTAssertEqual(drawn.color(0.9, 0.9), .white)
    XCTAssertEqual(drawn.color(0.25, 0.01), .blue)
    XCTAssertEqual(drawn.color(0.25, 0.27), .blue)
  }

  func testRecordsWhatIsDrawn() async throws {
    let recorder = try DualCameraRecorder(config: config())
    XCTAssertTrue(recorder.isEmpty)
    let picture = try draw(layout(), back: { _, _ in .green }, front: { _, _ in .red })
    for frame in 0..<30 {
      let time = CMTime(value: 1000 + Int64(frame), timescale: 30)
      guard case .recorded = recorder.append(picture, at: time) else { return XCTFail() }
      // One that comes too early is left out.
      guard case .recorded = recorder.append(picture, at: time) else { return XCTFail() }
      try await Task.sleep(nanoseconds: 10_000_000)
    }
    let file = try await finish(recorder).get()
    let clip = AVURLAsset(url: file)
    let video = try XCTUnwrap(clip.tracks(withMediaType: .video).first)
    XCTAssertEqual(video.naturalSize, size)
    XCTAssertEqual(clip.duration.seconds, 1, accuracy: 0.05)
    XCTAssertEqual(video.nominalFrameRate, 30, accuracy: 1)
    try FileManager.default.removeItem(at: file)
  }

  func testEndsAtTheLongestDuration() async throws {
    let recorder = try DualCameraRecorder(config: config(maxDurationMs: 500))
    let picture = try draw(layout(), back: { _, _ in .green }, front: { _, _ in .red })
    var endedAt: Int?
    for frame in 0..<30 {
      let time = CMTime(value: Int64(frame), timescale: 30)
      if case .reachedMaxDuration = recorder.append(picture, at: time) {
        XCTAssertNil(endedAt)
        endedAt = frame
      }
      try await Task.sleep(nanoseconds: 10_000_000)
    }
    XCTAssertEqual(endedAt, 15)
    let file = try await finish(recorder).get()
    XCTAssertEqual(AVURLAsset(url: file).duration.seconds, 0.53, accuracy: 0.05)
    try FileManager.default.removeItem(at: file)
  }

  func testAClipWithoutPicturesIsNothing() async throws {
    let recorder = try DualCameraRecorder(config: config())
    guard case .failure(let error) = await finish(recorder) else { return XCTFail() }
    XCTAssertEqual((error as? PigeonError)?.code, "nothing_recorded")
  }

  func testSoundMovesToTheClockOfThePictures() throws {
    let host = CMClockGetHostTimeClock()
    let microphone = try CMTimebase(sourceClock: host)
    // Runs five seconds ahead of the phone's own clock.
    let now = CMClockGetTime(host)
    let ahead = CMTime(value: 5, timescale: 1)
    CMTimebaseSetRateAndAnchorTime(
      microphone, rate: 1, anchorTime: now + ahead, immediateSourceTime: now)

    let sound = try sound(at: now + ahead)
    let moved = try sound.timedLikePictures(from: microphone)
    XCTAssertEqual(moved.presentationTimeStamp.seconds, now.seconds, accuracy: 0.0001)
    XCTAssertEqual(moved.duration.seconds, sound.duration.seconds, accuracy: 0.0001)
    XCTAssertEqual(moved.numSamples, sound.numSamples)
  }

  /// Silence as the microphone would deliver it.
  private func sound(at time: CMTime) throws -> CMSampleBuffer {
    let count = 1024
    let data = try CMBlockBuffer(length: count * 2)
    try data.fillDataBytes(with: 0)
    let format = try CMAudioFormatDescription(
      audioStreamBasicDescription: AudioStreamBasicDescription(
        mSampleRate: 48_000, mFormatID: kAudioFormatLinearPCM,
        mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked,
        mBytesPerPacket: 2, mFramesPerPacket: 1, mBytesPerFrame: 2, mChannelsPerFrame: 1,
        mBitsPerChannel: 16, mReserved: 0))
    return try CMSampleBuffer(
      dataBuffer: data, formatDescription: format, numSamples: count,
      sampleTimings: [
        CMSampleTimingInfo(
          duration: CMTime(value: 1, timescale: 48_000), presentationTimeStamp: time,
          decodeTimeStamp: .invalid)
      ],
      sampleSizes: [2])
  }

  private func finish(_ recorder: DualCameraRecorder) async -> Result<URL, Error> {
    await withCheckedContinuation { done in recorder.finish { done.resume(returning: $0) } }
  }

  private func config(maxDurationMs: Int64 = 0) -> SessionConfig {
    SessionConfig(
      layout: layout(), isSecondaryAwake: true, resolution: .hd720, codec: .h264, recordAudio: false,
      maxDurationMs: maxDurationMs, reportStats: false)
  }

  private func layout(corner: Double = 0, border: Double = 0) -> LayoutMessage {
    LayoutMessage(
      primary: .back,
      primaryRect: RectMessage(left: 0, top: 0, right: 1, bottom: 1),
      secondaryRect: RectMessage(left: 0.5, top: 0.5, right: 1, bottom: 1),
      cornerRadius: corner, borderWidth: border, borderColor: 0xffff_ffff, opacity: 1,
      mirrorFront: true)
  }

  private func draw(
    _ layout: LayoutMessage, back: (Double, Double) -> Color, front: (Double, Double) -> Color
  ) throws -> CVPixelBuffer {
    try DualCameraRenderer(size: size).draw(
      layout, [.back: picture(back), .front: picture(front)])
  }

  /// What a camera would deliver, with the color of each point.
  private func picture(_ color: (Double, Double) -> Color) -> CVPixelBuffer {
    var picture: CVPixelBuffer!
    let (width, height) = (90, 160)
    CVPixelBufferCreate(
      nil, width, height, kCVPixelFormatType_32BGRA,
      [
        kCVPixelBufferMetalCompatibilityKey: true,
        kCVPixelBufferIOSurfacePropertiesKey: [CFString: Any](),
      ] as CFDictionary, &picture)
    picture.withPixels { pixels, bytesPerRow in
      for y in 0..<height {
        for x in 0..<width {
          let color = color((Double(x) + 0.5) / Double(width), (Double(y) + 0.5) / Double(height))
          let pixel = pixels + y * bytesPerRow + x * 4
          (pixel[0], pixel[1], pixel[2], pixel[3]) = (color.blue, color.green, color.red, 255)
        }
      }
    }
    return picture
  }
}

private struct Color: Equatable {
  var red: UInt8
  var green: UInt8
  var blue: UInt8

  static let red = Color(red: 255, green: 0, blue: 0)
  static let green = Color(red: 0, green: 255, blue: 0)
  static let blue = Color(red: 0, green: 0, blue: 255)
  static let white = Color(red: 255, green: 255, blue: 255)
}

extension CVPixelBuffer {
  fileprivate func withPixels(_ block: (UnsafeMutablePointer<UInt8>, Int) -> Void) {
    CVPixelBufferLockBaseAddress(self, [])
    defer { CVPixelBufferUnlockBaseAddress(self, []) }
    block(
      CVPixelBufferGetBaseAddress(self)!.assumingMemoryBound(to: UInt8.self),
      CVPixelBufferGetBytesPerRow(self))
  }

  /// The color at a point given as fractions of the size.
  fileprivate func color(_ x: Double, _ y: Double) -> Color {
    var color: Color!
    withPixels { pixels, bytesPerRow in
      let row = Int(y * Double(CVPixelBufferGetHeight(self)))
      let column = Int(x * Double(CVPixelBufferGetWidth(self)))
      let pixel = pixels + row * bytesPerRow + column * 4
      color = Color(red: pixel[2], green: pixel[1], blue: pixel[0])
    }
    return color
  }
}
