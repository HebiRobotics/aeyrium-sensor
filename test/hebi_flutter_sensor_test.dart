import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hebi_flutter_sensor/hebi_flutter_sensor.dart';

const StandardMethodCodec codec = StandardMethodCodec();

/// Mocks an event channel that, on listen, sends [envelopes] and then ends the
/// stream. Returns a function telling whether the stream was cancelled.
bool Function() mockEventChannel(String channelName, List<ByteData> envelopes) {
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  bool isCanceled = false;
  messenger.setMockMessageHandler(channelName, (ByteData? message) async {
    final MethodCall methodCall = codec.decodeMethodCall(message);
    if (methodCall.method == 'listen') {
      for (final envelope in envelopes) {
        await messenger.handlePlatformMessage(channelName, envelope, (_) {});
      }
      // A null message ends the stream.
      await messenger.handlePlatformMessage(channelName, null, (_) {});
      return codec.encodeSuccessEnvelope(null);
    } else if (methodCall.method == 'cancel') {
      isCanceled = true;
      return codec.encodeSuccessEnvelope(null);
    }
    fail('Expected listen or cancel, got ${methodCall.method}');
  });
  addTearDown(() => messenger.setMockMessageHandler(channelName, null));
  return () => isCanceled;
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('sensorEvents are streamed', () async {
    final isCanceled = mockEventChannel('plugins.hebi.us/sensor',
        [codec.encodeSuccessEnvelope(<double>[1.0, 2.0, 3.0, 4.0])]);

    final SensorEvent event = await HEBIFlutterSensor.sensorEvents.first;
    expect(event.x, 1.0);
    expect(event.y, 2.0);
    expect(event.z, 3.0);
    expect(event.w, 4.0);

    await Future<void>.delayed(Duration.zero);
    expect(isCanceled(), isTrue);
  });

  test('arPoseEvents carry the transform and quality', () async {
    final transform = List<double>.generate(16, (i) => i.toDouble());
    final isCanceled = mockEventChannel('plugins.hebi.us/ar_pose', [
      codec.encodeSuccessEnvelope({'transform': transform, 'quality': 6}),
    ]);

    final ArPoseEvent event = await HEBIFlutterSensor.arPoseEvents.first;
    expect(event.transform, transform);
    expect(event.quality, ArTrackingQuality.normal);

    await Future<void>.delayed(Duration.zero);
    expect(isCanceled(), isTrue);
  });

  test('quality indices match HEBI ArQuality values', () async {
    // MobileData.ArQuality: NotAvailable=0 ... Normal=6.
    expect(ArTrackingQuality.notAvailable.index, 0);
    expect(ArTrackingQuality.limitedUnknown.index, 1);
    expect(ArTrackingQuality.limitedInitializing.index, 2);
    expect(ArTrackingQuality.limitedRelocalizing.index, 3);
    expect(ArTrackingQuality.limitedExcessiveMotion.index, 4);
    expect(ArTrackingQuality.limitedInsufficientFeatures.index, 5);
    expect(ArTrackingQuality.normal.index, 6);

    mockEventChannel('plugins.hebi.us/ar_pose', [
      codec.encodeSuccessEnvelope(
          {'transform': List<double>.filled(16, 0), 'quality': 99}),
    ]);
    final event = await HEBIFlutterSensor.arPoseEvents.first;
    expect(event.quality, ArTrackingQuality.limitedUnknown);
  });

  test('AR start failures arrive as stream errors', () async {
    mockEventChannel('plugins.hebi.us/ar_pose', [
      codec.encodeErrorEnvelope(
          code: 'CAMERA_PERMISSION_DENIED', message: 'no camera'),
    ]);

    await expectLater(
        HEBIFlutterSensor.arPoseEvents.first,
        throwsA(isA<PlatformException>()
            .having((e) => e.code, 'code', 'CAMERA_PERMISSION_DENIED')));
  });

  test('isArSupported asks the platform', () async {
    const channel = MethodChannel('plugins.hebi.us/ar');
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (MethodCall call) async {
      expect(call.method, 'isArSupported');
      return true;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

    expect(await HEBIFlutterSensor.isArSupported(), isTrue);
  });
}
