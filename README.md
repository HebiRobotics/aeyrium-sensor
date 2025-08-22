
# HEBI Flutter Sensor Plugin

[Aeyrium Sensor Plugin](https://pub.dartlang.org/packages/aeyrium_sensor)

A Flutter sensor plugin which provide easy access to the Pitch and Roll on Android and iOS devices. It was made using TYPE_ROTATION_VECTOR sensor on Android and DeviceMotion on iOS.

## Import

To use this plugin, add `hebi_flutter_sensor` as a [dependency in your pubspec.yaml file](https://flutter.io/platform-plugins/). For example:

```yaml
dependencies:
  hebi_flutter_sensor: ^1.0.4
```

## Usage

``` dart
import 'package:hebi_flutter_sensor/hebi_flutter_sensor.dart';

HEBIFlutterSensor.sensorEvents.listen((SensorEvent event) {
      //do something with the event , values expressed in radians
      print("Pitch ${event.pitch} and Roll ${event.roll}")

    });

```