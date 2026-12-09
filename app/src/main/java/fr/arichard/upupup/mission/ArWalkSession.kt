package fr.arichard.upupup.mission

import android.app.Activity
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.view.Surface
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * ARCore world tracking for the walk mission: shows the camera feed in [view] and feeds
 * every camera position to [tracker]. ARCore needs a GL thread to run, which is why the
 * feed is drawn at all (it also helps the user point the phone at something textured).
 *
 * [onFrame] runs on the GL thread at most ~8 times per second with the latest stats.
 */
class ArWalkSession(
    private val activity: Activity,
    private val view: GLSurfaceView,
    private val tracker: WalkTracker,
    private val onFrame: (FrameStats) -> Unit,
) : GLSurfaceView.Renderer {

    /** Low-level ARCore state for the debug panel. */
    data class FrameStats(
        val trackingState: String,
        val failureReason: String,
        val fps: Float,
        val featurePoints: Int,
        val planes: Int,
    )

    private var session: Session? = null
    private val background = CameraBackground()
    private var viewportChanged = false
    private var viewportWidth = 0
    private var viewportHeight = 0
    private var lastStatsAt = 0L
    private var framesSinceStats = 0
    private var featurePoints = 0
    private var planes = 0

    /** Debug: pretend tracking is lost (feeds "not tracking" to the tracker). */
    @Volatile
    var simulateTrackingLoss = false

    /**
     * Creates the ARCore session. Throws (with a readable message) when ARCore is missing,
     * too old, or the device is not supported: the caller falls back to another mission.
     */
    fun create() {
        val newSession = Session(activity)
        newSession.configure(
            Config(newSession).apply {
                focusMode = Config.FocusMode.AUTO
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                lightEstimationMode = Config.LightEstimationMode.DISABLED
            }
        )
        session = newSession
        view.preserveEGLContextOnPause = true
        view.setEGLContextClientVersion(2)
        view.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        view.setRenderer(this)
        view.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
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
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        background.create()
        runCatching { session?.setCameraTextureName(background.textureId) }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewportWidth = width
        viewportHeight = height
        viewportChanged = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        if (viewportChanged) {
            @Suppress("DEPRECATION")
            val rotation = activity.windowManager.defaultDisplay?.rotation ?: Surface.ROTATION_0
            s.setDisplayGeometry(rotation, viewportWidth, viewportHeight)
            viewportChanged = false
        }
        val frame: Frame = try {
            s.setCameraTextureName(background.textureId)
            s.update()
        } catch (e: Exception) {
            return // camera not ready yet / session paused: try again next frame
        }
        background.draw(frame)

        val camera = frame.camera
        val tracking = camera.trackingState == TrackingState.TRACKING && !simulateTrackingLoss
        val pose = camera.pose
        tracker.onPose(pose.tx(), pose.ty(), pose.tz(), frame.timestamp, tracking)

        framesSinceStats++
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastStatsAt
        if (elapsed >= STATS_INTERVAL_MS) {
            runCatching {
                frame.acquirePointCloud().use { featurePoints = it.points.remaining() / 4 }
            }
            planes = s.getAllTrackables(Plane::class.java)
                .count { it.trackingState == TrackingState.TRACKING && it.subsumedBy == null }
            onFrame(
                FrameStats(
                    trackingState = if (simulateTrackingLoss) "SIMULATED LOSS"
                    else camera.trackingState.name,
                    failureReason = camera.trackingFailureReason.name,
                    fps = if (lastStatsAt == 0L) 0f else framesSinceStats * 1000f / elapsed,
                    featurePoints = featurePoints,
                    planes = planes,
                )
            )
            framesSinceStats = 0
            lastStatsAt = now
        }
    }

    /** Draws the camera image full-screen (external OES texture filled by ARCore). */
    private class CameraBackground {
        var textureId = -1
            private set
        private var program = 0
        private var positionAttrib = 0
        private var texCoordAttrib = 0
        private val quadCoords: FloatBuffer = floatBuffer(
            floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        )
        private val quadTexCoords: FloatBuffer = floatBuffer(FloatArray(8))

        fun create() {
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
            GLES20.glBindTexture(target, textureId)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

            program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX))
            GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT))
            GLES20.glLinkProgram(program)
            positionAttrib = GLES20.glGetAttribLocation(program, "a_Position")
            texCoordAttrib = GLES20.glGetAttribLocation(program, "a_TexCoord")
        }

        fun draw(frame: Frame) {
            if (frame.hasDisplayGeometryChanged()) {
                quadCoords.position(0)
                quadTexCoords.position(0)
                frame.transformCoordinates2d(
                    Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quadCoords,
                    Coordinates2d.TEXTURE_NORMALIZED, quadTexCoords
                )
            }
            if (frame.timestamp == 0L) return
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glDepthMask(false)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUseProgram(program)
            quadCoords.position(0)
            quadTexCoords.position(0)
            GLES20.glVertexAttribPointer(positionAttrib, 2, GLES20.GL_FLOAT, false, 0, quadCoords)
            GLES20.glVertexAttribPointer(texCoordAttrib, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)
            GLES20.glEnableVertexAttribArray(positionAttrib)
            GLES20.glEnableVertexAttribArray(texCoordAttrib)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(positionAttrib)
            GLES20.glDisableVertexAttribArray(texCoordAttrib)
            GLES20.glDepthMask(true)
            GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        }

        private fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, source)
            GLES20.glCompileShader(id)
            return id
        }

        companion object {
            private val VERTEX = """
                attribute vec4 a_Position;
                attribute vec2 a_TexCoord;
                varying vec2 v_TexCoord;
                void main() {
                    gl_Position = a_Position;
                    v_TexCoord = a_TexCoord;
                }
            """.trimIndent()
            private val FRAGMENT = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 v_TexCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, v_TexCoord);
                }
            """.trimIndent()

            private fun floatBuffer(values: FloatArray): FloatBuffer =
                ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
                    .asFloatBuffer().apply { put(values); position(0) }
        }
    }

    companion object {
        private const val STATS_INTERVAL_MS = 125L
    }
}
