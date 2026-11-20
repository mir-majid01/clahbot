package com.clahbot.diag

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Writes the diagnostic images.
 *
 * Every image is cropped from the captured frame, scaled down to the policy's
 * edge limit, compressed as JPEG and refused outright when it would still be
 * too large. A refused image is *not* written: a truncated or over-budget
 * screenshot would be misleading evidence, and the absence of the file is
 * itself recorded as "unavailable".
 */
class DiagImageEncoder(private val policy: DiagStoragePolicy) {

    /**
     * Encodes [region] of [bitmap] into [dir] as a JPEG.
     *
     * Returns null when the region is empty, outside the frame, or when the
     * encoded image cannot be brought under [DiagStoragePolicy.maxImageBytes].
     * The caller records the absence; it never invents a crop.
     */
    fun encode(bitmap: Bitmap, region: DiagBox, name: String, dir: File): DiagImageRef? {
        if (bitmap.width <= 0 || bitmap.height <= 0) return null
        val left = region.left.coerceIn(0, bitmap.width - 1)
        val top = region.top.coerceIn(0, bitmap.height - 1)
        val right = region.right.coerceIn(left + 1, bitmap.width)
        val bottom = region.bottom.coerceIn(top + 1, bitmap.height)
        val width = right - left
        val height = bottom - top
        if (width < 4 || height < 4) return null

        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            crop = Bitmap.createBitmap(bitmap, left, top, width, height)
            val factor = policy.scaleFor(crop.width, crop.height)
            scaled = if (factor < 1f) {
                Bitmap.createScaledBitmap(
                    crop,
                    (crop.width * factor).toInt().coerceAtLeast(1),
                    (crop.height * factor).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                crop
            }
            val encoded = encodeWithinBudget(scaled) ?: return null
            val file = File(dir, name)
            file.writeBytes(encoded)
            DiagImageRef(
                name = name,
                bytes = encoded.size.toLong(),
                width = scaled.width,
                height = scaled.height,
                region = name.substringBeforeLast('.')
            )
        } catch (_: Throwable) {
            null
        } finally {
            // `Bitmap.createBitmap` hands back the SOURCE instance when the
            // region is the whole frame, so the caller's bitmap must never be
            // recycled here: the same frame is used for the strip and panel
            // crops afterwards.
            if (scaled != null && scaled !== crop && scaled !== bitmap) scaled.recycle()
            if (crop != null && crop !== bitmap) crop.recycle()
        }
    }

    /**
     * JPEG bytes under the byte cap, or null when even the smallest attempt is
     * too large. Quality is lowered first (cheap), then the image is scaled
     * down once (bounded, so a big frame cannot turn into a long loop).
     */
    private fun encodeWithinBudget(bitmap: Bitmap): ByteArray? {
        for (quality in intArrayOf(85, 60)) {
            val bytes = compress(bitmap, quality)
            if (bytes != null && bytes.size <= policy.maxImageBytes) return bytes
        }
        val smaller = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * 0.7f).toInt().coerceAtLeast(1),
            (bitmap.height * 0.7f).toInt().coerceAtLeast(1),
            true
        )
        return try {
            val bytes = compress(smaller, 60)
            if (bytes != null && bytes.size <= policy.maxImageBytes) bytes else null
        } finally {
            if (smaller !== bitmap) smaller.recycle()
        }
    }

    private fun compress(bitmap: Bitmap, quality: Int): ByteArray? = try {
        val out = ByteArrayOutputStream()
        val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (ok) out.toByteArray() else null
    } catch (_: Throwable) {
        null
    }
}
