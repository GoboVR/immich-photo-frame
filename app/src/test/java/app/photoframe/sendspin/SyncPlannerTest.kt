package app.photoframe.sendspin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPlannerTest {
    private val rate = 48_000

    @Test fun padsWhenEarlyAndDropsWhenLate() {
        assertEquals(SyncPlanner.Action.Pad(480), SyncPlanner(rate).plan(-10_000, 960))
        assertEquals(SyncPlanner.Action.Drop(480), SyncPlanner(rate).plan(10_000, 960))
        assertEquals(SyncPlanner.Action.Drop(960), SyncPlanner(rate).plan(500_000, 960))
    }

    @Test fun nudgesSmallErrorsOnceLocked() {
        val planner = SyncPlanner(rate)
        assertEquals(SyncPlanner.Action.Play(0), planner.plan(0, 960))
        val late = (1..50).map { planner.plan(2_000, 960) }.last() as SyncPlanner.Action.Play
        assertEquals(1, late.adjust)
    }

    @Test fun convergesOnADriftingClock() {
        val planner = SyncPlanner(rate)
        var error = 0.0
        repeat(5_000) {
            // 100 ppm faster than the server over a 20 ms chunk, then apply the correction.
            error += 2.0
            val action = planner.plan(error.toLong(), 960) as SyncPlanner.Action.Play
            error -= action.adjust * 1_000_000.0 / rate
        }
        assertTrue("error was $error", kotlin.math.abs(error) < 1_000)
    }

    @Test fun resizesByWholeFrames() {
        val pcm = ByteArray(400) { it.toByte() }
        assertEquals(396, SyncPlanner.resize(pcm, 4, 1).size)
        assertEquals(404, SyncPlanner.resize(pcm, 4, -1).size)
        assertTrue(SyncPlanner.resize(pcm, 4, 0) === pcm)
    }
}
