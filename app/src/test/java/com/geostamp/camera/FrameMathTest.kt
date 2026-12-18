package com.geostamp.camera

import com.geostamp.camera.processing.FrameMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class FrameMathTest {

    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private fun red(p: Int) = (p shr 16) and 0xFF

    /** A textured test scene: smooth gradients plus blocks, so alignment has edges to lock on to. */
    private fun scene(w: Int, h: Int, seed: Int = 1): IntArray {
        val rnd = Random(seed)
        val blocks = List(40) { IntArray(4).apply { this[0] = rnd.nextInt(w); this[1] = rnd.nextInt(h); this[2] = 10 + rnd.nextInt(40); this[3] = rnd.nextInt(256) } }
        return IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            var v = (x * 255 / w + y * 128 / h) / 2
            for (b in blocks) if (x in b[0] until b[0] + b[2] && y in b[1] until b[1] + b[2]) v = b[3]
            argb(v, v, v)
        }
    }

    /** [src] moved so that out(x, y) = src(x - dx, y - dy). */
    private fun shifted(src: IntArray, w: Int, h: Int, dx: Int, dy: Int) = IntArray(w * h) { i ->
        val x = (i % w - dx).coerceIn(0, w - 1)
        val y = (i / w - dy).coerceIn(0, h - 1)
        src[y * w + x]
    }

    private fun scaled(src: IntArray, f: Float) = IntArray(src.size) { i ->
        val v = (red(src[i]) * f).toInt().coerceIn(0, 255)
        argb(v, v, v)
    }

    @Test
    fun alignFindsTranslation() {
        val w = 320
        val h = 240
        val ref = scene(w, h)
        val moved = shifted(ref, w, h, 7, -5)
        val (dx, dy) = FrameMath.align(FrameMath.grayDownscaled(ref, w, h, 1), FrameMath.grayDownscaled(moved, w, h, 1))
        assertEquals(7, dx)
        assertEquals(-5, dy)
    }

    @Test
    fun alignWorksAcrossExposures() {
        val w = 320
        val h = 240
        val ref = scene(w, h, seed = 3)
        val darkMoved = scaled(shifted(ref, w, h, -4, 3), 0.45f)
        val (dx, dy) = FrameMath.align(FrameMath.grayDownscaled(ref, w, h, 1), FrameMath.grayDownscaled(darkMoved, w, h, 1))
        assertTrue("dx=$dx", abs(dx - -4) <= 1)
        assertTrue("dy=$dy", abs(dy - 3) <= 1)
    }

    @Test
    fun stackAveragesNoiseAndRejectsGhosts() {
        val w = 64
        val h = 64
        val rnd = Random(7)
        fun noisy() = IntArray(w * h) { val v = (128 + rnd.nextInt(-10, 11)).coerceIn(0, 255); argb(v, v, v) }
        val ref = noisy()
        val stack = FrameMath.Stack(ref.copyOf(), w, h)
        repeat(5) { stack.add(noisy(), 0, 0) }
        // A frame where something bright passed through the top-left corner.
        val ghost = noisy().also { for (y in 0 until 8) for (x in 0 until 8) it[y * w + x] = argb(255, 255, 255) }
        stack.add(ghost, 0, 0)
        val out = stack.result()
        fun spread(a: IntArray) = a.drop(w * 16).map { red(it) }.let { v -> val m = v.average(); v.sumOf { (it - m) * (it - m) } / v.size }
        assertTrue("averaging should cut noise", spread(out) < spread(ref) / 3)
        assertTrue("ghost must not show", red(out[0]) < 160)
        assertEquals(7, stack.frames)
    }

    @Test
    fun fusionPrefersWellExposedFrame() {
        val w = 64
        val h = 64
        val dark = IntArray(w * h) { argb(10, 10, 10) }
        val mid = IntArray(w * h) { argb(130, 120, 110) }
        val bright = IntArray(w * h) { argb(250, 250, 250) }
        val frames = listOf(mid, dark, bright)
        val weights = frames.map { FrameMath.fusionWeights(it, w, h, 8) }
        FrameMath.normalizeWeights(weights)
        val fusion = FrameMath.Fusion(w, h)
        frames.forEachIndexed { i, f -> fusion.add(f, weights[i]) }
        val out = fusion.result()
        assertTrue(abs(red(out[w * 32 + 32]) - 130) < 15)
    }

    @Test
    fun fusionWeightsSumToOne() {
        val w = 64
        val h = 48
        val a = scene(w, h, 1)
        val maps = listOf(FrameMath.fusionWeights(a, w, h, 8), FrameMath.fusionWeights(scaled(a, 0.3f), w, h, 8))
        FrameMath.normalizeWeights(maps)
        for (i in maps[0].wt.indices) assertEquals(1f, maps[0].wt[i] + maps[1].wt[i], 1e-4f)
    }

    @Test
    fun levelCropScale() {
        assertEquals(1f, FrameMath.levelCropScale(4000, 3000, 0f), 1e-6f)
        val s = FrameMath.levelCropScale(4000, 3000, 5f)
        assertTrue(s in 0.85f..0.95f)
        // The kept rectangle's corners stay inside the turned photo.
        val t = Math.toRadians(5.0)
        val hw = 4000 * s / 2
        val hh = 3000 * s / 2
        val x = hw * kotlin.math.cos(t) + hh * kotlin.math.sin(t)
        val y = hw * kotlin.math.sin(t) + hh * kotlin.math.cos(t)
        assertTrue(x <= 2000.01 && y <= 1500.01)
        assertEquals(s, FrameMath.levelCropScale(4000, 3000, -5f), 1e-6f)
    }

    @Test
    fun levelOnlyForSmallTilts() {
        assertFalse(FrameMath.shouldLevel(null))
        assertFalse(FrameMath.shouldLevel(0.1f))
        assertTrue(FrameMath.shouldLevel(3f))
        assertTrue(FrameMath.shouldLevel(-12f))
        assertFalse(FrameMath.shouldLevel(40f))
    }
}
