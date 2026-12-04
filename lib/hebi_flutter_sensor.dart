import 'dart:async';
import 'dart:typed_data';

import 'package:flutter/services.dart';

const EventChannel _sensorEventChannel = EventChannel('plugins.hebi.us/sensor');
const EventChannel _arPoseEventChannel = EventChannel('plugins.hebi.us/ar_pose');
const MethodChannel _arMethodChannel = MethodChannel('plugins.hebi.us/ar');

class SensorEvent {
  final double x;
  final double y;
  final double z;
  final double w;

  SensorEvent(this.x, this.y, this.z, this.w);

  @override
  String toString() => '[SensorEvent: (x: $x, y: $y, z: $z, w: $w)]';
}

/// How well AR tracking is working. The values match HEBI's
/// `MobileData.ArQuality` enum, so [index] can be sent as-is.
enum ArTrackingQuality {
  notAvailable,
  limitedUnknown,
  limitedInitializing,
  limitedRelocalizing,
  limitedExcessiveMotion,
  limitedInsufficientFeatures,
  normal,
}

/// One AR camera pose from ARCore (Android) or ARKit (iOS).
class ArPoseEvent {
  /// The camera's pose in the AR world frame: a 4x4 transform, column-major.
  final Float64List transform;

  /// Tracking quality when the pose was taken. The pose is only meaningful
  /// while this is [ArTrackingQuality.normal].
  final ArTrackingQuality quality;

  ArPoseEvent(this.transform, this.quality);

  @override
  String toString() => '[ArPoseEvent: $quality, $transform]';
}

class HEBIFlutterSensor {
  HEBIFlutterSensor._();

  /// A broadcast stream of events from the device rotation sensor.
  static Stream<SensorEvent> get sensorEvents => _sensorEventChannel
      .receiveBroadcastStream()
      .map((dynamic event) => _listToSensorEvent(event.cast<double>()));

  /// AR camera poses. Listening starts the AR session (asking for the camera
  /// permission if needed); cancelling stops it.
  ///
  /// If AR can't start, the stream emits a [PlatformException] error with
  /// code `CAMERA_PERMISSION_DENIED`, `AR_UNAVAILABLE` or `SESSION_FAILED`.
  /// The platform side retries the next time the app resumes.
  static Stream<ArPoseEvent> get arPoseEvents => _arPoseEventChannel
      .receiveBroadcastStream()
      .map((dynamic event) => _mapToArPoseEvent(event as Map));

  /// Whether this device supports AR tracking at all.
  static Future<bool> isArSupported() async =>
      await _arMethodChannel.invokeMethod<bool>('isArSupported') ?? false;

  static SensorEvent _listToSensorEvent(List<double> list) {
    return SensorEvent(list[0], list[1], list[2], list[3]);
  }

  static ArPoseEvent _mapToArPoseEvent(Map event) {
    final transform =
        Float64List.fromList((event['transform'] as List).cast<double>());
    final qualityIndex = event['quality'] as int;
    final quality = qualityIndex >= 0 &&
            qualityIndex < ArTrackingQuality.values.length
        ? ArTrackingQuality.values[qualityIndex]
        : ArTrackingQuality.limitedUnknown;
    return ArPoseEvent(transform, quality);
  }
}
