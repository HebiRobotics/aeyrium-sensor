package us.hebi.hebi_flutter_sensor

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.view.Surface;
import android.view.WindowManager;

import android.os.Handler;
import android.os.Looper;

import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.EventChannel;
import io.flutter.plugin.common.EventChannel.EventSink;
import io.flutter.plugin.common.EventChannel.StreamHandler;
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/** Device orientation (rotation vector sensor) and AR camera pose (ARCore). */
class HebiFlutterSensorPlugin: FlutterPlugin, ActivityAware, MethodChannel.MethodCallHandler,
    StreamHandler, SensorEventListener {

    private var mContext: Context? = null
    private var mArTracker: ArPoseTracker? = null
    private var mArMethodChannel: MethodChannel? = null
    private var mArPoseChannel: EventChannel? = null
    private var mActivityBinding: ActivityPluginBinding? = null

    private val mVec4Rotation = FloatArray(4)
    private val mMat4Rotation = FloatArray(16)
    private val mMat4RotDisplay = FloatArray(16)
    private val mMat4RotRemappedXZ = FloatArray(16)
    private val mVec4Orientation = DoubleArray(4)
    private val mVec4TempOrientation = FloatArray(4)

    private var mSensorManager: SensorManager? = null
    private var mSensor: Sensor? = null
    private var mLastAccuracy = 0
    private var mEventSink: EventSink? = null

    fun setup(c: Context, m: BinaryMessenger?) {
        val sensorChannel: EventChannel = EventChannel(m, SENSOR_CHANNEL_NAME)
        mSensorManager = c.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        kotlin.checkNotNull(mSensorManager) { "Sensor Manager not found" }
        mSensorManager?.let { manager ->
            mSensor = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        }
        sensorChannel.setStreamHandler(this)
    }

    override fun onAttachedToEngine(flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {
        val context = flutterPluginBinding.getApplicationContext()
        val messenger = flutterPluginBinding.getBinaryMessenger()
        mContext = context
        setup(context, messenger)

        val tracker = ArPoseTracker(context)
        mArTracker = tracker
        mArPoseChannel = EventChannel(messenger, AR_POSE_CHANNEL_NAME).also {
            it.setStreamHandler(tracker)
        }
        mArMethodChannel = MethodChannel(messenger, AR_METHOD_CHANNEL_NAME).also {
            it.setMethodCallHandler(this)
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        mSensorManager?.unregisterListener(this, mSensor)
        mEventSink = null
        mArPoseChannel?.setStreamHandler(null)
        mArMethodChannel?.setMethodCallHandler(null)
        mArTracker?.dispose()
        mArTracker = null
        mContext = null
    }

    // ---- ActivityAware: the AR tracker needs the activity for permission
    // prompts, ARCore installs and pause/resume. ----

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        mActivityBinding = binding
        mArTracker?.let { tracker ->
            binding.addRequestPermissionsResultListener(tracker)
            tracker.attachActivity(binding.activity)
        }
    }

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) =
        onAttachedToActivity(binding)

    override fun onDetachedFromActivity() {
        mArTracker?.let { tracker ->
            mActivityBinding?.removeRequestPermissionsResultListener(tracker)
            tracker.detachActivity()
        }
        mActivityBinding = null
    }

    // ---- MethodChannel ----

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getPlatformVersion" -> result.success("Android " + android.os.Build.VERSION.RELEASE)
            "isArSupported" -> {
                val context = mContext
                if (context == null) {
                    result.success(false)
                    return
                }
                try {
                    ArPoseTracker.checkSupported(context, Handler(Looper.getMainLooper())) {
                        result.success(it)
                    }
                } catch (e: Exception) {
                    result.success(false)
                }
            }
            else -> result.notImplemented()
        }
    }

    override fun onListen(arguments: Any?, events: EventSink?) {
        mVec4Rotation.fill(0.0f)
        mEventSink = events
        mSensorManager?.registerListener(this, mSensor, SENSOR_DELAY_uS)
    }

    override fun onCancel(arguments: Any?) {
        mSensorManager?.unregisterListener(this, mSensor)
        mEventSink = null
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (mLastAccuracy != accuracy) {
            mLastAccuracy = accuracy
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (mLastAccuracy == SensorManager.SENSOR_STATUS_UNRELIABLE || mEventSink == null) {
            return
        }

        // Low-pass filter the incoming event data to smooth it out.
        lowPassFilter(event.values, mVec4Rotation, 0.3f)

        // Get the rotation matrix from the smoothed event rotation vector.
        SensorManager.getQuaternionFromVector(mVec4TempOrientation, mVec4Rotation)

        // Adjust the matrix to take into account the device orientation
        // Capture the orientation vector from the rotation matrix.
        //SensorManager.getOrientation(mMat4RotRemappedXZ, mVec3Orientation);
        // Android uses wxyz, Event sink expects xyzw, reorder
        mVec4Orientation[3] = mVec4TempOrientation[0].toDouble()
        mVec4Orientation[0] = mVec4TempOrientation[1].toDouble()
        mVec4Orientation[1] = mVec4TempOrientation[2].toDouble()
        mVec4Orientation[2] = mVec4TempOrientation[3].toDouble()

        mEventSink?.success(mVec4Orientation)
    }

    companion object {
        private const val SENSOR_CHANNEL_NAME = "plugins.hebi.us/sensor"
        private const val AR_POSE_CHANNEL_NAME = "plugins.hebi.us/ar_pose"
        private const val AR_METHOD_CHANNEL_NAME = "plugins.hebi.us/ar"
        private val SENSOR_DELAY_uS: Int = SensorManager.SENSOR_DELAY_UI

        private fun lowPassFilter(input: FloatArray, prev: FloatArray, alpha: Float) {
            if (input == null || prev == null) {
                throw NullPointerException("input and prev float arrays must be non-NULL")
            }
            val length: Int = Math.min(input.size, prev.size)
            for (i in 0..<length) {
                prev[i] = prev[i] + alpha * (input[i] - prev[i])
            }
        }

        /**
         * https://android-developers.blogspot.co.uk/2010/09/one-screen-turn-deserves-another.html
         */
        @SuppressWarnings("SuspiciousNameCombination")
        private fun remapRotationMatrixByDisplay(
            windowManager: WindowManager,
            outMatrix: FloatArray,
            inMatrix: FloatArray
        ) {
            var x: Int = SensorManager.AXIS_X
            var y: Int = SensorManager.AXIS_Y
            when (windowManager.getDefaultDisplay().getRotation()) {
                Surface.ROTATION_0 -> {
                    x = SensorManager.AXIS_X
                    y = SensorManager.AXIS_Y
                }

                Surface.ROTATION_90 -> {
                    x = SensorManager.AXIS_Y
                    y = SensorManager.AXIS_MINUS_X
                }

                Surface.ROTATION_180 -> {
                    x = SensorManager.AXIS_MINUS_X
                    y = SensorManager.AXIS_MINUS_Y
                }

                Surface.ROTATION_270 -> {
                    x = SensorManager.AXIS_MINUS_Y
                    y = SensorManager.AXIS_X
                }
            }
            SensorManager.remapCoordinateSystem(inMatrix, x, y, outMatrix)
        }
  }

}
