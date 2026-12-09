package fr.arichard.upupup

import fr.arichard.upupup.mission.WalkMode
import fr.arichard.upupup.mission.WalkTracker
import fr.arichard.upupup.mission.WalkTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class WalkTrackerTest {

    private val frameNanos = 33_333_333L // 30 fps

    /** Feeds positions at 30 fps; returns the next timestamp. */
    private fun WalkTracker.feed(
        points: List<Triple<Float, Float, Float>>, start: Long = 0L, tracking: Boolean = true,
    ): Long {
        var t = start
        points.forEach { (x, y, z) ->
            onPose(x, y, z, t, tracking)
            t += frameNanos
        }
        return t
    }

    /** Straight walk along X at 1 m/s. */
    private fun walk(fromX: Float, meters: Float): List<Triple<Float, Float, Float>> {
        val frames = (meters * 30).toInt()
        return (0..frames).map { Triple(fromX + it / 30f, 0f, 0f) }
    }

    @Test
    fun `shaking in place counts nothing`() {
        val tracker = WalkTracker()
        // ±25 cm horizontal and ±40 cm vertical shake at 3 Hz for 20 s.
        val shake = (0 until 600).map {
            val s = sin(it * 2 * Math.PI * 3 / 30).toFloat()
            Triple(0.25f * s, 0.4f * s, 0.1f * s)
        }
        tracker.feed(shake)
        assertEquals(0f, tracker.progressMeters(), 0.001f)
    }

    @Test
    fun `vertical movement is ignored`() {
        val tracker = WalkTracker()
        tracker.feed((0..90).map { Triple(0f, it / 30f, 0f) }) // phone lifted 3 m
        assertEquals(0f, tracker.progressMeters(), 0.001f)
    }

    @Test
    fun `walking straight counts the distance in path mode`() {
        val tracker = WalkTracker()
        tracker.feed(walk(0f, 3f))
        // Only whole segments count: within one segment of the real distance.
        val progress = tracker.progressMeters()
        assertTrue("progress $progress", progress in 2.4f..3.0f)
    }

    @Test
    fun `walking back and forth keeps adding in path mode but not in net mode`() {
        val path = WalkTracker()
        val there = walk(0f, 2f)
        val back = there.reversed()
        val loop = there + back + there + back
        path.feed(loop)
        assertTrue(path.progressMeters() > 6f)

        val net = WalkTracker(WalkTuning(mode = WalkMode.NET))
        net.feed(loop)
        assertEquals(2f, net.progressMeters(), 0.05f)
    }

    @Test
    fun `a tracking jump is rejected instead of counted`() {
        val tracker = WalkTracker()
        var t = tracker.feed(walk(0f, 0.3f))
        // Relocalisation teleports the camera 5 m in one frame.
        t = tracker.feed(listOf(Triple(5.3f, 0f, 0f)), t)
        tracker.feed(walk(5.3f, 0.3f), t)
        assertEquals(1, tracker.snapshot().rejectedJumps)
        assertEquals(0f, tracker.progressMeters(), 0.001f)
    }

    @Test
    fun `losing tracking never bridges the gap`() {
        val tracker = WalkTracker()
        var t = tracker.feed(walk(0f, 0.5f))
        t = tracker.feed(listOf(Triple(0.5f, 0f, 0f)), t, tracking = false)
        tracker.feed(walk(4f, 0.4f), t) // world came back shifted
        assertEquals(1, tracker.snapshot().trackingLosses)
        assertEquals(0f, tracker.progressMeters(), 0.001f)
    }

    @Test
    fun `simulate and reset`() {
        val tracker = WalkTracker()
        tracker.simulate(0.5f)
        tracker.simulate(0.5f)
        assertEquals(1f, tracker.progressMeters(), 0.001f)
        tracker.reset()
        assertEquals(0f, tracker.progressMeters(), 0.001f)
    }
}
