package com.geostamp.camera.processing

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.geostamp.camera.data.CameraSettings
import java.io.File

/** What a photo's look was when the shutter fired. */
class LookSnapshot(val recipe: ColorRecipe, val cube: Cube?, val strength: Float) {
    val active get() = ColorLook.isActive(recipe, cube, strength)
}

/**
 * Keeps the user's imported .cube LUT (one slot, copied into app storage) and turns the look
 * settings into a [LookSnapshot]. Looks are applied before the stamp is drawn, so the stamp text
 * keeps its own colours; "keep original" still saves the camera's untouched JPEG.
 */
class LookStore(context: Context) {
    private val dir = File(context.filesDir, "luts").apply { mkdirs() }
    private val file = File(dir, "custom.cube")
    private val resolver = context.contentResolver
    @Volatile private var cached: Cube? = null

    val hasCustom get() = file.exists()

    /** Copies and checks a .cube file. Returns its title (or a default) or throws with a reason. */
    fun import(uri: Uri): String {
        val text = resolver.openInputStream(uri)?.use { input ->
            val bytes = input.readNBytesCompat(MAX_BYTES + 1)
            if (bytes.size > MAX_BYTES) throw IllegalArgumentException("That LUT file is too big (over 20 MB)")
            String(bytes, Charsets.UTF_8)
        } ?: throw IllegalArgumentException("Couldn't open the file")
        val cube = Cube.parse(text.reader())
        file.writeText(text)
        cached = cube
        return cube.title.ifBlank { "Custom LUT" }
    }

    fun remove() {
        file.delete()
        cached = null
    }

    fun custom(): Cube? {
        if (!file.exists()) return null
        cached?.let { return it }
        return runCatching { file.reader().use { Cube.parse(it) } }.getOrNull().also { cached = it }
    }

    fun snapshot(cam: CameraSettings): LookSnapshot {
        val recipe = cam.look.recipe + fineTune(cam)
        val cube = if (cam.look == LookPreset.CUSTOM_LUT) custom() else null
        return LookSnapshot(recipe, cube, cam.lookStrength / 100f)
    }

    companion object {
        private const val MAX_BYTES = 20 * 1024 * 1024

        fun fineTune(cam: CameraSettings) = ColorRecipe(
            exposure = cam.lookExposure / 100f,
            contrast = cam.lookContrast / 100f,
            saturation = cam.lookSaturation / 100f,
            warmth = cam.lookWarmth / 100f,
            vignette = cam.lookVignette / 100f,
            grain = cam.lookGrain / 100f,
        )

        /** Applies [look] to a mutable bitmap in place and returns it. */
        fun apply(bmp: Bitmap, look: LookSnapshot, seed: Long): Bitmap {
            if (!look.active) return bmp
            val out = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true).also { bmp.recycle() }
            val w = out.width
            val h = out.height
            val px = IntArray(w * h)
            out.getPixels(px, 0, w, 0, 0, w, h)
            ColorLook.apply(px, w, h, look.recipe, look.cube, look.strength, seed)
            out.setPixels(px, 0, w, 0, 0, w, h)
            return out
        }

        private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
            val buf = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            while (buf.size() < limit) {
                val n = read(chunk, 0, minOf(chunk.size, limit - buf.size()))
                if (n < 0) break
                buf.write(chunk, 0, n)
            }
            return buf.toByteArray()
        }
    }
}
