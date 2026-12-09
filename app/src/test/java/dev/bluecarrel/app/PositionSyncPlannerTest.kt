package dev.bluecarrel.app

import dev.bluecarrel.app.data.PositionSyncPlanner
import dev.bluecarrel.app.data.Progress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PositionSyncPlannerTest {

    private val t0 = 1_750_000_000L

    private fun progressJson(
        pct: Float,
        setAt: Long,
        spine: Int? = null,
        spineFrac: Float? = null,
        spineCount: Int? = null,
        src: String = "app",
    ): Progress {
        val parts = mutableListOf("\"src\":\"$src\"", "\"set_at\":$setAt")
        if (spine != null && spineCount != null) {
            parts.add("\"spine\":$spine")
            parts.add("\"spine_frac\":${spineFrac ?: 0f}")
            parts.add("\"spine_n\":$spineCount")
        }
        return Progress(
            document = "doc",
            percentage = pct,
            device = "Bluecarrel",
            timestamp = setAt,
            raw = "{${parts.joinToString(",")}}",
        )
    }

    @Test
    fun deviceUnopened_pushesServerForwardJump() {
        val device = PositionSyncPlanner.DevicePosition("book.epub", null, 0L, 0f)
        val remote = progressJson(pct = 0.42f, setAt = t0, spine = 5, spineFrac = 0.25f, spineCount = 20)

        val plan = PositionSyncPlanner.plan(device, remote, localApp = null, isStartFresh = false, nowEpochSec = t0 + 10)

        assertNotNull(plan.pushToDevice)
        assertEquals(0.42f, plan.pushToDevice!!.percent, 0.0001f)
        assertEquals(5, plan.pushToDevice!!.spine)
        assertEquals(20, plan.pushToDevice!!.spineCount)
        assertEquals(0.25f, plan.pushToDevice!!.spineFrac!!, 0.0001f)
        assertNull(plan.pushToServer)
    }

    @Test
    fun deviceBehind_serverNewer_pushesForwardOnly() {
        val device = PositionSyncPlanner.DevicePosition("book.epub", "ch2", t0, 0.20f)
        val remote = progressJson(pct = 0.55f, setAt = t0 + 60, spine = 8, spineFrac = 0.5f, spineCount = 16)

        val plan = PositionSyncPlanner.plan(device, remote, localApp = null, isStartFresh = false, nowEpochSec = t0 + 120)

        assertNotNull(plan.pushToDevice)
        assertEquals(0.55f, plan.pushToDevice!!.percent, 0.0001f)
        assertTrue(plan.pushToDevice!!.timestamp > device.savedAt)
        assertNull(plan.pushToServer)
        assertTrue(plan.skippedOlder)
    }

    @Test
    fun deviceAhead_serverNewerButBehind_neverPushesBackwards() {
        val device = PositionSyncPlanner.DevicePosition("book.epub", "ch9", t0, 0.65f)
        val remote = progressJson(pct = 0.30f, setAt = t0 + 100, spine = 3, spineFrac = 0.1f, spineCount = 12)

        val plan = PositionSyncPlanner.plan(device, remote, localApp = null, isStartFresh = false, nowEpochSec = t0 + 200)

        assertNull("Must never push a backwards position to the reader", plan.pushToDevice)
        assertNull(plan.pushToServer)
    }

    @Test
    fun deviceAheadAndNewer_pushesToServerOnly() {
        val device = PositionSyncPlanner.DevicePosition("book.epub", "ch10", t0 + 200, 0.72f)
        val remote = progressJson(pct = 0.40f, setAt = t0, spine = 4, spineFrac = 0.0f, spineCount = 12)

        val plan = PositionSyncPlanner.plan(device, remote, localApp = null, isStartFresh = false, nowEpochSec = t0 + 300)

        assertNull(plan.pushToDevice)
        assertNotNull(plan.pushToServer)
        assertEquals(0.72f, plan.pushToServer!!.percent, 0.0001f)
        assertEquals("reader", plan.pushToServer!!.source)
    }

    @Test
    fun deviceNewerButBehindServer_neverRevertsServerOrDevice() {
        val device = PositionSyncPlanner.DevicePosition("book.epub", "ch2", t0 + 200, 0.15f)
        val remote = progressJson(pct = 0.50f, setAt = t0)

        val plan = PositionSyncPlanner.plan(device, remote, localApp = null, isStartFresh = false, nowEpochSec = t0 + 300)

        // Device savedAt is newer than server, so neither pushes backwards.
        assertNull(plan.pushToDevice)
        assertNull(plan.pushToServer)
        assertTrue(plan.skippedNotAhead)
    }

    @Test
    fun phoneAppAheadOfBoth_pushesToDeviceAndServer() {
        val device = PositionSyncPlanner.DevicePosition("book.epub", "ch2", t0, 0.20f)
        val remote = progressJson(pct = 0.25f, setAt = t0 + 10)
        val app = PositionSyncPlanner.LocalAppPosition(
            spine = 6,
            spineCount = 10,
            spineFrac = 0.4f,
            percent = 0.64f,
            setAt = t0 + 50,
        )

        val plan = PositionSyncPlanner.plan(device, remote, localApp = app, isStartFresh = false, nowEpochSec = t0 + 60)

        assertNotNull(plan.pushToDevice)
        assertEquals(0.64f, plan.pushToDevice!!.percent, 0.0001f)
        assertEquals(6, plan.pushToDevice!!.spine)
        assertNotNull(plan.pushToServer)
        assertEquals("app", plan.pushToServer!!.source)
        assertEquals(0.64f, plan.pushToServer!!.percent, 0.0001f)
        assertEquals(6, plan.pushToServer!!.spine)
        assertEquals(10, plan.pushToServer!!.spineCount)
    }

    @Test
    fun startFresh_suppressesPushWhileUnopened_andForgetsOnceDeviceReads() {
        val remote = progressJson(pct = 0.80f, setAt = t0)

        val unopened = PositionSyncPlanner.DevicePosition("book.epub", null, 0L, 0f)
        val p1 = PositionSyncPlanner.plan(unopened, remote, localApp = null, isStartFresh = true, nowEpochSec = t0 + 50)
        assertNull(p1.pushToDevice)
        assertFalse(p1.forgetStartFresh)

        val started = PositionSyncPlanner.DevicePosition("book.epub", "ch1", t0 + 60, 0.05f)
        val p2 = PositionSyncPlanner.plan(started, remote, localApp = null, isStartFresh = true, nowEpochSec = t0 + 70)
        assertNull(p2.pushToDevice)
        assertTrue(p2.forgetStartFresh)
    }

    @Test
    fun quantize_ignoresTinyFloatNoise() {
        val device = PositionSyncPlanner.DevicePosition("book.epub", "ch4", t0, 0.50001f)
        val remote = progressJson(pct = 0.50004f, setAt = t0 + 10)

        val plan = PositionSyncPlanner.plan(device, remote, localApp = null, isStartFresh = false, nowEpochSec = t0 + 20)

        assertNull("Basis-point equal percentage must not trigger a jump", plan.pushToDevice)
    }
}
