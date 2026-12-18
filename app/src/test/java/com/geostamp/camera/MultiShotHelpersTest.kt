package com.geostamp.camera

import com.geostamp.camera.processing.LoudNoiseTrigger
import com.geostamp.camera.processing.MultiShot
import com.geostamp.camera.processing.MultiShotMode
import com.geostamp.camera.processing.TiltSensor
import com.geostamp.camera.ui.CameraCycles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiShotHelpersTest {

    @Test
    fun bracketIsNormalThenMinusAndPlusTwoEv() {
        assertEquals(listOf(0, -6, 6), MultiShot.bracketIndices(1f / 3f, -12, 12, 0))
        assertEquals(listOf(0, -4, 4), MultiShot.bracketIndices(0.5f, -4, 4, 0))
        // Clamped to what the camera allows.
        assertEquals(listOf(3, -3, 4), MultiShot.bracketIndices(1f / 3f, -4, 4, 3))
    }

    @Test
    fun multiShotCycles() {
        var m = MultiShotMode.OFF
        m = CameraCycles.nextMultiShot(m); assertEquals(MultiShotMode.HDR_MERGE, m)
        m = CameraCycles.nextMultiShot(m); assertEquals(MultiShotMode.NIGHT_STACK, m)
        m = CameraCycles.nextMultiShot(m); assertEquals(MultiShotMode.OFF, m)
    }

    @Test
    fun rollFromGravity() {
        assertEquals(0f, TiltSensor.rollFromGravity(0f, 9.8f), 1e-3f)
        assertEquals(0f, TiltSensor.rollFromGravity(9.8f, 0f), 1e-3f)
        // Turned a little clockwise: gravity's x part goes negative.
        val r = TiltSensor.rollFromGravity(-0.854f, 9.763f)
        assertEquals(-5f, r, 0.1f)
    }

    @Test
    fun clapFiresOnceThenCoolsDown() {
        val d = LoudNoiseTrigger.Detector()
        var t = 0L
        repeat(20) { assertFalse(d.feed(0.02f, t)); t += 50 }
        assertTrue(d.feed(0.8f, t)); t += 50
        assertFalse(d.feed(0.8f, t)); t += 3000
        repeat(10) { d.feed(0.02f, t); t += 50 }
        assertTrue(d.feed(0.8f, t))
    }

    @Test
    fun steadyLoudNoiseDoesNotKeepFiring() {
        val d = LoudNoiseTrigger.Detector()
        var t = 0L
        var fires = 0
        repeat(400) { if (d.feed(0.5f, t)) fires++; t += 50 }
        assertTrue("fires=$fires", fires <= 1)
    }
}
