package fr.arichard.upupup.mission

import kotlin.math.hypot
import kotlin.math.max

/** How walked distance is measured from the AR camera positions. */
enum class WalkMode {
    /**
     * Odometer: distance only counts once the phone has moved [WalkTuning.segmentMeters]
     * horizontally from the last counted point, so back-and-forth shaking or arm waving
     * shorter than that adds nothing. Works in small rooms (you can walk in loops).
     */
    PATH,

    /** Straight-line distance from the starting point (the farthest you got counts). */
    NET,
}

/** Tunable thresholds of the walk mission; editable live from the debug panel. */
data class WalkTuning(
    val mode: WalkMode = WalkMode.PATH,
    /** PATH mode: horizontal movement needed before a segment counts. */
    val segmentMeters: Float = 0.6f,
    /** Faster horizontal movement than this is an AR glitch (re-localisation jump). */
    val maxSpeedMps: Float = 3.0f,
)

/**
 * Turns ARCore camera positions (world space, metres, Y = up against gravity) into
 * walked distance. Only horizontal (X/Z) movement counts, so lifting or shaking the phone
 * up and down is ignored, and small horizontal wiggles never reach a segment.
 *
 * Pure logic, unit-tested; thread-safe because the GL thread feeds it while the UI
 * thread reads it and pushes debug controls.
 */
class WalkTracker(tuning: WalkTuning = WalkTuning()) {

    data class Point(val x: Float, val z: Float)

    /** Everything the debug panel shows, copied atomically. */
    data class Snapshot(
        val tuning: WalkTuning,
        val tracking: Boolean,
        val position: FloatArray?,
        val pathMeters: Float,
        val netMeters: Float,
        val maxNetMeters: Float,
        val simulatedMeters: Float,
        val progressMeters: Float,
        val pendingMeters: Float,
        val segments: Int,
        val rejectedJumps: Int,
        val trackingLosses: Int,
        val lastSpeedMps: Float,
        val origin: Point?,
        val anchor: Point?,
        val trail: List<Point>,
    )

    var tuning: WalkTuning = tuning
        @Synchronized get
        @Synchronized set

    private var origin: Point? = null
    private var anchor: Point? = null
    private var last: Point? = null
    private var lastPosition: FloatArray? = null
    private var lastNanos = 0L
    private var tracking = false
    private var pathMeters = 0f
    private var netMeters = 0f
    private var maxNetMeters = 0f
    private var simulatedMeters = 0f
    private var segments = 0
    private var rejectedJumps = 0
    private var trackingLosses = 0
    private var lastSpeed = 0f
    private val trail = ArrayList<Point>()

    /** Feeds one AR frame. [isTracking] false = ARCore lost the world (re-anchor later). */
    @Synchronized
    fun onPose(x: Float, y: Float, z: Float, timestampNanos: Long, isTracking: Boolean) {
        if (!isTracking) {
            if (tracking) trackingLosses++
            tracking = false
            // The world may shift when tracking comes back: never bridge the gap.
            anchor = null
            last = null
            return
        }
        tracking = true
        lastPosition = floatArrayOf(x, y, z)
        val p = Point(x, z)
        if (origin == null) origin = p
        val previous = last
        if (anchor == null || previous == null) {
            anchor = p
            last = p
            lastNanos = timestampNanos
            addTrail(p)
            return
        }
        val dt = (timestampNanos - lastNanos) / 1e9f
        val step = dist(p, previous)
        if (dt > 0f) lastSpeed = step / dt
        if (dt > 0f && step > JUMP_MIN_METERS && step / dt > tuning.maxSpeedMps) {
            rejectedJumps++
            anchor = p
            last = p
            lastNanos = timestampNanos
            return
        }
        last = p
        lastNanos = timestampNanos
        addTrail(p)

        netMeters = dist(p, origin!!)
        maxNetMeters = max(maxNetMeters, netMeters)
        val fromAnchor = dist(p, anchor!!)
        if (fromAnchor >= tuning.segmentMeters) {
            pathMeters += fromAnchor
            segments++
            anchor = p
        }
    }

    @Synchronized
    fun progressMeters(): Float = simulatedMeters + when (tuning.mode) {
        WalkMode.PATH -> pathMeters
        WalkMode.NET -> maxNetMeters
    }

    /** Debug: pretend the user walked [meters] more. */
    @Synchronized
    fun simulate(meters: Float) {
        simulatedMeters += meters
    }

    /** Debug: start over from the current spot. */
    @Synchronized
    fun reset() {
        origin = null
        anchor = null
        last = null
        pathMeters = 0f
        netMeters = 0f
        maxNetMeters = 0f
        simulatedMeters = 0f
        segments = 0
        rejectedJumps = 0
        trackingLosses = 0
        trail.clear()
    }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(
        tuning = tuning,
        tracking = tracking,
        position = lastPosition?.copyOf(),
        pathMeters = pathMeters,
        netMeters = netMeters,
        maxNetMeters = maxNetMeters,
        simulatedMeters = simulatedMeters,
        progressMeters = progressMeters(),
        pendingMeters = if (anchor != null && last != null) dist(last!!, anchor!!) else 0f,
        segments = segments,
        rejectedJumps = rejectedJumps,
        trackingLosses = trackingLosses,
        lastSpeedMps = lastSpeed,
        origin = origin,
        anchor = anchor,
        trail = ArrayList(trail),
    )

    private fun addTrail(p: Point) {
        val tail = trail.lastOrNull()
        if (tail == null || dist(tail, p) >= TRAIL_SPACING_METERS) {
            trail.add(p)
            if (trail.size > MAX_TRAIL_POINTS) trail.removeAt(0)
        }
    }

    private fun dist(a: Point, b: Point): Float = hypot(a.x - b.x, a.z - b.z)

    companion object {
        /** Below this a "fast" frame-to-frame move is just noise, not a jump. */
        private const val JUMP_MIN_METERS = 0.15f
        private const val TRAIL_SPACING_METERS = 0.05f
        private const val MAX_TRAIL_POINTS = 600

        /** Selectable goals in the editor, in metres. */
        val DISTANCES = listOf(1, 3, 5, 10)
        const val DEFAULT_DISTANCE = 3
    }
}
