package fr.arichard.upupup.mission

import android.annotation.SuppressLint
import android.app.Activity
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.ConditionVariable
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.LightEstimate
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import java.util.EnumSet
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * ARCore world tracking for the walk mission: feeds every camera position to [tracker].
 * ARCore needs a GL thread and a camera texture to run, so [view] is a tiny, never-drawn
 * surface: the camera feed is not shown (the phone is held naturally, camera at the floor).
 *
 * Low light: the session asks for the 30 fps camera config (longer exposures than 60 fps)
 * and the smallest GPU texture. The torch only comes on when the camera input is unusable
 * (ARCore lost tracking for lack of light, or the image is nearly black) for 2 s, and then
 * stays on for the rest of the mission.
 *
 * Torch brightness: ARCore's own flash switch is full brightness only. On Android 15+
 * phones whose torch has brightness levels, the session runs in ARCore's *shared camera*
 * mode instead: the app drives the Camera2 capture request itself and asks for torch
 * level 1 (the lowest). If that mode fails to deliver frames, the session silently
 * switches to the normal mode (full-brightness torch); if even that fails, [onError]
 * tells the ring screen to fall back to another mission.
 *
 * [onFrame] runs on the GL thread at most ~8 times per second with the latest stats.
 */
class ArWalkSession(
    private val activity: Activity,
    private val view: GLSurfaceView,
    private val tracker: WalkTracker,
    private val onError: (String) -> Unit,
    private val onFrame: (FrameStats) -> Unit,
) : GLSurfaceView.Renderer {

    /** Torch policy, switchable from the debug panel. */
    enum class TorchMode { AUTO, ON, OFF }

    /** Low-level ARCore state for the UI and the debug panel. */
    data class FrameStats(
        val tracking: Boolean,
        val trackingState: String,
        val failureReason: String,
        val fps: Float,
        val featurePoints: Int,
        val lightIntensity: Float,
        val flashAvailable: Boolean,
        val torchOn: Boolean,
        val tooDark: Boolean,
        val cameraConfig: String,
    )

    @Volatile
    private var session: Session? = null
    @Volatile
    private var textureId = -1
    private var viewportChanged = false
    private var viewportWidth = 0
    private var viewportHeight = 0
    private var lastStatsAt = 0L
    private var framesSinceStats = 0
    private var featurePoints = 0
    @Volatile
    private var flashAvailable = false
    @Volatile
    private var torchOn = false
    private var torchOnAt = 0L
    private var autoTorchLatched = false
    private var unusableSince = 0L
    private var lightIntensity = -1f
    @Volatile
    private var cameraConfigLabel = "default"
    @Volatile
    private var wantResumed = false

    // Shared-camera mode (lowest torch level) state.
    @Volatile
    private var shared = false
    private var torchMaxLevel = 1
    private var cameraId = ""
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var requestBuilder: CaptureRequest.Builder? = null
    private val cameraClosed = ConditionVariable(true)
    @Volatile
    private var arActive = false
    @Volatile
    private var pendingOpen = false
    @Volatile
    private var sharedSince = 0L
    @Volatile
    private var sharedGotFrame = false
    @Volatile
    private var sharedFailure: String? = null

    /** Debug: pretend tracking is lost (feeds "not tracking" to the tracker). */
    @Volatile
    var simulateTrackingLoss = false

    /** Debug: force the torch on/off instead of the automatic low-light policy. */
    @Volatile
    var torchMode = TorchMode.AUTO

    /**
     * Creates the ARCore session. Throws (with a readable message) when ARCore is missing,
     * too old, or the device is not supported: the caller falls back to another mission.
     */
    fun create() {
        val wantShared = runCatching { dimmableTorchMaxLevel() > 1 }.getOrDefault(false)
        val sharedSession = if (wantShared) {
            runCatching { newSession(shared = true) }
                .onFailure { sharedFailure = it.javaClass.simpleName }
                .getOrNull()
        } else {
            null
        }
        session = sharedSession ?: newSession(shared = false)
        view.preserveEGLContextOnPause = true
        view.setEGLContextClientVersion(2)
        view.setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        view.setRenderer(this)
        view.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
    }

    private fun newSession(shared: Boolean): Session {
        val s = if (shared) {
            Session(activity, EnumSet.of(Session.Feature.SHARED_CAMERA))
        } else {
            Session(activity)
        }
        pickCameraConfig(s)
        s.configure(
            Config(s).apply {
                focusMode = Config.FocusMode.AUTO
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                // Planes aren't needed for odometry: skip that work entirely.
                planeFindingMode = Config.PlaneFindingMode.DISABLED
                // Ambient intensity is a cheap single number: our darkness sensor.
                lightEstimationMode = Config.LightEstimationMode.AMBIENT_INTENSITY
                flashMode = Config.FlashMode.OFF
            }
        )
        cameraId = s.cameraConfig.cameraId
        val chars = runCatching {
            activity.getSystemService(CameraManager::class.java).getCameraCharacteristics(cameraId)
        }.getOrNull()
        flashAvailable = chars?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        torchMaxLevel = if (Build.VERSION.SDK_INT >= 33) {
            chars?.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
        } else {
            1
        }
        this.shared = shared
        torchOn = false
        return s
    }

    /** Torch brightness levels of the main back camera, if Camera2 can set them (Android 15+). */
    private fun dimmableTorchMaxLevel(): Int {
        if (Build.VERSION.SDK_INT < 35) return 1
        val manager = activity.getSystemService(CameraManager::class.java)
        val back = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: return 1
        val chars = manager.getCameraCharacteristics(back)
        if (chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != true) return 1
        return chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
    }

    /** 30 fps (allows longer exposures in the dark) and the smallest GPU texture. */
    private fun pickCameraConfig(session: Session) {
        runCatching {
            val filter = CameraConfigFilter(session)
                .setTargetFps(EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30))
            val best = session.getSupportedCameraConfigs(filter)
                .minByOrNull { it.textureSize.width * it.textureSize.height }
                ?: return
            session.cameraConfig = best
            cameraConfigLabel = "${best.textureSize.width}x${best.textureSize.height}" +
                " ${best.fpsRange.lower}-${best.fpsRange.upper}fps"
        }
    }

    /** Throws CameraNotAvailableException if another app holds the camera (normal mode). */
    fun resume() {
        val s = session ?: return
        wantResumed = true
        if (shared) {
            startBackgroundThread()
            sharedSince = SystemClock.elapsedRealtime()
            sharedGotFrame = false
            view.onResume()
            if (textureId != -1) bgHandler?.post { openSharedCamera() } else pendingOpen = true
        } else {
            s.resume()
            view.onResume()
        }
    }

    fun pause() {
        wantResumed = false
        val s = session ?: return
        view.onPause()
        if (shared) closeSharedCamera() else s.pause()
    }

    fun close() {
        session?.close()
        session = null
    }

    // ---- Shared camera: Camera2 capture request driven by us (dimmable torch) ----

    private fun startBackgroundThread() {
        if (bgThread != null) return
        bgThread = HandlerThread("walk-camera").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)
    }

    private fun stopBackgroundThread() {
        bgThread?.quitSafely()
        runCatching { bgThread?.join(500) }
        bgThread = null
        bgHandler = null
    }

    @SuppressLint("MissingPermission") // the ring screen checks CAMERA before creating us
    private fun openSharedCamera() {
        val s = session ?: return
        val handler = bgHandler ?: return
        if (!wantResumed || cameraDevice != null) return
        try {
            s.setCameraTextureName(textureId)
            cameraClosed.close()
            activity.getSystemService(CameraManager::class.java).openCamera(
                cameraId, s.sharedCamera.createARDeviceStateCallback(deviceCallback, handler),
                handler
            )
        } catch (e: Exception) {
            cameraClosed.open()
            switchToNormalMode("open: ${e.javaClass.simpleName}")
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(device: CameraDevice) {
            cameraDevice = device
            try {
                val s = session ?: return
                val surfaces = s.sharedCamera.arCoreSurfaces
                requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    surfaces.forEach { addTarget(it) }
                    applyTorch(this)
                }
                @Suppress("DEPRECATION")
                device.createCaptureSession(
                    surfaces,
                    s.sharedCamera.createARSessionStateCallback(sessionCallback, bgHandler),
                    bgHandler
                )
            } catch (e: Exception) {
                switchToNormalMode("session: ${e.javaClass.simpleName}")
            }
        }

        override fun onClosed(device: CameraDevice) {
            cameraDevice = null
            cameraClosed.open()
        }

        override fun onDisconnected(device: CameraDevice) {
            device.close()
            cameraDevice = null
        }

        override fun onError(device: CameraDevice, error: Int) {
            device.close()
            cameraDevice = null
            switchToNormalMode("camera error $error")
        }
    }

    private val sessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            captureSession = session
            setRepeatingRequest()
        }

        override fun onActive(session: CameraCaptureSession) {
            if (arActive || !wantResumed) return
            try {
                this@ArWalkSession.session?.resume()
                arActive = true
            } catch (e: Exception) {
                switchToNormalMode("resume: ${e.javaClass.simpleName}")
            }
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
            switchToNormalMode("configure failed")
        }
    }

    private fun setRepeatingRequest() {
        val builder = requestBuilder ?: return
        runCatching { captureSession?.setRepeatingRequest(builder.build(), null, bgHandler) }
            .onFailure { Log.w(TAG, "Repeating request failed", it) }
    }

    /** Torch on at the lowest brightness level, or off. */
    private fun applyTorch(builder: CaptureRequest.Builder) {
        if (torchOn) {
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            if (Build.VERSION.SDK_INT >= 35) builder.set(CaptureRequest.FLASH_STRENGTH_LEVEL, 1)
        } else {
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        }
    }

    /** Pauses ARCore and closes the camera; waits (bounded) so a quick resume can reopen it. */
    private fun closeSharedCamera() {
        if (arActive) {
            runCatching { session?.pause() }
            arActive = false
        }
        pendingOpen = false
        runCatching { captureSession?.close() }
        captureSession = null
        cameraDevice?.let {
            runCatching { it.close() }
            cameraClosed.block(1_000)
        }
        cameraDevice = null
        requestBuilder = null
        stopBackgroundThread()
    }

    /**
     * The shared camera didn't work on this phone: rebuild a normal ARCore session (full
     * brightness torch via ARCore). Runs on the UI thread with the GL thread paused.
     */
    private fun switchToNormalMode(reason: String) {
        Log.w(TAG, "Shared camera unusable ($reason), using the normal ARCore camera")
        activity.runOnUiThread {
            if (!shared) return@runOnUiThread
            sharedFailure = reason
            val resumeAgain = wantResumed
            view.onPause()
            closeSharedCamera()
            session?.close()
            session = null
            try {
                session = newSession(shared = false)
                if (resumeAgain) {
                    session?.resume()
                    view.onResume()
                }
            } catch (e: Exception) {
                onError(e.javaClass.simpleName)
            }
        }
    }

    // ---- GLSurfaceView.Renderer (GL thread) ----

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
        textureId = textures[0]
        runCatching { session?.setCameraTextureName(textureId) }
        if (shared && pendingOpen) {
            pendingOpen = false
            bgHandler?.post { openSharedCamera() }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewportWidth = width
        viewportHeight = height
        viewportChanged = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val s = session ?: return
        val now = SystemClock.elapsedRealtime()
        if (shared) {
            // Watchdog: no frame from the shared camera in time -> normal mode.
            if (!sharedGotFrame && now - sharedSince > SHARED_WATCHDOG_MS) {
                sharedSince = Long.MAX_VALUE / 2 // report once
                switchToNormalMode("no frames")
                return
            }
            if (!arActive) return
        }
        if (viewportChanged) {
            @Suppress("DEPRECATION")
            val rotation = activity.windowManager.defaultDisplay?.rotation ?: Surface.ROTATION_0
            s.setDisplayGeometry(rotation, viewportWidth, viewportHeight)
            viewportChanged = false
        }
        val frame: Frame = try {
            s.setCameraTextureName(textureId)
            s.update()
        } catch (e: Exception) {
            return // camera not ready yet / session paused: try again next frame
        }
        if (frame.timestamp == 0L) return
        sharedGotFrame = true

        val camera = frame.camera
        val arTracking = camera.trackingState == TrackingState.TRACKING
        val tracking = arTracking && !simulateTrackingLoss
        val pose = camera.pose
        tracker.onPose(pose.tx(), pose.ty(), pose.tz(), frame.timestamp, tracking)

        val estimate = frame.lightEstimate
        if (estimate.state == LightEstimate.State.VALID) lightIntensity = estimate.pixelIntensity
        val failure = camera.trackingFailureReason
        // Only an unusable camera input counts: tracking lost for lack of light, or a
        // nearly black image while not tracking. Dim-but-trackable rooms don't.
        val unusable = !arTracking && (
            failure == TrackingFailureReason.INSUFFICIENT_LIGHT ||
                lightIntensity in 0f..BLACK_INTENSITY
            )
        unusableSince = if (unusable) (if (unusableSince == 0L) now else unusableSince) else 0L
        val unusableLongEnough = unusableSince != 0L && now - unusableSince >= DARK_CONFIRM_MS
        if (unusableLongEnough) autoTorchLatched = true
        updateTorch(s)

        framesSinceStats++
        val elapsed = now - lastStatsAt
        if (elapsed >= STATS_INTERVAL_MS) {
            runCatching {
                frame.acquirePointCloud().use { featurePoints = it.points.remaining() / 4 }
            }
            onFrame(
                FrameStats(
                    tracking = tracking,
                    trackingState = if (simulateTrackingLoss) "SIMULATED LOSS"
                    else camera.trackingState.name,
                    failureReason = failure.name,
                    fps = if (lastStatsAt == 0L) 0f else framesSinceStats * 1000f / elapsed,
                    featurePoints = featurePoints,
                    lightIntensity = lightIntensity,
                    flashAvailable = flashAvailable,
                    torchOn = torchOn,
                    // Still unusable and the torch is missing or not enough: ask for a light.
                    tooDark = unusableLongEnough &&
                        (!torchOn || now - torchOnAt > TORCH_SETTLE_MS),
                    cameraConfig = "$cameraConfigLabel | ${modeLabel()}",
                )
            )
            framesSinceStats = 0
            lastStatsAt = now
        }
    }

    private fun modeLabel(): String = if (shared) {
        "shared cam, torch level 1/$torchMaxLevel"
    } else {
        "normal cam, torch full" + (sharedFailure?.let { " (shared failed: $it)" } ?: "")
    }

    /** Applies the torch policy; touches the camera only on a change. */
    private fun updateTorch(s: Session) {
        val wanted = flashAvailable && when (torchMode) {
            TorchMode.ON -> true
            TorchMode.OFF -> false
            TorchMode.AUTO -> autoTorchLatched
        }
        if (wanted == torchOn) return
        torchOn = wanted
        torchOnAt = SystemClock.elapsedRealtime()
        unusableSince = 0L // give the torch a fresh chance before judging the light again
        if (shared) {
            bgHandler?.post {
                requestBuilder?.let { applyTorch(it) }
                setRepeatingRequest()
            }
        } else {
            runCatching {
                s.configure(s.config.apply {
                    flashMode = if (wanted) Config.FlashMode.TORCH else Config.FlashMode.OFF
                })
            }.onFailure {
                flashAvailable = false
                torchOn = false
            }
        }
    }

    companion object {
        private const val TAG = "ArWalkSession"
        private const val STATS_INTERVAL_MS = 125L
        /** Gamma-space mean pixel intensity of a practically black image. */
        private const val BLACK_INTENSITY = 0.03f
        /** The input must stay unusable this long before the torch comes on. */
        private const val DARK_CONFIRM_MS = 2_000L
        /** Time the exposure gets to adapt after the torch comes on. */
        private const val TORCH_SETTLE_MS = 2_000L
        /** The shared camera must deliver a frame within this time, or normal mode takes over. */
        private const val SHARED_WATCHDOG_MS = 5_000L
    }
}
