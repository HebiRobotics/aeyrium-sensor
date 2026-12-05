package us.hebi.hebi_flutter_sensor

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.SessionPausedException
import com.google.ar.core.exceptions.UnavailableException
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.PluginRegistry

/**
 * Tracks the camera pose with ARCore, with no view on screen.
 *
 * ARCore only needs a camera texture to write into, so the session runs on its
 * own thread with a 1x1 offscreen EGL context. Every new frame's camera pose
 * and tracking quality go to the event sink.
 *
 * Starting AR can need the camera permission and an ARCore install or update,
 * both of which leave the app and come back. So a start that can't finish, or
 * fails, is retried each time the activity resumes while someone is listening.
 * Every failure is reported on the stream; none is silent.
 */
class ArPoseTracker(private val context: Context) :
    EventChannel.StreamHandler,
    LifecycleEventObserver,
    PluginRegistry.RequestPermissionsResultListener {

    private val mainHandler = Handler(Looper.getMainLooper())

    // Main-thread state.
    private var activity: Activity? = null
    private var lifecycle: Lifecycle? = null
    private var sink: EventChannel.EventSink? = null
    private var permissionRequested = false
    private var installRequested = false

    // AR-thread state. Only touched from arHandler.
    private var arThread: HandlerThread? = null
    private var arHandler: Handler? = null
    private var session: Session? = null
    private var running = false
    // Bumped on every resume, so a loop left over from before a quick
    // pause/resume stops instead of running alongside the new one.
    private var loopGeneration = 0
    private var lastFrameTimestamp = 0L
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val cameraTexture = IntArray(1)
    private val matrix = FloatArray(16)

    // ---- Activity attachment, called by the plugin ----

    fun attachActivity(activity: Activity) {
        this.activity = activity
        lifecycle = (activity as? LifecycleOwner)?.lifecycle
        lifecycle?.addObserver(this)
        if (sink != null) start()
    }

    fun detachActivity() {
        lifecycle?.removeObserver(this)
        lifecycle = null
        activity = null
        pause()
    }

    fun dispose() {
        sink = null
        stop()
        // Runs after stop()'s teardown, which is already queued.
        arThread?.quitSafely()
        arThread = null
        arHandler = null
    }

    // ---- EventChannel.StreamHandler ----

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        sink = events
        permissionRequested = false
        installRequested = false
        start()
    }

    override fun onCancel(arguments: Any?) {
        sink = null
        stop()
    }

    // ---- Lifecycle ----

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        when (event) {
            Lifecycle.Event.ON_RESUME -> if (sink != null) start()
            Lifecycle.Event.ON_PAUSE -> pause()
            else -> {}
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean {
        if (requestCode != CAMERA_PERMISSION_REQUEST) return false
        if (sink != null) {
            if (hasCameraPermission()) {
                start()
            } else {
                sendError(ERROR_PERMISSION, "Camera permission was denied")
            }
        }
        return true
    }

    // ---- Starting and stopping, main thread ----

    /** Brings AR up as far as it can go now; safe to call repeatedly. */
    private fun start() {
        if (sink == null) return
        val activity = activity
        // Without an activity there's no way to ask for anything; wait for one.
        if (activity == null) return
        if (lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == false) return

        if (!hasCameraPermission()) {
            // Ask once per listen. Asking again on every resume would loop,
            // because closing the permission prompt resumes the activity.
            if (!permissionRequested) {
                permissionRequested = true
                activity.requestPermissions(
                    arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_REQUEST)
            } else {
                sendError(ERROR_PERMISSION, "Camera permission is not granted")
            }
            return
        }

        try {
            val status = ArCoreApk.getInstance().requestInstall(activity, !installRequested)
            if (status == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                // Play Store opens to install ARCore; try again on resume.
                installRequested = true
                return
            }
        } catch (e: UnavailableException) {
            sendError(ERROR_UNAVAILABLE, "ARCore is not available: ${describe(e)}")
            return
        } catch (e: Exception) {
            sendError(ERROR_UNAVAILABLE, "ARCore install check failed: ${describe(e)}")
            return
        }

        postToArThread { resumeSession() }
    }

    private fun pause() {
        arHandler?.post { pauseSession() }
    }

    /** Closes the session; the AR thread stays for the next listen. */
    private fun stop() {
        arHandler?.post {
            pauseSession()
            session?.close()
            session = null
            releaseEgl()
        }
    }

    private fun postToArThread(task: () -> Unit) {
        if (arHandler == null) {
            val thread = HandlerThread("HebiArPose").also { it.start() }
            arThread = thread
            arHandler = Handler(thread.looper)
        }
        arHandler?.post(task)
    }

    // ---- AR thread ----

    private fun resumeSession() {
        if (running) return
        try {
            setUpEgl()
            val session = this.session ?: Session(context).also { newSession ->
                newSession.setCameraTextureName(cameraTexture[0])
                newSession.configure(Config(newSession).apply {
                    updateMode = Config.UpdateMode.BLOCKING
                    focusMode = Config.FocusMode.AUTO
                    planeFindingMode = Config.PlaneFindingMode.DISABLED
                    lightEstimationMode = Config.LightEstimationMode.DISABLED
                    depthMode = Config.DepthMode.DISABLED
                    instantPlacementMode = Config.InstantPlacementMode.DISABLED
                })
                // With no view, nothing sets the display geometry, and ARCore
                // logs a warning on every frame until it's set. The reported
                // pose (camera.pose) doesn't depend on it; only the display-
                // oriented pose and projections do, which aren't used.
                val metrics = context.resources.displayMetrics
                newSession.setDisplayGeometry(
                    Surface.ROTATION_0, metrics.widthPixels, metrics.heightPixels)
                this.session = newSession
            }
            session.resume()
            running = true
            lastFrameTimestamp = 0L
            val generation = ++loopGeneration
            arHandler?.post { updateLoop(generation) }
        } catch (e: Exception) {
            Log.e(TAG, "AR session failed to start", e)
            // Start from scratch next time.
            session?.close()
            session = null
            sendError(ERROR_SESSION, "AR session failed to start: ${describe(e)}")
        }
    }

    private fun pauseSession() {
        if (!running) return
        running = false
        try {
            session?.pause()
        } catch (e: Exception) {
            Log.w(TAG, "AR session pause failed", e)
        }
    }

    private fun updateLoop(generation: Int) {
        if (!running || generation != loopGeneration) return
        val session = session ?: return
        try {
            // BLOCKING mode: waits for the next camera frame.
            val frame = session.update()
            if (frame.timestamp != lastFrameTimestamp) {
                lastFrameTimestamp = frame.timestamp
                val camera = frame.camera
                camera.pose.toMatrix(matrix, 0)
                val transform = DoubleArray(16) { matrix[it].toDouble() }
                val quality = quality(camera.trackingState, camera.trackingFailureReason)
                mainHandler.post {
                    sink?.success(mapOf("transform" to transform, "quality" to quality))
                }
            }
        } catch (e: SessionPausedException) {
            return
        } catch (e: CameraNotAvailableException) {
            Log.e(TAG, "Camera not available", e)
            pauseSession()
            sendError(ERROR_SESSION, "Camera is not available: ${describe(e)}")
            return
        } catch (e: Exception) {
            Log.e(TAG, "AR update failed", e)
            pauseSession()
            sendError(ERROR_SESSION, "AR update failed: ${describe(e)}")
            return
        }
        arHandler?.post { updateLoop(generation) }
    }

    private fun setUpEgl() {
        if (eglContext != EGL14.EGL_NO_CONTEXT) return
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) &&
            numConfigs[0] > 0) { "eglChooseConfig found no config" }
        val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        val surface = EGL14.eglCreatePbufferSurface(display, configs[0],
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(surface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface failed" }
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }
        eglDisplay = display
        eglContext = context
        eglSurface = surface

        GLES20.glGenTextures(1, cameraTexture, 0)
        val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES20.glBindTexture(target, cameraTexture[0])
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    }

    private fun releaseEgl() {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return
        GLES20.glDeleteTextures(1, cameraTexture, 0)
        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(eglDisplay, eglSurface)
        EGL14.eglDestroyContext(eglDisplay, eglContext)
        EGL14.eglTerminate(eglDisplay)
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }

    // ---- Helpers ----

    private fun hasCameraPermission() =
        context.checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun sendError(code: String, message: String) {
        Log.w(TAG, "$code: $message")
        mainHandler.post { sink?.error(code, message, null) }
    }

    private fun describe(e: Exception) = e.message ?: e.javaClass.simpleName

    companion object {
        private const val TAG = "HebiArPose"
        private const val CAMERA_PERMISSION_REQUEST = 0x4842 // "HB"

        const val ERROR_PERMISSION = "CAMERA_PERMISSION_DENIED"
        const val ERROR_UNAVAILABLE = "AR_UNAVAILABLE"
        const val ERROR_SESSION = "SESSION_FAILED"

        // Values of HEBI's MobileData.ArQuality, matching ArTrackingQuality in Dart.
        const val QUALITY_NOT_AVAILABLE = 0
        const val QUALITY_LIMITED_UNKNOWN = 1
        const val QUALITY_LIMITED_INITIALIZING = 2
        const val QUALITY_LIMITED_RELOCALIZING = 3
        const val QUALITY_LIMITED_EXCESSIVE_MOTION = 4
        const val QUALITY_LIMITED_INSUFFICIENT_FEATURES = 5
        const val QUALITY_NORMAL = 6

        fun quality(state: TrackingState, reason: TrackingFailureReason): Int = when (state) {
            TrackingState.TRACKING -> QUALITY_NORMAL
            TrackingState.STOPPED -> QUALITY_NOT_AVAILABLE
            TrackingState.PAUSED -> when (reason) {
                TrackingFailureReason.NONE -> QUALITY_LIMITED_INITIALIZING
                TrackingFailureReason.EXCESSIVE_MOTION -> QUALITY_LIMITED_EXCESSIVE_MOTION
                TrackingFailureReason.INSUFFICIENT_FEATURES,
                TrackingFailureReason.INSUFFICIENT_LIGHT -> QUALITY_LIMITED_INSUFFICIENT_FEATURES
                TrackingFailureReason.CAMERA_UNAVAILABLE -> QUALITY_NOT_AVAILABLE
                else -> QUALITY_LIMITED_UNKNOWN
            }
        }

        /**
         * Whether the device supports ARCore. The answer can take a moment the
         * first time (UNKNOWN_CHECKING), so this polls briefly before giving up.
         */
        fun checkSupported(context: Context, handler: Handler, attempts: Int = 20,
                           callback: (Boolean) -> Unit) {
            val availability = ArCoreApk.getInstance().checkAvailability(context)
            if (availability.isTransient && attempts > 0) {
                handler.postDelayed({ checkSupported(context, handler, attempts - 1, callback) }, 200)
            } else {
                callback(availability.isSupported)
            }
        }
    }
}
