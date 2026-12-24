import 'messages.g.dart';

/// Something that happened on its own on the native side, sent through
/// [DualCamerasPlatform.events].
sealed class DualCameraEvent {
  const DualCameraEvent(this.sessionId);

  /// The open cameras it is about, see [SessionInfo.id].
  final int sessionId;
}

/// A camera or the recording failed while in use.
class DualCameraErrorEvent extends DualCameraEvent {
  const DualCameraErrorEvent(super.sessionId, this.code, this.message);

  final String code;
  final String message;
}

/// The clip reached its longest duration and ended.
class DualCameraMaxDurationEvent extends DualCameraEvent {
  const DualCameraMaxDurationEvent(super.sessionId);
}

/// Thermal pressure changed; the app may want to warn or shorten clips.
class DualCameraThermalEvent extends DualCameraEvent {
  const DualCameraThermalEvent(super.sessionId, this.level);

  final ThermalLevel level;
}

/// How drawing went over the last second.
class DualCameraStatsEvent extends DualCameraEvent {
  const DualCameraStatsEvent(super.sessionId, this.stats);

  final FrameStats stats;
}
