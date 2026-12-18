package com.geostamp.camera

import com.geostamp.camera.processing.ColorLook
import com.geostamp.camera.processing.ColorRecipe
import com.geostamp.camera.processing.Cube
import com.geostamp.camera.processing.LookPreset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ColorLookTest {

    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private fun ch(p: Int, s: Int) = (p shr s) and 0xFF

    private fun cubeText(size: Int, f: (Float, Float, Float) -> Triple<Float, Float, Float>) = buildString {
        appendLine("# test")
        appendLine("TITLE \"Swap\"")
        appendLine("LUT_3D_SIZE $size")
        for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
            val (x, y, z) = f(r / (size - 1f), g / (size - 1f), b / (size - 1f))
            appendLine("$x $y $z")
        }
    }

    @Test
    fun parsesCubeAndSamples() {
        // Swaps red and blue.
        val cube = Cube.parse(cubeText(5) { r, g, b -> Triple(b, g, r) }.reader())
        assertEquals(5, cube.size)
        assertEquals("Swap", cube.title)
        val out = FloatArray(3)
        cube.sample(0.9f, 0.3f, 0.1f, out)
        assertArrayEquals(floatArrayOf(0.1f, 0.3f, 0.9f), out, 1e-5f)
    }

    @Test
    fun rejectsBadCubes() {
        val noSize = runCatching { Cube.parse("0 0 0\n1 1 1\n".reader()) }
        assertTrue(noSize.isFailure)
        val short = runCatching { Cube.parse("LUT_3D_SIZE 2\n0 0 0\n".reader()) }
        assertTrue(short.isFailure)
        val oneD = runCatching { Cube.parse("LUT_1D_SIZE 2\n0 0 0\n1 1 1\n".reader()) }
        assertTrue(oneD.isFailure)
    }

    @Test
    fun domainIsNormalised() {
        val text = "LUT_3D_SIZE 2\nDOMAIN_MIN 0 0 0\nDOMAIN_MAX 2 2 2\n" +
            (0 until 8).joinToString("\n") { i -> "${(i and 1) * 2} ${(i shr 1 and 1) * 2} ${(i shr 2 and 1) * 2}" }
        val cube = Cube.parse(text.reader())
        val out = FloatArray(3)
        cube.sample(0.5f, 0.25f, 1f, out)
        assertArrayEquals(floatArrayOf(0.5f, 0.25f, 1f), out, 1e-5f)
    }

    @Test
    fun neutralLookChangesNothing() {
        val px = IntArray(64) { argb(it * 4, 255 - it * 4, 100) }
        val before = px.copyOf()
        ColorLook.apply(px, 8, 8, LookPreset.NATURAL.recipe, null, 1f)
        assertArrayEquals(before, px)
        assertFalse(ColorLook.isActive(ColorRecipe(contrast = 0.5f), null, 0f))
    }

    @Test
    fun monoRemovesColour() {
        val px = IntArray(16) { argb(200, 40, 90) }
        ColorLook.apply(px, 4, 4, LookPreset.MONO.recipe, null, 1f)
        val p = px[5]
        assertTrue(abs(ch(p, 16) - ch(p, 8)) <= 2 && abs(ch(p, 8) - ch(p, 0)) <= 2)
    }

    @Test
    fun warmthWarms() {
        val px = IntArray(4) { argb(128, 128, 128) }
        ColorLook.apply(px, 2, 2, ColorRecipe(warmth = 0.8f), null, 1f)
        assertTrue(ch(px[0], 16) > 128 && ch(px[0], 0) < 128)
    }

    @Test
    fun strengthBlendsTowardsOriginal() {
        val swap = Cube.parse(cubeText(9) { r, g, b -> Triple(b, g, r) }.reader())
        val full = intArrayOf(argb(200, 100, 20))
        val half = full.copyOf()
        ColorLook.apply(full, 1, 1, ColorRecipe(), swap, 1f)
        ColorLook.apply(half, 1, 1, ColorRecipe(), swap, 0.5f)
        assertTrue(abs(ch(full[0], 16) - 20) <= 2)
        assertTrue(abs(ch(half[0], 16) - 110) <= 3)
    }

    @Test
    fun vignetteDarkensCornersOnly() {
        val w = 41
        val h = 31
        val px = IntArray(w * h) { argb(200, 200, 200) }
        ColorLook.apply(px, w, h, ColorRecipe(vignette = 1f), null, 1f)
        assertEquals(200, ch(px[(h / 2) * w + w / 2], 16))
        assertTrue(ch(px[0], 16) < 120)
    }

    @Test
    fun previewMatrixMatchesToneForMidColours() {
        val recipe = ColorRecipe(contrast = 0.3f, saturation = 0.4f, warmth = 0.3f)
        val m = ColorLook.previewMatrix(recipe, 1f)
        val rgb = floatArrayOf(0.6f, 0.4f, 0.3f)
        val exact = rgb.copyOf().also { ColorLook.tone(it, recipe) }
        for (row in 0 until 3) {
            val v = (m[row * 5] * rgb[0] * 255 + m[row * 5 + 1] * rgb[1] * 255 + m[row * 5 + 2] * rgb[2] * 255 + m[row * 5 + 4]) / 255f
            assertEquals(exact[row], v.coerceIn(0f, 1f), 0.03f)
        }
    }

    @Test
    fun recipesAddAndClamp() {
        val r = ColorRecipe(contrast = 0.8f, grain = 0.9f) + ColorRecipe(contrast = 0.5f, grain = 0.5f)
        assertEquals(1f, r.contrast, 0f)
        assertEquals(1f, r.grain, 0f)
    }
}
