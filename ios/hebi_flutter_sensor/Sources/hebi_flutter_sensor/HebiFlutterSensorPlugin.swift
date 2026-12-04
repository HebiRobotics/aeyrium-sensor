import CoreMotion
import Flutter
import UIKit

public class HebiFlutterSensorPlugin: NSObject, FlutterPlugin {
  private let arPoseTracker = ArPoseTracker()

  public static func register(with registrar: FlutterPluginRegistrar) {
    let instance = HebiFlutterSensorPlugin()

    let sensorStreamHandler = FLTSensorStreamHandler()
    let sensorChannel = FlutterEventChannel(
      name: "plugins.hebi.us/sensor", binaryMessenger: registrar.messenger())
    sensorChannel.setStreamHandler(sensorStreamHandler)

    let arPoseChannel = FlutterEventChannel(
      name: "plugins.hebi.us/ar_pose", binaryMessenger: registrar.messenger())
    arPoseChannel.setStreamHandler(instance.arPoseTracker)

    let arChannel = FlutterMethodChannel(
      name: "plugins.hebi.us/ar", binaryMessenger: registrar.messenger())
    registrar.addMethodCallDelegate(instance, channel: arChannel)
  }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    switch call.method {
    case "getPlatformVersion":
      result("iOS " + UIDevice.current.systemVersion)
    case "isArSupported":
      result(ArPoseTracker.isSupported)
    default:
      result(FlutterMethodNotImplemented)
    }
  }
}

class FLTSensorStreamHandler: NSObject, FlutterStreamHandler {
  private var motionManager: CMMotionManager?

  private func initMotionManager() {
    if motionManager == nil {
      motionManager = CMMotionManager()
      motionManager?.deviceMotionUpdateInterval = 0.03
    }
  }

  private func sendData(
    x: Double, y: Double, z: Double, w: Double, sink: @escaping FlutterEventSink
  ) {
    var event = [x, y, z, w].withUnsafeBytes { Data($0) }

    DispatchQueue.main.async {
      sink(FlutterStandardTypedData(float64: event))
    }
  }

  private func degrees(radians: Double) -> Double {
    return (180 / .pi) * radians
  }

  func onListen(withArguments: Any?, eventSink: @escaping FlutterEventSink) -> FlutterError? {
    initMotionManager()
    motionManager?.startDeviceMotionUpdates(using: .xArbitraryZVertical, to: OperationQueue()) {
      (data, error) in
      guard let data = data else { return }
      let attitude = data.attitude
      let quat = attitude.quaternion

      self.sendData(x: quat.x, y: quat.y, z: quat.z, w: quat.w, sink: eventSink)
    }
    return nil
  }

  func onCancel(withArguments: Any?) -> FlutterError? {
    motionManager?.stopDeviceMotionUpdates()
    return nil
  }
}
