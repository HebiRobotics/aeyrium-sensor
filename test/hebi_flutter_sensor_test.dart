import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:hebi_flutter_sensor/hebi_flutter_sensor.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('sensorEvents are streamed', () async {
    const String channelName = 'plugins.hebi.us/sensor';
    const List<double> sensorData = <double>[1.0, 2.0, 3.0, 4.0];
    const StandardMethodCodec codec = StandardMethodCodec();
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

    bool isCanceled = false;
    messenger.setMockMessageHandler(channelName, (ByteData? message) async {
      final MethodCall methodCall = codec.decodeMethodCall(message);
      if (methodCall.method == 'listen') {
        // Emit one event, then end the stream (a null message).
        await messenger.handlePlatformMessage(
            channelName, codec.encodeSuccessEnvelope(sensorData), (_) {});
        await messenger.handlePlatformMessage(channelName, null, (_) {});
        return codec.encodeSuccessEnvelope(null);
      } else if (methodCall.method == 'cancel') {
        isCanceled = true;
        return codec.encodeSuccessEnvelope(null);
      }
      fail('Expected listen or cancel, got ${methodCall.method}');
    });
    addTearDown(() => messenger.setMockMessageHandler(channelName, null));

    final SensorEvent event = await HEBIFlutterSensor.sensorEvents.first;
    expect(event.x, 1.0);
    expect(event.y, 2.0);
    expect(event.z, 3.0);
    expect(event.w, 4.0);

    await Future<void>.delayed(Duration.zero);
    expect(isCanceled, isTrue);
  });
}
