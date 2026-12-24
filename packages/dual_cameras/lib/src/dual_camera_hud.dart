import 'package:dual_cameras_platform_interface/dual_cameras_platform_interface.dart';
import 'package:flutter/material.dart';

import 'dual_camera_controller.dart';

/// A debug overlay with the frame rate, the time it takes to draw a frame, red
/// when over 16 ms, and how hot the phone is. Needs
/// [DualCameraController.initialize] with `reportStats`.
class DualCameraStatsOverlay extends StatelessWidget {
  const DualCameraStatsOverlay(this.controller, {super.key});

  final DualCameraController controller;

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<DualCameraValue>(
      valueListenable: controller,
      builder: (context, value, _) {
        final s = value.stats;
        if (s == null) return const SizedBox.shrink();
        final overBudget = s.drawMs > 16;
        return Container(
          padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
          decoration: BoxDecoration(
            color: Colors.black.withValues(alpha: 0.55),
            borderRadius: BorderRadius.circular(6),
          ),
          child: DefaultTextStyle(
            style: const TextStyle(
              fontFamily: 'monospace',
              fontSize: 11,
              color: Colors.white,
            ),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Text('${s.fps.toStringAsFixed(0)} fps'),
                const SizedBox(width: 8),
                Text(
                  '${s.drawMs.toStringAsFixed(1)} ms',
                  style:
                      TextStyle(color: overBudget ? Colors.red : Colors.green),
                ),
                const SizedBox(width: 8),
                Text(
                  value.thermal.name,
                  style: TextStyle(color: _thermalColor(value.thermal)),
                ),
              ],
            ),
          ),
        );
      },
    );
  }

  Color _thermalColor(ThermalLevel level) => switch (level) {
        ThermalLevel.nominal => Colors.green,
        ThermalLevel.fair => Colors.yellow,
        ThermalLevel.serious => Colors.orange,
        ThermalLevel.critical => Colors.red,
      };
}
