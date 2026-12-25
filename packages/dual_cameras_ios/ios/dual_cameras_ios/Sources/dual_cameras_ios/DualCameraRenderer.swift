import CoreVideo
import Metal
import simd

/// Draws the pictures of two cameras together as a layout says, for clips and photos. Used on one
/// queue at a time.
final class DualCameraRenderer {
  private let size: CGSize
  private let commands: MTLCommandQueue
  private let pipeline: MTLRenderPipelineState
  private let textures: CVMetalTextureCache
  private let pool: CVPixelBufferPool

  /// `size` is that of the drawn picture, in pixels.
  init(size: CGSize) throws {
    guard let device = MTLCreateSystemDefaultDevice(), let commands = device.makeCommandQueue()
    else { throw Self.failure("The phone cannot draw") }
    let library = try device.makeLibrary(source: shaders, options: nil)
    let descriptor = MTLRenderPipelineDescriptor()
    descriptor.vertexFunction = library.makeFunction(name: "placeCorner")
    descriptor.fragmentFunction = library.makeFunction(name: "drawPicture")
    // The shader's colors come multiplied by their opacity.
    let target = descriptor.colorAttachments[0]!
    target.pixelFormat = .bgra8Unorm
    target.isBlendingEnabled = true
    target.sourceRGBBlendFactor = .one
    target.sourceAlphaBlendFactor = .one
    target.destinationRGBBlendFactor = .oneMinusSourceAlpha
    target.destinationAlphaBlendFactor = .oneMinusSourceAlpha

    var textures: CVMetalTextureCache?
    CVMetalTextureCacheCreate(nil, nil, device, nil, &textures)
    var pool: CVPixelBufferPool?
    let attributes: [CFString: Any] = [
      kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
      kCVPixelBufferWidthKey: size.width,
      kCVPixelBufferHeightKey: size.height,
      kCVPixelBufferMetalCompatibilityKey: true,
      kCVPixelBufferIOSurfacePropertiesKey: [CFString: Any](),
    ]
    CVPixelBufferPoolCreate(nil, nil, attributes as CFDictionary, &pool)
    guard let textures = textures, let pool = pool else {
      throw Self.failure("The phone has no memory to draw")
    }

    self.size = size
    self.commands = commands
    self.pipeline = try device.makeRenderPipelineState(descriptor: descriptor)
    self.textures = textures
    self.pool = pool
  }

  /// Returns a new picture with both cameras in it. Waits until it is drawn, which takes a few
  /// milliseconds, as the video encoder would not. The front camera's picture comes as mirrored as
  /// the layout says, or the other way around with `turnsFrontAround`.
  func draw(
    _ layout: LayoutMessage, _ pictures: [CameraLens: CVPixelBuffer], turnsFrontAround: Bool = false
  ) throws -> CVPixelBuffer {
    var output: CVPixelBuffer?
    CVPixelBufferPoolCreatePixelBuffer(nil, pool, &output)
    guard let output = output, let target = texture(of: output),
      let buffer = commands.makeCommandBuffer()
    else { throw Self.failure("The phone has no memory to draw") }

    let pass = MTLRenderPassDescriptor()
    pass.colorAttachments[0].texture = CVMetalTextureGetTexture(target)
    pass.colorAttachments[0].loadAction = .clear
    pass.colorAttachments[0].clearColor = MTLClearColor(red: 0, green: 0, blue: 0, alpha: 1)
    pass.colorAttachments[0].storeAction = .store
    guard let encoder = buffer.makeRenderCommandEncoder(descriptor: pass) else {
      throw Self.failure("The phone cannot draw")
    }
    encoder.setRenderPipelineState(pipeline)

    // They have to outlive the drawing.
    var inputs: [CVMetalTexture] = []
    func draw(_ lens: CameraLens, _ quad: Quad) {
      guard let picture = pictures[lens], quad.frame.z > 0, quad.frame.w > 0,
        let input = texture(of: picture)
      else { return }
      inputs.append(input)
      var quad = quad
      if turnsFrontAround && lens == .front { quad.crop.x.negate() }
      encoder.setVertexBytes(&quad, length: MemoryLayout<Quad>.stride, index: 0)
      encoder.setFragmentBytes(&quad, length: MemoryLayout<Quad>.stride, index: 0)
      encoder.setFragmentTexture(CVMetalTextureGetTexture(input), index: 0)
      encoder.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4)
    }
    draw(layout.primary, Quad(frame: layout.primaryRect, picture: size))
    if layout.opacity > 0 {
      var bubble = Quad(frame: layout.secondaryRect, picture: size)
      bubble.radius = Float(layout.cornerRadius * size.width)
      bubble.borderWidth = Float(layout.borderWidth * size.width)
      bubble.borderColor = color(argb: layout.borderColor)
      bubble.opacity = Float(layout.opacity)
      draw(layout.primary.other, bubble)
    }
    encoder.endEncoding()
    buffer.commit()
    buffer.waitUntilCompleted()
    withExtendedLifetime((inputs, target)) {}
    // Off screen, iOS lets no app draw.
    if buffer.status != .completed {
      throw buffer.error ?? Self.failure("The phone cannot draw")
    }
    if let primary = pictures[layout.primary] { CVBufferPropagateAttachments(primary, output) }
    return output
  }

  private func texture(of picture: CVPixelBuffer) -> CVMetalTexture? {
    var texture: CVMetalTexture?
    CVMetalTextureCacheCreateTextureFromImage(
      nil, textures, picture, nil, .bgra8Unorm,
      CVPixelBufferGetWidth(picture), CVPixelBufferGetHeight(picture), 0, &texture)
    return texture
  }

  private func color(argb: Int64) -> SIMD4<Float> {
    func channel(_ shift: Int64) -> Float { Float((argb >> shift) & 0xff) / 255 }
    return SIMD4(channel(16), channel(8), channel(0), channel(24))
  }

  private static func failure(_ message: String) -> PigeonError {
    PigeonError(code: "drawing_failed", message: message, details: nil)
  }
}

/// How to draw one camera. Laid out in memory like its twin in `shaders`.
private struct Quad {
  /// Left, top, width and height in pixels of the drawn picture.
  var frame: SIMD4<Float>
  var borderColor = SIMD4<Float>()
  var pictureSize: SIMD2<Float>
  /// The shown part of the camera's picture.
  var crop: SIMD2<Float>
  var radius: Float = 0
  var borderWidth: Float = 0
  var opacity: Float = 1
  var isReduced: Float

  /// The camera's picture has the shape of the drawn one.
  init(frame rect: RectMessage, picture size: CGSize) {
    let frame = rect.scaled(to: size)
    let crop = coverCrop(
      pictureAspectRatio: size.width / size.height,
      frameAspectRatio: frame.width / frame.height)
    self.frame = SIMD4(
      Float(rect.left * size.width), Float(rect.top * size.height),
      Float((rect.right - rect.left) * size.width), Float((rect.bottom - rect.top) * size.height))
    pictureSize = SIMD2(Float(size.width), Float(size.height))
    self.crop = SIMD2(Float(crop.width), Float(crop.height))
    isReduced = frame.width * 2 <= size.width ? 1 : 0
  }
}

/// Cuts the frame to a rounded rectangle and draws the border just inside its edge. A much reduced
/// picture flickers unless all of it counts, so a pixel is the mean of nine points.
///
/// Compiled when the cameras open: a `.metal` file would make everyone who builds an app with this
/// package download Xcode's Metal tools.
private let shaders = """
  #include <metal_stdlib>
  using namespace metal;

  struct Quad {
    float4 frame;
    float4 borderColor;
    float2 pictureSize;
    float2 crop;
    float radius;
    float borderWidth;
    float opacity;
    float isReduced;
  };

  struct Corner {
    float4 position [[position]];
    float2 inCamera;
    float2 fromCenter;
  };

  vertex Corner placeCorner(uint id [[vertex_id]], constant Quad &quad [[buffer(0)]]) {
    float2 corner = float2(id & 1, id >> 1);
    float2 position = (quad.frame.xy + corner * quad.frame.zw) / quad.pictureSize;
    Corner out;
    out.position = float4(position.x * 2 - 1, 1 - position.y * 2, 0, 1);
    out.inCamera = (corner - 0.5) * quad.crop + 0.5;
    out.fromCenter = (corner - 0.5) * quad.frame.zw;
    return out;
  }

  fragment float4 drawPicture(
    Corner in [[stage_in]],
    constant Quad &quad [[buffer(0)]],
    texture2d<float> camera [[texture(0)]]
  ) {
    constexpr sampler smooth(filter::linear, address::clamp_to_edge);
    float3 color = camera.sample(smooth, in.inCamera).rgb;
    if (quad.isReduced > 0.5) {
      float2 pixel = quad.crop / quad.frame.zw;
      color = 0;
      for (int row = -1; row <= 1; row++) {
        for (int column = -1; column <= 1; column++) {
          color += camera.sample(smooth, in.inCamera + float2(column, row) * pixel / 3).rgb;
        }
      }
      color /= 9;
    }
    float2 corner = abs(in.fromCenter) - quad.frame.zw * 0.5 + quad.radius;
    float edge = length(max(corner, 0.0)) + min(max(corner.x, corner.y), 0.0) - quad.radius;
    float shape = 1 - smoothstep(-0.5, 0.5, edge);
    float border = quad.borderWidth > 0
      ? smoothstep(-0.5, 0.5, edge + quad.borderWidth) * quad.borderColor.a
      : 0;
    color = mix(color, quad.borderColor.rgb, border);
    return float4(color, 1) * shape * quad.opacity;
  }
  """
