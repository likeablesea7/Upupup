package fr.arichard.upupup.mission

import android.app.Activity
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.SystemClock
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
 * surface: the camera feed is not shown (cheaper, and the phone is meant to be held
 * naturally, camera pointing at the floor).
 *
 * Low light: the session asks for the 30 fps camera config (longer exposures than 60 fps)
 * and the smallest GPU texture, and watches ARCore's ambient light estimate. When the scene
 * is too dark (or ARCore reports insufficient light) the torch is switched on, once, for
 * the rest of the mission. Without a flash unit [FrameStats.tooDark] tells the UI to ask
 * for a light.
 *
 * [onFrame] runs on the GL thread at most ~8 times per second with the latest stats.
 */
class ArWalkSession(
    private val activity: Activity,
    private val view: GLSurfaceView,
    private val tracker: WalkTracker,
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

    private var session: Session? = null
    private var textureId = -1
    private var viewportChanged = false
    private var viewportWidth = 0
    private var viewportHeight = 0
    private var lastStatsAt = 0L
    private var framesSinceStats = 0
    private var featurePoints = 0
    private var flashAvailable = false
    private var torchOn = false
    private var torchOnAt = 0L
    private var autoTorchLatched = false
    private var darkSince = 0L
    private var lightIntensity = -1f
    private var cameraConfigLabel = "default"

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
        val newSession = Session(activity)
        pickCameraConfig(newSession)
        newSession.configure(
            Config(newSession).apply {
                focusMode = Config.FocusMode.AUTO
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                // Planes aren't needed for odometry: skip that work entirely.
                planeFindingMode = Config.PlaneFindingMode.DISABLED
                // Ambient intensity is a cheap single number: our darkness sensor.
                lightEstimationMode = Config.LightEstimationMode.AMBIENT_INTENSITY
                flashMode = Config.FlashMode.OFF
            }
        )
        flashAvailable = runCatching {
            val manager = activity.getSystemService(CameraManager::class.java)
            manager.getCameraCharacteristics(newSession.cameraConfig.cameraId)
                .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }.getOrDefault(false)
        session = newSession
        view.preserveEGLContextOnPause = true
        view.setEGLContextClientVersion(2)
        view.setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        view.setRenderer(this)
        view.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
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

    /** Throws CameraNotAvailableException if another app holds the camera. */
    fun resume() {
        val s = session ?: return
        s.resume()
        view.onResume()
    }

    fun pause() {
        if (session == null) return
        view.onPause()
        session?.pause()
    }

    fun close() {
        session?.close()
        session = null
    }

    // ---- GLSurfaceView.Renderer (GL thread) ----

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        runCatching { session?.setCameraTextureName(textureId) }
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

        val camera = frame.camera
        val tracking = camera.trackingState == TrackingState.TRACKING && !simulateTrackingLoss
        val pose = camera.pose
        tracker.onPose(pose.tx(), pose.ty(), pose.tz(), frame.timestamp, tracking)

        val now = SystemClock.elapsedRealtime()
        val estimate = frame.lightEstimate
        if (estimate.state == LightEstimate.State.VALID) lightIntensity = estimate.pixelIntensity
        val failure = camera.trackingFailureReason
        val dark = failure == TrackingFailureReason.INSUFFICIENT_LIGHT ||
            (lightIntensity in 0f..DARK_INTENSITY)
        darkSince = if (dark) (if (darkSince == 0L) now else darkSince) else 0L
        val darkLongEnough = darkSince != 0L && now - darkSince >= DARK_CONFIRM_MS
        if (darkLongEnough) autoTorchLatched = true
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
                    // Still dark and the torch is missing or not enough: ask for a light.
                    tooDark = darkLongEnough && (!torchOn || now - torchOnAt > TORCH_SETTLE_MS),
                    cameraConfig = cameraConfigLabel,
                )
            )
            framesSinceStats = 0
            lastStatsAt = now
        }
    }

    /** Applies the torch policy; reconfigures the running session only on a change. */
    private fun updateTorch(s: Session) {
        val wanted = flashAvailable && when (torchMode) {
            TorchMode.ON -> true
            TorchMode.OFF -> false
            TorchMode.AUTO -> autoTorchLatched
        }
        if (wanted == torchOn) return
        runCatching {
            s.configure(s.config.apply {
                flashMode = if (wanted) Config.FlashMode.TORCH else Config.FlashMode.OFF
            })
            torchOn = wanted
            torchOnAt = SystemClock.elapsedRealtime()
            darkSince = 0L // give the torch a fresh chance before judging the light again
        }.onFailure { flashAvailable = false }
    }

    companion object {
        private const val STATS_INTERVAL_MS = 125L
        /** Gamma-space mean pixel intensity under which ARCore tracking gets unreliable. */
        private const val DARK_INTENSITY = 0.12f
        /** Darkness must last this long before the torch comes on (no flicker on shadows). */
        private const val DARK_CONFIRM_MS = 1_000L
        /** Time the exposure gets to adapt after the torch comes on. */
        private const val TORCH_SETTLE_MS = 2_000L
    }
}
