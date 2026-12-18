package com.geostamp.camera.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import kotlin.math.roundToInt

/** Ways of taking several frames for one photo. */
enum class MultiShotMode(override val label: String, val frames: Int) : com.geostamp.camera.data.Labeled {
    OFF("Off", 1),
    /** Three shots at −2, 0 and +2 EV merged with exposure fusion; works without a vendor HDR extension. */
    HDR_MERGE("HDR merge", 3),
    /** Several shots at the same exposure, aligned and averaged to cut noise in low light. */
    NIGHT_STACK("Night stack", 6),
}

/**
 * Turns the camera JPEGs of a multi-shot capture into one upright photo, and straightens photos
 * (auto-level). Frames are decoded one at a time to keep memory down.
 */
object MultiShot {
    /** Multi-shot frames are worked on at up to this size (bigger sensors are decoded at half size). */
    private const val MAX_PIXELS = 13_000_000L
    /** Alignment runs on luma at 1/ALIGN_FACTOR size. */
    private const val ALIGN_FACTOR = 2
    private const val WEIGHT_FACTOR = 8

    /** EV offsets, in compensation steps of [evStep] EV, for an HDR merge bracket. */
    fun bracketIndices(evStep: Float, minIndex: Int, maxIndex: Int, currentIndex: Int): List<Int> {
        val step = if (evStep > 0f) evStep else 1f / 3f
        val twoEv = (2f / step).roundToInt()
        return listOf(currentIndex, currentIndex - twoEv, currentIndex + twoEv)
            .map { it.coerceIn(minIndex, maxIndex) }
    }

    private fun decode(jpeg: ByteArray, rotationDegrees: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        var sample = 1
        while (bounds.outWidth.toLong() / sample * (bounds.outHeight.toLong() / sample) > MAX_PIXELS) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            ?: throw IllegalStateException("Could not decode frame")
        if (rotationDegrees % 360 == 0) return bmp
        val m = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (out !== bmp) bmp.recycle()
        return out
    }

    private class Frame(val w: Int, val h: Int, val px: IntArray)

    private fun pixels(jpeg: ByteArray, rotation: Int, reuse: IntArray?, expectW: Int = -1, expectH: Int = -1): Frame {
        val bmp = decode(jpeg, rotation)
        try {
            val w = bmp.width
            val h = bmp.height
            if (expectW >= 0 && (w != expectW || h != expectH)) throw IllegalStateException("Frames differ in size")
            val px = if (reuse != null && reuse.size == w * h) reuse else IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            return Frame(w, h, px)
        } finally {
            bmp.recycle()
        }
    }

    private fun toBitmap(px: IntArray, w: Int, h: Int): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(px, 0, w, 0, 0, w, h) }

    /**
     * Exposure fusion of a bracket. [jpegs] must start with the normal exposure, which the others
     * are aligned to.
     */
    fun mergeHdr(jpegs: List<ByteArray>, rotationDegrees: Int): Bitmap {
        require(jpegs.isNotEmpty())
        val ref = pixels(jpegs[0], rotationDegrees, null)
        val w = ref.w
        val h = ref.h
        val refGray = FrameMath.grayDownscaled(ref.px, w, h, ALIGN_FACTOR)
        val weights = ArrayList<FrameMath.WeightMap>()
        val offsets = ArrayList<Pair<Int, Int>>()
        weights += FrameMath.fusionWeights(ref.px, w, h, WEIGHT_FACTOR)
        offsets += 0 to 0
        var buf = ref.px
        for (i in 1 until jpegs.size) {
            val f = pixels(jpegs[i], rotationDegrees, buf, w, h)
            buf = f.px
            val (dx, dy) = FrameMath.align(refGray, FrameMath.grayDownscaled(f.px, w, h, ALIGN_FACTOR))
            offsets += dx * ALIGN_FACTOR to dy * ALIGN_FACTOR
            weights += FrameMath.fusionWeights(f.px, w, h, WEIGHT_FACTOR)
        }
        FrameMath.normalizeWeights(weights)
        val fusion = FrameMath.Fusion(w, h)
        for (i in jpegs.indices) {
            val f = pixels(jpegs[i], rotationDegrees, buf, w, h)
            buf = f.px
            fusion.add(f.px, weights[i], offsets[i].first, offsets[i].second)
        }
        return toBitmap(fusion.result(buf), w, h)
    }

    /** Aligns and averages same-exposure frames; [jpegs][0] is the reference. */
    fun stackNight(jpegs: List<ByteArray>, rotationDegrees: Int): Bitmap {
        require(jpegs.isNotEmpty())
        val ref = pixels(jpegs[0], rotationDegrees, null)
        val w = ref.w
        val h = ref.h
        val refGray = FrameMath.grayDownscaled(ref.px, w, h, ALIGN_FACTOR)
        val stack = FrameMath.Stack(ref.px, w, h)
        var buf: IntArray? = null
        for (i in 1 until jpegs.size) {
            val f = pixels(jpegs[i], rotationDegrees, buf, w, h)
            buf = f.px
            val (dx, dy) = FrameMath.align(refGray, FrameMath.grayDownscaled(f.px, w, h, ALIGN_FACTOR))
            stack.add(f.px, dx * ALIGN_FACTOR, dy * ALIGN_FACTOR)
        }
        return toBitmap(stack.result(buf ?: IntArray(w * h)), w, h)
    }

    /**
     * Turns [src] by −[rollDegrees] so the horizon is level and crops to the largest upright
     * rectangle of the same shape. Recycles [src] when it returns a new bitmap.
     */
    fun level(src: Bitmap, rollDegrees: Float): Bitmap {
        if (!FrameMath.shouldLevel(rollDegrees)) return src
        val scale = FrameMath.levelCropScale(src.width, src.height, rollDegrees)
        val ow = (src.width * scale).roundToInt().coerceAtLeast(1)
        val oh = (src.height * scale).roundToInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.translate(ow / 2f, oh / 2f)
        canvas.rotate(-rollDegrees)
        canvas.drawBitmap(src, -src.width / 2f, -src.height / 2f, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        src.recycle()
        return out
    }
}
