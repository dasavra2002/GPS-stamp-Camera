package com.geostamp.camera.processing

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pixel maths for the multi-shot modes (HDR merge, night stack) and auto-level, written for this
 * app. The ideas are the classic ones that open-source cameras such as Open Camera also use:
 * median-threshold-bitmap alignment (Ward, 2003), exposure fusion (Mertens, Kautz & Van Reeth, 2007)
 * and averaging aligned frames with ghost rejection.
 *
 * Everything works on packed ARGB [IntArray]s so it runs (and is tested) without Android.
 */
object FrameMath {

    fun luma(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 77 + g * 150 + b * 29) shr 8
    }

    /** A grey image used for alignment. */
    class Gray(val w: Int, val h: Int, val px: IntArray) {
        operator fun get(x: Int, y: Int) = px[y * w + x]
    }

    /** Box-averaged luma at 1/[factor] size. */
    fun grayDownscaled(argb: IntArray, w: Int, h: Int, factor: Int): Gray {
        val f = factor.coerceAtLeast(1)
        val gw = max(1, w / f)
        val gh = max(1, h / f)
        val out = IntArray(gw * gh)
        val area = f * f
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                var sum = 0
                val y0 = gy * f
                val x0 = gx * f
                for (dy in 0 until f) {
                    val row = (y0 + dy) * w + x0
                    for (dx in 0 until f) sum += luma(argb[row + dx])
                }
                out[gy * gw + gx] = sum / area
            }
        }
        return Gray(gw, gh, out)
    }

    private fun halve(g: Gray): Gray {
        val w = max(1, g.w / 2)
        val h = max(1, g.h / 2)
        val out = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val x2 = min(g.w - 1, x * 2 + 1)
            val y2 = min(g.h - 1, y * 2 + 1)
            out[y * w + x] = (g[x * 2, y * 2] + g[x2, y * 2] + g[x * 2, y2] + g[x2, y2]) / 4
        }
        return Gray(w, h, out)
    }

    private fun median(g: Gray): Int {
        val hist = IntArray(256)
        for (v in g.px) hist[v.coerceIn(0, 255)]++
        var acc = 0
        val half = g.px.size / 2
        for (i in 0 until 256) {
            acc += hist[i]
            if (acc > half) return i
        }
        return 128
    }

    /**
     * Translation (dx, dy) that lines [moving] up with [reference], in [reference]'s pixels:
     * sample moving at (x + dx, y + dy) to get reference at (x, y).
     *
     * Median threshold bitmaps don't care about brightness, so this also aligns frames shot at
     * different exposures. [levels] pyramid levels search up to ±(2^levels − 1) pixels.
     */
    fun align(reference: Gray, moving: Gray, levels: Int = 6): Pair<Int, Int> {
        val refs = ArrayList<Gray>()
        val movs = ArrayList<Gray>()
        refs += reference
        movs += moving
        for (i in 1 until levels) {
            if (refs.last().w < 32 || refs.last().h < 32) break
            refs += halve(refs.last())
            movs += halve(movs.last())
        }
        var dx = 0
        var dy = 0
        for (level in refs.indices.reversed()) {
            dx *= 2
            dy *= 2
            val r = refs[level]
            val m = movs[level]
            val rMed = median(r)
            val mMed = median(m)
            var bestCost = Long.MAX_VALUE
            var bestX = dx
            var bestY = dy
            for (sy in -1..1) for (sx in -1..1) {
                val cost = mtbCost(r, rMed, m, mMed, dx + sx, dy + sy)
                if (cost < bestCost) {
                    bestCost = cost
                    bestX = dx + sx
                    bestY = dy + sy
                }
            }
            dx = bestX
            dy = bestY
        }
        return dx to dy
    }

    private const val MTB_NOISE = 4

    private fun mtbCost(r: Gray, rMed: Int, m: Gray, mMed: Int, dx: Int, dy: Int): Long {
        var diff = 0L
        var counted = 0L
        val x0 = max(0, -dx)
        val x1 = min(r.w, m.w - dx)
        val y0 = max(0, -dy)
        val y1 = min(r.h, m.h - dy)
        for (y in y0 until y1) {
            val rRow = y * r.w
            val mRow = (y + dy) * m.w + dx
            for (x in x0 until x1) {
                val a = r.px[rRow + x]
                val b = m.px[mRow + x]
                if (abs(a - rMed) <= MTB_NOISE || abs(b - mMed) <= MTB_NOISE) continue
                counted++
                if ((a > rMed) != (b > mMed)) diff++
            }
        }
        // Normalise so a shift with less overlap isn't favoured just for comparing fewer pixels.
        return if (counted == 0L) Long.MAX_VALUE else diff * 1_000_000L / counted
    }

    // ---- Night stack ------------------------------------------------------------------------

    /**
     * Running sum for averaging aligned frames. Each frame adds one sample per pixel: its own value
     * where it agrees with the reference, the reference's value where something moved (ghost rejection).
     */
    class Stack(private val reference: IntArray, val w: Int, val h: Int, private val ghostThreshold: Int = 28) {
        private val r = ShortArray(w * h)
        private val g = ShortArray(w * h)
        private val b = ShortArray(w * h)
        var frames = 0
            private set
        var rejected = 0L
            private set

        init {
            require(reference.size == w * h)
            add(reference, 0, 0)
        }

        /** Adds [frame], sampled at (x + dx, y + dy) so it lines up with the reference. */
        fun add(frame: IntArray, dx: Int, dy: Int) {
            require(frame.size == w * h)
            check(frames < 16) { "Too many frames" }
            for (y in 0 until h) {
                val sy = y + dy
                for (x in 0 until w) {
                    val i = y * w + x
                    val ref = reference[i]
                    val sx = x + dx
                    var p = ref
                    if (sx in 0 until w && sy in 0 until h) {
                        val cand = frame[sy * w + sx]
                        if (abs(luma(cand) - luma(ref)) <= ghostThreshold) p = cand else rejected++
                    } else {
                        rejected++
                    }
                    r[i] = (r[i] + ((p shr 16) and 0xFF)).toShort()
                    g[i] = (g[i] + ((p shr 8) and 0xFF)).toShort()
                    b[i] = (b[i] + (p and 0xFF)).toShort()
                }
            }
            frames++
        }

        /** The averaged frame, written into [out] (may be the reference array). */
        fun result(out: IntArray = IntArray(w * h)): IntArray {
            val n = frames
            val half = n / 2
            for (i in 0 until w * h) {
                val rr = (r[i] + half) / n
                val gg = (g[i] + half) / n
                val bb = (b[i] + half) / n
                out[i] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
            return out
        }
    }

    // ---- Exposure fusion --------------------------------------------------------------------

    /** Low-resolution weight map for one frame of a bracket. */
    class WeightMap(val w: Int, val h: Int, val wt: FloatArray)

    /**
     * Mertens quality measures on a downscaled copy of the frame: local contrast, colour
     * saturation and "well-exposedness" (how close each channel is to mid-grey).
     */
    fun fusionWeights(argb: IntArray, w: Int, h: Int, factor: Int): WeightMap {
        val f = factor.coerceAtLeast(1)
        val sw = max(1, w / f)
        val sh = max(1, h / f)
        val rs = FloatArray(sw * sh)
        val gs = FloatArray(sw * sh)
        val bs = FloatArray(sw * sh)
        val area = (f * f).toFloat() * 255f
        for (sy in 0 until sh) for (sx in 0 until sw) {
            var rr = 0
            var gg = 0
            var bb = 0
            for (dy in 0 until f) {
                val row = (sy * f + dy) * w + sx * f
                for (dx in 0 until f) {
                    val p = argb[row + dx]
                    rr += (p shr 16) and 0xFF
                    gg += (p shr 8) and 0xFF
                    bb += p and 0xFF
                }
            }
            val i = sy * sw + sx
            rs[i] = rr / area
            gs[i] = gg / area
            bs[i] = bb / area
        }
        val out = FloatArray(sw * sh)
        val sigma2 = 2f * 0.2f * 0.2f
        for (y in 0 until sh) for (x in 0 until sw) {
            val i = y * sw + x
            val l = 0.3f * rs[i] + 0.59f * gs[i] + 0.11f * bs[i]
            fun lAt(xx: Int, yy: Int): Float {
                val j = yy.coerceIn(0, sh - 1) * sw + xx.coerceIn(0, sw - 1)
                return 0.3f * rs[j] + 0.59f * gs[j] + 0.11f * bs[j]
            }
            val lap = abs(lAt(x - 1, y) + lAt(x + 1, y) + lAt(x, y - 1) + lAt(x, y + 1) - 4f * l)
            val mean = (rs[i] + gs[i] + bs[i]) / 3f
            val sat = sqrt(((rs[i] - mean) * (rs[i] - mean) + (gs[i] - mean) * (gs[i] - mean) + (bs[i] - mean) * (bs[i] - mean)) / 3f)
            val wellExp = exp(-(rs[i] - 0.5f) * (rs[i] - 0.5f) / sigma2) *
                exp(-(gs[i] - 0.5f) * (gs[i] - 0.5f) / sigma2) *
                exp(-(bs[i] - 0.5f) * (bs[i] - 0.5f) / sigma2)
            out[i] = (lap + 0.02f) * (sat + 0.05f) * wellExp + 1e-6f
        }
        return WeightMap(sw, sh, out)
    }

    /**
     * Makes the weights of all frames add up to 1 at every point and smooths them, so the blend
     * changes gently across the picture instead of leaving seams or halos.
     */
    fun normalizeWeights(maps: List<WeightMap>, blurRadius: Int = 3) {
        if (maps.isEmpty()) return
        val w = maps[0].w
        val h = maps[0].h
        for (m in maps) {
            boxBlur(m.wt, w, h, blurRadius)
            boxBlur(m.wt, w, h, blurRadius)
        }
        for (i in 0 until w * h) {
            var sum = 0f
            for (m in maps) sum += m.wt[i]
            for (m in maps) m.wt[i] = if (sum > 0f) m.wt[i] / sum else 1f / maps.size
        }
    }

    private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int) {
        if (r <= 0) return
        val tmp = FloatArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            var n = 0
            for (k in -r..r) {
                val xx = x + k
                if (xx in 0 until w) { s += a[y * w + xx]; n++ }
            }
            tmp[y * w + x] = s / n
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            var n = 0
            for (k in -r..r) {
                val yy = y + k
                if (yy in 0 until h) { s += tmp[yy * w + x]; n++ }
            }
            a[y * w + x] = s / n
        }
    }

    /**
     * Accumulates the weighted frames of an exposure bracket at full size. Frames are added one at a
     * time, so only one decoded frame has to be in memory besides the sums.
     */
    class Fusion(val w: Int, val h: Int) {
        private val r = IntArray(w * h)
        private val g = IntArray(w * h)
        private val b = IntArray(w * h)
        private val total = ShortArray(w * h)

        /** Adds [frame] (sampled at (x + dx, y + dy)) with the low-resolution [weights], scaled up smoothly. */
        fun add(frame: IntArray, weights: WeightMap, dx: Int = 0, dy: Int = 0) {
            val sx = weights.w.toFloat() / w
            val sy = weights.h.toFloat() / h
            val ww = weights.w
            for (y in 0 until h) {
                val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (weights.h - 1).toFloat())
                val y0 = fy.toInt()
                val y1 = min(y0 + 1, weights.h - 1)
                val ty = fy - y0
                val srcY = (y + dy).coerceIn(0, h - 1)
                for (x in 0 until w) {
                    val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (ww - 1).toFloat())
                    val x0 = fx.toInt()
                    val x1 = min(x0 + 1, ww - 1)
                    val tx = fx - x0
                    val top = weights.wt[y0 * ww + x0] * (1 - tx) + weights.wt[y0 * ww + x1] * tx
                    val bot = weights.wt[y1 * ww + x0] * (1 - tx) + weights.wt[y1 * ww + x1] * tx
                    val wq = ((top * (1 - ty) + bot * ty) * 256f).roundToInt()
                    if (wq <= 0) continue
                    val p = frame[srcY * w + (x + dx).coerceIn(0, w - 1)]
                    val i = y * w + x
                    r[i] += ((p shr 16) and 0xFF) * wq
                    g[i] += ((p shr 8) and 0xFF) * wq
                    b[i] += (p and 0xFF) * wq
                    total[i] = (total[i] + wq).toShort()
                }
            }
        }

        fun result(out: IntArray = IntArray(w * h)): IntArray {
            for (i in 0 until w * h) {
                val t = total[i].toInt()
                out[i] = if (t <= 0) 0xFF000000.toInt() else {
                    val rr = ((r[i] + t / 2) / t).coerceIn(0, 255)
                    val gg = ((g[i] + t / 2) / t).coerceIn(0, 255)
                    val bb = ((b[i] + t / 2) / t).coerceIn(0, 255)
                    (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                }
            }
            return out
        }
    }

    // ---- Auto-level -------------------------------------------------------------------------

    /**
     * How much of a [w]×[h] photo, turned by [degrees], can be kept as an upright rectangle of the
     * same shape with no empty corners. 1 means all of it.
     */
    fun levelCropScale(w: Int, h: Int, degrees: Float): Float {
        val t = Math.toRadians(abs(degrees).toDouble())
        val c = cos(t)
        val s = sin(t)
        val a = w / (w * c + h * s)
        val b = h / (w * s + h * c)
        return min(a, b).toFloat().coerceIn(0f, 1f)
    }

    /** Auto-level only corrects small tilts; beyond this the shot was probably meant to be tilted. */
    const val MAX_LEVEL_DEGREES = 30f
    const val MIN_LEVEL_DEGREES = 0.2f

    fun shouldLevel(rollDegrees: Float?): Boolean =
        rollDegrees != null && abs(rollDegrees) in MIN_LEVEL_DEGREES..MAX_LEVEL_DEGREES
}
