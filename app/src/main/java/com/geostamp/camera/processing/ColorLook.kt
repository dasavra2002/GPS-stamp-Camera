package com.geostamp.camera.processing

import com.geostamp.camera.data.Labeled
import java.io.Reader
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Colour adjustments for a look, each from −1 to 1 (fade, vignette and grain from 0 to 1).
 * The set follows the "colour recipe" idea of cameras like PhotonCamera; the maths is our own.
 */
data class ColorRecipe(
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val saturation: Float = 0f,
    val warmth: Float = 0f,
    val tint: Float = 0f,
    val fade: Float = 0f,
    val vignette: Float = 0f,
    val grain: Float = 0f,
) {
    val isNeutral get() = this == ColorRecipe()

    /** The tone and colour part, without the vignette and grain that depend on position. */
    val hasTone get() = copy(vignette = 0f, grain = 0f) != ColorRecipe()

    operator fun plus(o: ColorRecipe) = ColorRecipe(
        exposure + o.exposure, contrast + o.contrast, saturation + o.saturation, warmth + o.warmth,
        tint + o.tint, fade + o.fade, vignette + o.vignette, grain + o.grain,
    ).clamped()

    fun clamped() = ColorRecipe(
        exposure.coerceIn(-1f, 1f), contrast.coerceIn(-1f, 1f), saturation.coerceIn(-1f, 1f), warmth.coerceIn(-1f, 1f),
        tint.coerceIn(-1f, 1f), fade.coerceIn(0f, 1f), vignette.coerceIn(0f, 1f), grain.coerceIn(0f, 1f),
    )
}

/** Built-in looks. [CUSTOM_LUT] uses a .cube file the user imported. */
enum class LookPreset(override val label: String, val recipe: ColorRecipe) : Labeled {
    NATURAL("Natural", ColorRecipe()),
    VIVID("Vivid", ColorRecipe(contrast = 0.15f, saturation = 0.35f)),
    WARM("Warm", ColorRecipe(contrast = 0.05f, saturation = 0.1f, warmth = 0.4f)),
    COOL("Cool", ColorRecipe(warmth = -0.35f, tint = 0.05f)),
    MONO("Mono", ColorRecipe(contrast = 0.25f, saturation = -1f)),
    FILM("Film", ColorRecipe(contrast = -0.05f, saturation = -0.15f, warmth = 0.15f, fade = 0.5f, grain = 0.35f, vignette = 0.25f)),
    PUNCH("High contrast", ColorRecipe(contrast = 0.45f, saturation = 0.15f, vignette = 0.3f)),
    CUSTOM_LUT("Custom LUT", ColorRecipe()),
}

/** A 3D colour lookup table: [size]³ RGB entries, red changing fastest (the .cube order), values 0–1. */
class Cube(val size: Int, val data: FloatArray, val title: String = "") {
    init {
        require(size in 2..65) { "LUT size must be 2–65" }
        require(data.size == size * size * size * 3) { "LUT has ${data.size / 3} entries, expected ${size * size * size}" }
    }

    /** Trilinear lookup of (r, g, b) in 0–1, written to [out]. */
    fun sample(r: Float, g: Float, b: Float, out: FloatArray) {
        val n = size - 1
        val fr = r.coerceIn(0f, 1f) * n
        val fg = g.coerceIn(0f, 1f) * n
        val fb = b.coerceIn(0f, 1f) * n
        val r0 = min(fr.toInt(), n - 1)
        val g0 = min(fg.toInt(), n - 1)
        val b0 = min(fb.toInt(), n - 1)
        val tr = fr - r0
        val tg = fg - g0
        val tb = fb - b0
        for (c in 0 until 3) {
            fun at(ri: Int, gi: Int, bi: Int) = data[((bi * size + gi) * size + ri) * 3 + c]
            val c00 = at(r0, g0, b0) * (1 - tr) + at(r0 + 1, g0, b0) * tr
            val c10 = at(r0, g0 + 1, b0) * (1 - tr) + at(r0 + 1, g0 + 1, b0) * tr
            val c01 = at(r0, g0, b0 + 1) * (1 - tr) + at(r0 + 1, g0, b0 + 1) * tr
            val c11 = at(r0, g0 + 1, b0 + 1) * (1 - tr) + at(r0 + 1, g0 + 1, b0 + 1) * tr
            val c0 = c00 * (1 - tg) + c10 * tg
            val c1 = c01 * (1 - tg) + c11 * tg
            out[c] = c0 * (1 - tb) + c1 * tb
        }
    }

    companion object {
        fun identity(size: Int): Cube {
            val d = FloatArray(size * size * size * 3)
            var i = 0
            for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
                d[i++] = r / (size - 1f)
                d[i++] = g / (size - 1f)
                d[i++] = b / (size - 1f)
            }
            return Cube(size, d)
        }

        /** Reads an Adobe/Resolve .cube 3D LUT (LUT_3D_SIZE, optional DOMAIN_MIN/MAX and TITLE). */
        fun parse(reader: Reader): Cube {
            var size = 0
            var title = ""
            var dMin = floatArrayOf(0f, 0f, 0f)
            var dMax = floatArrayOf(1f, 1f, 1f)
            val values = ArrayList<Float>()
            reader.buffered().useLines { lines ->
                for (raw in lines) {
                    val line = raw.substringBefore('#').trim()
                    if (line.isEmpty()) continue
                    val parts = line.split(Regex("\\s+"))
                    when (parts[0].uppercase()) {
                        "TITLE" -> title = line.substringAfter(' ').trim().trim('"')
                        "LUT_3D_SIZE" -> size = parts.getOrNull(1)?.toIntOrNull() ?: 0
                        "LUT_1D_SIZE" -> throw IllegalArgumentException("1D LUTs aren't supported, only 3D .cube files")
                        "DOMAIN_MIN" -> dMin = triple(parts) ?: dMin
                        "DOMAIN_MAX" -> dMax = triple(parts) ?: dMax
                        "LUT_3D_INPUT_RANGE" -> {
                            val lo = parts.getOrNull(1)?.toFloatOrNull() ?: 0f
                            val hi = parts.getOrNull(2)?.toFloatOrNull() ?: 1f
                            dMin = floatArrayOf(lo, lo, lo); dMax = floatArrayOf(hi, hi, hi)
                        }
                        else -> {
                            val t = triple(parts) ?: continue
                            if (size > 0 && values.size >= size * size * size * 3) continue
                            for (c in 0 until 3) {
                                val span = (dMax[c] - dMin[c]).takeIf { it != 0f } ?: 1f
                                values += ((t[c] - dMin[c]) / span).coerceIn(0f, 1f)
                            }
                        }
                    }
                }
            }
            if (size == 0) throw IllegalArgumentException("Not a 3D .cube file (no LUT_3D_SIZE)")
            if (values.size != size * size * size * 3) {
                throw IllegalArgumentException("The LUT is incomplete: ${values.size / 3} of ${size * size * size} entries")
            }
            return Cube(size, values.toFloatArray(), title)
        }

        /** Three numbers, the whole line (DOMAIN_MIN/MAX lines pass their keyword too). */
        private fun triple(p: List<String>): FloatArray? {
            val nums = if (p.size == 4 && p[0].toFloatOrNull() == null) p.drop(1) else p
            if (nums.size != 3) return null
            val v = nums.map { it.toFloatOrNull() ?: return null }
            return floatArrayOf(v[0], v[1], v[2])
        }
    }
}

/**
 * Applies a look to photos: the recipe's tone and colour and an optional custom LUT are baked into
 * one 33³ table, then vignette and grain are added. [strength] 0–1 fades the whole look in.
 */
object ColorLook {
    private const val BAKE_SIZE = 33

    private fun toLinear(v: Float) = v.coerceAtLeast(0f).pow(2.2f)
    private fun toGamma(v: Float) = v.coerceAtLeast(0f).pow(1f / 2.2f)

    /** Recipe tone and colour for one sRGB colour (0–1), in place. */
    fun tone(rgb: FloatArray, r: ColorRecipe) {
        var red = rgb[0]
        var grn = rgb[1]
        var blu = rgb[2]
        if (r.exposure != 0f) {
            val gain = 2f.pow(r.exposure * 2f) // ±2 EV at the ends of the slider
            red = toGamma(toLinear(red) * gain)
            grn = toGamma(toLinear(grn) * gain)
            blu = toGamma(toLinear(blu) * gain)
        }
        if (r.contrast != 0f) {
            val k = 1f + r.contrast
            red = 0.5f + (red - 0.5f) * k
            grn = 0.5f + (grn - 0.5f) * k
            blu = 0.5f + (blu - 0.5f) * k
        }
        if (r.warmth != 0f || r.tint != 0f) {
            red *= 1f + 0.12f * r.warmth
            blu *= 1f - 0.12f * r.warmth
            grn *= 1f - 0.08f * r.tint
        }
        if (r.saturation != 0f) {
            val l = 0.299f * red + 0.587f * grn + 0.114f * blu
            val k = 1f + r.saturation
            red = l + (red - l) * k
            grn = l + (grn - l) * k
            blu = l + (blu - l) * k
        }
        if (r.fade > 0f) {
            val lift = 0.12f * r.fade
            val top = 1f - 0.06f * r.fade
            red = lift + red.coerceIn(0f, 1f) * (top - lift)
            grn = lift + grn.coerceIn(0f, 1f) * (top - lift)
            blu = lift + blu.coerceIn(0f, 1f) * (top - lift)
        }
        rgb[0] = red.coerceIn(0f, 1f)
        rgb[1] = grn.coerceIn(0f, 1f)
        rgb[2] = blu.coerceIn(0f, 1f)
    }

    /** One table holding recipe → custom LUT → strength blend. */
    fun bake(recipe: ColorRecipe, custom: Cube?, strength: Float): Cube {
        val id = Cube.identity(BAKE_SIZE)
        val d = id.data.copyOf()
        val tmp = FloatArray(3)
        val s = strength.coerceIn(0f, 1f)
        for (i in 0 until BAKE_SIZE * BAKE_SIZE * BAKE_SIZE) {
            tmp[0] = d[i * 3]; tmp[1] = d[i * 3 + 1]; tmp[2] = d[i * 3 + 2]
            tone(tmp, recipe)
            custom?.sample(tmp[0], tmp[1], tmp[2], tmp)
            for (c in 0 until 3) d[i * 3 + c] = id.data[i * 3 + c] * (1 - s) + tmp[c] * s
        }
        return Cube(BAKE_SIZE, d)
    }

    /** Whether the look changes anything. */
    fun isActive(recipe: ColorRecipe, custom: Cube?, strength: Float) =
        strength > 0f && (!recipe.isNeutral || custom != null)

    /** Applies the look to packed ARGB pixels in place. */
    fun apply(px: IntArray, w: Int, h: Int, recipe: ColorRecipe, custom: Cube?, strength: Float, seed: Long = 1L) {
        if (!isActive(recipe, custom, strength)) return
        val s = strength.coerceIn(0f, 1f)
        if (recipe.hasTone || custom != null) {
            val cube = bake(recipe.copy(vignette = 0f, grain = 0f), custom, s)
            // 256-entry cache per channel isn't possible for a 3D table, so sample directly.
            val tmp = FloatArray(3)
            for (i in px.indices) {
                val p = px[i]
                cube.sample(((p shr 16) and 0xFF) / 255f, ((p shr 8) and 0xFF) / 255f, (p and 0xFF) / 255f, tmp)
                px[i] = (p and 0xFF000000.toInt()) or
                    ((tmp[0] * 255f + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                    ((tmp[1] * 255f + 0.5f).toInt().coerceIn(0, 255) shl 8) or
                    (tmp[2] * 255f + 0.5f).toInt().coerceIn(0, 255)
            }
        }
        val vig = recipe.vignette * s
        val grain = recipe.grain * s
        if (vig <= 0f && grain <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val maxR = sqrt(cx * cx + cy * cy)
        val rnd = Random(seed)
        val amp = grain * 14f
        for (y in 0 until h) {
            val dy = (y - cy) / maxR
            for (x in 0 until w) {
                val i = y * w + x
                val p = px[i]
                var k = 1f
                if (vig > 0f) {
                    val dx = (x - cx) / maxR
                    val d = sqrt(dx * dx + dy * dy)
                    val t = ((d - 0.35f) / 0.65f).coerceIn(0f, 1f)
                    k = 1f - vig * 0.55f * t * t * (3 - 2 * t)
                }
                val n = if (amp > 0f) (rnd.nextFloat() - 0.5f) * 2f * amp else 0f
                val r = (((p shr 16) and 0xFF) * k + n).toInt().coerceIn(0, 255)
                val g = (((p shr 8) and 0xFF) * k + n).toInt().coerceIn(0, 255)
                val b = ((p and 0xFF) * k + n).toInt().coerceIn(0, 255)
                px[i] = (p and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * A 4×5 colour matrix (row-major, offsets in 0–255) that approximates the recipe's tone and
     * colour, for the live preview. A custom LUT, vignette and grain only show on the saved photo.
     */
    fun previewMatrix(recipe: ColorRecipe, strength: Float): FloatArray {
        val s = strength.coerceIn(0f, 1f)
        val r = ColorRecipe(
            exposure = recipe.exposure * s, contrast = recipe.contrast * s, saturation = recipe.saturation * s,
            warmth = recipe.warmth * s, tint = recipe.tint * s, fade = recipe.fade * s,
        )
        // Fit an affine map per output channel from a few probe colours.
        var m = identity()
        val gain = 2f.pow(r.exposure * 2f).pow(1f / 2.2f)
        m = mul(scale(gain, gain, gain), m)
        val k = 1f + r.contrast
        m = mul(floatArrayOf(k, 0f, 0f, 0f, 127.5f * (1 - k), 0f, k, 0f, 0f, 127.5f * (1 - k), 0f, 0f, k, 0f, 127.5f * (1 - k), 0f, 0f, 0f, 1f, 0f), m)
        m = mul(scale(1f + 0.12f * r.warmth, 1f - 0.08f * r.tint, 1f - 0.12f * r.warmth), m)
        val sat = 1f + r.saturation
        val lr = 0.299f * (1 - sat)
        val lg = 0.587f * (1 - sat)
        val lb = 0.114f * (1 - sat)
        m = mul(floatArrayOf(lr + sat, lg, lb, 0f, 0f, lr, lg + sat, lb, 0f, 0f, lr, lg, lb + sat, 0f, 0f, 0f, 0f, 0f, 1f, 0f), m)
        if (r.fade > 0f) {
            val lift = 0.12f * r.fade
            val span = 1f - 0.06f * r.fade - lift
            m = mul(floatArrayOf(span, 0f, 0f, 0f, lift * 255f, 0f, span, 0f, 0f, lift * 255f, 0f, 0f, span, 0f, lift * 255f, 0f, 0f, 0f, 1f, 0f), m)
        }
        return m
    }

    private fun identity() = scale(1f, 1f, 1f)
    private fun scale(r: Float, g: Float, b: Float) =
        floatArrayOf(r, 0f, 0f, 0f, 0f, 0f, g, 0f, 0f, 0f, 0f, 0f, b, 0f, 0f, 0f, 0f, 0f, 1f, 0f)

    /** a × b for 4×5 colour matrices (b applied first). */
    private fun mul(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(20)
        for (row in 0 until 4) {
            for (col in 0 until 4) {
                var s = 0f
                for (k in 0 until 4) s += a[row * 5 + k] * b[k * 5 + col]
                out[row * 5 + col] = s
            }
            var off = a[row * 5 + 4]
            for (k in 0 until 4) off += a[row * 5 + k] * b[k * 5 + 4]
            out[row * 5 + 4] = off
        }
        return out
    }
}
