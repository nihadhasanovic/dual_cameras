import AVFoundation

/// Records drawn pictures and the microphone's sound into a clip. Used on one queue at a time.
final class DualCameraRecorder {
  /// What a new picture led to, besides being recorded.
  enum Outcome {
    case recorded
    case reachedMaxDuration
    case failed(Error)
  }

  private static let frameRate: Int32 = 30

  /// The least bits for a good picture.
  private static let bitsPerPixel: [AVVideoCodecType: Double] = [.h264: 0.2, .hevc: 0.13]

  private let writer: AVAssetWriter
  private let pictures: AVAssetWriterInputPixelBufferAdaptor
  private let sound: AVAssetWriterInput?
  private let maxDuration: CMTime?
  private var firstPictureTime: CMTime?
  private var lastPictureTime = CMTime.zero

  /// Whether the clip takes no more pictures. It still has to be finished.
  private var isOver = false

  var isEmpty: Bool { firstPictureTime == nil }

  /// Gets everything ready to record. Takes a moment, as the phone starts its video encoder.
  init(config: SessionConfig) throws {
    let file = temporaryFile(extension: "mp4")
    let writer = try AVAssetWriter(outputURL: file, fileType: .mp4)
    let size = config.resolution.size
    let video = AVAssetWriterInput(
      mediaType: .video,
      outputSettings: Self.videoSettings(config.codec == .hevc ? .hevc : .h264, size: size))
    video.expectsMediaDataInRealTime = true
    pictures = AVAssetWriterInputPixelBufferAdaptor(
      assetWriterInput: video, sourcePixelBufferAttributes: nil)
    writer.add(video)

    if config.recordAudio {
      let sound = AVAssetWriterInput(
        mediaType: .audio,
        outputSettings: [
          AVFormatIDKey: kAudioFormatMPEG4AAC,
          AVSampleRateKey: 48_000,
          AVNumberOfChannelsKey: 1,
          AVEncoderBitRateKey: 128_000,
        ])
      sound.expectsMediaDataInRealTime = true
      writer.add(sound)
      self.sound = sound
    } else {
      sound = nil
    }
    maxDuration =
      config.maxDurationMs > 0 ? CMTime(value: config.maxDurationMs, timescale: 1000) : nil
    self.writer = writer
    if !writer.startWriting() { throw writer.error ?? Self.nothingRecorded }
  }

  /// Adds a picture taken at `time`. One that comes too soon after the last is left out, and so is
  /// one the encoder has no room for.
  func append(_ picture: CVPixelBuffer, at time: CMTime) -> Outcome {
    if isOver { return .recorded }
    if isEmpty {
      writer.startSession(atSourceTime: time)
    } else if time <= lastPictureTime {
      return .recorded
    }
    if pictures.assetWriterInput.isReadyForMoreMediaData {
      if !pictures.append(picture, withPresentationTime: time) {
        isOver = true
        return .failed(writer.error ?? Self.nothingRecorded)
      }
      lastPictureTime = time
      firstPictureTime = firstPictureTime ?? time
    }
    if let start = firstPictureTime, let maxDuration = maxDuration, time - start >= maxDuration {
      isOver = true
      return .reachedMaxDuration
    }
    return .recorded
  }

  /// Adds sound, timed by `clock`. What comes before the first picture is not part of the clip.
  func append(sound buffer: CMSampleBuffer, timedBy clock: CMClockOrTimebase) {
    guard !isOver, !isEmpty, let sound = sound, sound.isReadyForMoreMediaData,
      let buffer = try? buffer.timedLikePictures(from: clock)
    else { return }
    sound.append(buffer)
  }

  /// Ends the clip. Returns its file, or fails when there is nothing to save.
  func finish(_ onFinished: @escaping (Result<URL, Error>) -> Void) {
    guard !isEmpty, writer.status == .writing else {
      discard()
      return onFinished(.failure(Self.nothingRecorded))
    }
    pictures.assetWriterInput.markAsFinished()
    sound?.markAsFinished()
    // The last picture stays as long as any other.
    writer.endSession(
      atSourceTime: lastPictureTime + CMTime(value: 1, timescale: Self.frameRate))
    writer.finishWriting { [writer] in
      if writer.status == .completed { return onFinished(.success(writer.outputURL)) }
      try? FileManager.default.removeItem(at: writer.outputURL)
      onFinished(.failure(Self.nothingRecorded))
    }
  }

  /// Ends the clip without keeping it.
  func discard() {
    isOver = true
    if writer.status == .writing { writer.cancelWriting() }
    try? FileManager.default.removeItem(at: writer.outputURL)
  }

  private static func videoSettings(_ codec: AVVideoCodecType, size: CGSize) -> [String: Any] {
    [
      AVVideoCodecKey: codec,
      AVVideoWidthKey: size.width,
      AVVideoHeightKey: size.height,
      AVVideoCompressionPropertiesKey: [
        AVVideoAverageBitRateKey:
          size.width * size.height * Double(frameRate) * bitsPerPixel[codec]!,
        AVVideoExpectedSourceFrameRateKey: frameRate,
      ],
      AVVideoColorPropertiesKey: [
        AVVideoColorPrimariesKey: AVVideoColorPrimaries_ITU_R_709_2,
        AVVideoTransferFunctionKey: AVVideoTransferFunction_ITU_R_709_2,
        AVVideoYCbCrMatrixKey: AVVideoYCbCrMatrix_ITU_R_709_2,
      ],
    ]
  }

  private static let nothingRecorded = PigeonError(
    code: "nothing_recorded", message: "The clip has no pictures", details: nil)
}

extension CMSampleBuffer {
  /// The same sound on the clock of the pictures, the phone's own. The microphone's, `clock`, slowly
  /// drifts away from it, by about a millisecond a minute as long as the app runs.
  func timedLikePictures(from clock: CMClockOrTimebase) throws -> CMSampleBuffer {
    let timings = try sampleTimingInfos().map { timing in
      var timing = timing
      timing.presentationTimeStamp = CMSyncConvertTime(
        timing.presentationTimeStamp, from: clock, to: CMClockGetHostTimeClock())
      return timing
    }
    return try CMSampleBuffer(copying: self, withNewTiming: timings)
  }
}

/// A new file for a clip or a photo. The app has to move it to keep it.
func temporaryFile(extension fileExtension: String) -> URL {
  FileManager.default.temporaryDirectory
    .appendingPathComponent("dual_camera_\(UUID().uuidString)")
    .appendingPathExtension(fileExtension)
}
