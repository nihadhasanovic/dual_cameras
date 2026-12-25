Pod::Spec.new do |s|
  s.name             = 'dual_cameras_ios'
  s.version          = '0.2.0'
  s.summary          = 'iOS implementation of dual_cameras.'
  s.description      = <<-DESC
Shows and records the front and the back camera at the same time
(AVCaptureMultiCamSession, Metal, AVAssetWriter).
                       DESC
  s.homepage         = 'https://github.com/nihadhasanovic/dual_cameras'
  s.license          = { :type => 'MIT', :file => '../LICENSE' }
  s.author           = { 'RomanSlack' => 'romanslack@gmail.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'dual_cameras_ios/Sources/dual_cameras_ios/**/*.swift'
  s.dependency 'Flutter'
  s.platform = :ios, '15.0'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
  s.swift_version = '5.0'
end
