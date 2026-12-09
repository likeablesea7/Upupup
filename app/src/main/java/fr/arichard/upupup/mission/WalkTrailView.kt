package fr.arichard.upupup.mission

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.max

/**
 * Debug top-down map of the walk (X/Z plane, origin centred, auto-zoom): trail in
 * green, current anchor in orange, segment-threshold ring around it, origin as a cross
 * and, in NET mode, the goal radius around the origin.
 */
class WalkTrailView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var snapshot: WalkTracker.Snapshot? = null
    private var goalMeters = 0f

    private val density = resources.displayMetrics.density
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 255, 255, 255); strokeWidth = density
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(102, 255, 153); style = Paint.Style.STROKE; strokeWidth = 2 * density
    }
    private val anchorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 143, 46) }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(160, 255, 143, 46); style = Paint.Style.STROKE; strokeWidth = density
    }
    private val goalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(160, 0, 229, 255); style = Paint.Style.STROKE; strokeWidth = density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 255, 255, 255); textSize = 10 * density
    }
    private val path = Path()

    fun update(snapshot: WalkTracker.Snapshot, goalMeters: Float) {
        this.snapshot = snapshot
        this.goalMeters = goalMeters
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.argb(120, 0, 0, 0))
        val s = snapshot ?: return
        val origin = s.origin ?: run {
            canvas.drawText("waiting for tracking…", 8 * density, 16 * density, textPaint)
            return
        }
        // Zoom so the whole trail (and the NET goal ring) fits, at least ±1.5 m.
        var extent = 1.5f
        s.trail.forEach {
            extent = max(extent, max(abs(it.x - origin.x), abs(it.z - origin.z)))
        }
        if (s.tuning.mode == WalkMode.NET) extent = max(extent, goalMeters)
        extent *= 1.1f
        val cx = width / 2f
        val cy = height / 2f
        val scale = minOf(width, height) / 2f / extent
        fun sx(x: Float) = cx + (x - origin.x) * scale
        fun sy(z: Float) = cy + (z - origin.z) * scale

        // 1 m grid
        var m = 1f
        while (m <= extent) {
            canvas.drawCircle(cx, cy, m * scale, grid)
            m += 1f
        }
        canvas.drawLine(cx - 6 * density, cy, cx + 6 * density, cy, grid)
        canvas.drawLine(cx, cy - 6 * density, cx, cy + 6 * density, grid)
        if (s.tuning.mode == WalkMode.NET && goalMeters > 0f) {
            canvas.drawCircle(cx, cy, goalMeters * scale, goalPaint)
        }

        path.reset()
        s.trail.forEachIndexed { i, p ->
            if (i == 0) path.moveTo(sx(p.x), sy(p.z)) else path.lineTo(sx(p.x), sy(p.z))
        }
        canvas.drawPath(path, trailPaint)

        s.anchor?.let {
            canvas.drawCircle(sx(it.x), sy(it.z), 4 * density, anchorPaint)
            if (s.tuning.mode == WalkMode.PATH) {
                canvas.drawCircle(sx(it.x), sy(it.z), s.tuning.segmentMeters * scale, ringPaint)
            }
        }
        s.trail.lastOrNull()?.let {
            canvas.drawCircle(sx(it.x), sy(it.z), 3 * density, trailPaint)
        }
        canvas.drawText("±%.1f m".format(extent), 6 * density, height - 6 * density, textPaint)
    }
}
