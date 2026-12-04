import ARKit
import AVFoundation
import Flutter
import UIKit

/// Tracks the camera pose with ARKit, with no view on screen.
///
/// Listening runs an ARSession with world tracking and sends every frame's
/// camera transform and tracking quality. A failure (no camera permission,
/// camera unavailable) is sent as a stream error, and the session is started
/// again the next time the app becomes active while someone is listening.
class ArPoseTracker: NSObject, FlutterStreamHandler, ARSessionDelegate {
  static let errorPermission = "CAMERA_PERMISSION_DENIED"
  static let errorUnavailable = "AR_UNAVAILABLE"
  static let errorSession = "SESSION_FAILED"

  // Values of HEBI's MobileData.ArQuality, matching ArTrackingQuality in Dart.
  static let qualityNotAvailable = 0
  static let qualityLimitedUnknown = 1
  static let qualityLimitedInitializing = 2
  static let qualityLimitedRelocalizing = 3
  static let qualityLimitedExcessiveMotion = 4
  static let qualityLimitedInsufficientFeatures = 5
  static let qualityNormal = 6

  static var isSupported: Bool { ARWorldTrackingConfiguration.isSupported }

  private var session: ARSession?
  private var sink: FlutterEventSink?
  private var failed = false
  private let delegateQueue = DispatchQueue(label: "us.hebi.ar_pose")

  override init() {
    super.init()
    NotificationCenter.default.addObserver(
      self, selector: #selector(appDidBecomeActive),
      name: UIApplication.didBecomeActiveNotification, object: nil)
  }

  deinit {
    NotificationCenter.default.removeObserver(self)
  }

  // MARK: FlutterStreamHandler

  func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink)
    -> FlutterError?
  {
    sink = events
    if let error = startSession() {
      sink = nil
      return error
    }
    return nil
  }

  func onCancel(withArguments arguments: Any?) -> FlutterError? {
    sink = nil
    stopSession()
    return nil
  }

  // MARK: Session

  /// Returns an error if AR can't be started at all on this device.
  private func startSession() -> FlutterError? {
    guard ArPoseTracker.isSupported else {
      return FlutterError(
        code: ArPoseTracker.errorUnavailable,
        message: "ARKit world tracking is not supported on this device", details: nil)
    }
    switch AVCaptureDevice.authorizationStatus(for: .video) {
    case .denied, .restricted:
      return FlutterError(
        code: ArPoseTracker.errorPermission,
        message: "Camera permission is not granted", details: nil)
    default:
      // .notDetermined: ARKit asks for permission when the session runs.
      break
    }

    let configuration = ARWorldTrackingConfiguration()
    configuration.planeDetection = []
    configuration.isLightEstimationEnabled = false

    let session = self.session ?? ARSession()
    session.delegate = self
    session.delegateQueue = delegateQueue
    session.run(configuration, options: [.resetTracking])
    self.session = session
    failed = false
    return nil
  }

  private func stopSession() {
    session?.pause()
    session = nil
    failed = false
  }

  @objc private func appDidBecomeActive() {
    // ARKit resumes an interrupted session by itself; only a failed one needs
    // starting again (for example after the camera permission was granted in
    // Settings).
    guard sink != nil, failed else { return }
    if let error = startSession() {
      sink?(error)
    }
  }

  // MARK: ARSessionDelegate (on delegateQueue)

  func session(_ session: ARSession, didUpdate frame: ARFrame) {
    // Copy what's needed now; holding on to ARFrames stalls the camera.
    let camera = frame.camera
    let t = camera.transform
    let transform: [Double] = [t.columns.0, t.columns.1, t.columns.2, t.columns.3]
      .flatMap { [Double($0.x), Double($0.y), Double($0.z), Double($0.w)] }
    let quality = ArPoseTracker.quality(camera.trackingState)
    let event: [String: Any] = [
      "transform": FlutterStandardTypedData(float64: transform.withUnsafeBytes { Data($0) }),
      "quality": quality,
    ]
    DispatchQueue.main.async {
      self.sink?(event)
    }
  }

  func session(_ session: ARSession, didFailWithError error: Error) {
    let code: String
    if let arError = error as? ARError, arError.code == .cameraUnauthorized {
      code = ArPoseTracker.errorPermission
    } else {
      code = ArPoseTracker.errorSession
    }
    let message = "AR session failed: \(error.localizedDescription)"
    DispatchQueue.main.async {
      self.failed = true
      self.sink?(FlutterError(code: code, message: message, details: nil))
    }
  }

  static func quality(_ state: ARCamera.TrackingState) -> Int {
    switch state {
    case .normal:
      return qualityNormal
    case .notAvailable:
      return qualityNotAvailable
    case .limited(let reason):
      switch reason {
      case .initializing: return qualityLimitedInitializing
      case .relocalizing: return qualityLimitedRelocalizing
      case .excessiveMotion: return qualityLimitedExcessiveMotion
      case .insufficientFeatures: return qualityLimitedInsufficientFeatures
      @unknown default: return qualityLimitedUnknown
      }
    }
  }
}
