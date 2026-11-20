package com.clahbot.walls

import com.clahbot.game.ScreenBox
import com.clahbot.ocr.OcrLine

/**
 * Locates the village "Build" hammer so Run now can open the Buildings & Heroes
 * panel without a fixed, unverified coordinate.
 *
 * Primary evidence is the game's own label: a `Build` line in the bottom-right
 * band of the landscape frame. When OCR misses it (the hammer is an icon and
 * the label is small), the documented device geometry is used and the caller
 * logs which source won, so a fallback is never mistaken for a measured read.
 *
 * The returned box is in FRAME pixels; the device maps it to screen pixels with
 * the same transform it uses for every other tap.
 */
object BuildButtonLocator {

    data class Target(
        val box: ScreenBox,
        /** `ocr` when the label was read, `fraction` for the documented fallback. */
        val source: String,
        /** Raw label or geometry note, for the log. */
        val detail: String,
    )

    /**
     * The village Build hammer as measured on the 2720x1224 landscape device.
     * Expressed as fractions so it scales with the captured frame. These are a
     * FALLBACK only: the label is preferred whenever OCR reads it.
     */
    const val FALLBACK_CENTER_X = 0.934f
    const val FALLBACK_CENTER_Y = 0.905f
    private const val FALLBACK_HALF_W = 0.045f
    private const val FALLBACK_HALF_H = 0.045f

    /** The label lives in the bottom-right corner of the village HUD. */
    private const val SEARCH_LEFT = 0.70f
    private const val SEARCH_TOP = 0.72f

    fun locate(lines: List<OcrLine>, frameWidth: Int, frameHeight: Int): Target {
        val label = if (frameWidth > 0 && frameHeight > 0) {
            lines.filter { line ->
                val box = line.box ?: return@filter false
                box.centerX >= frameWidth * SEARCH_LEFT &&
                    box.centerY >= frameHeight * SEARCH_TOP &&
                    isBuildLabel(line.text)
            }.maxByOrNull { it.box!!.centerY }
        } else {
            null
        }
        if (label?.box != null) {
            val box = label.box!!
            // The tap is the centre of the label; the hammer sits directly
            // above it, and both belong to the same button.
            return Target(
                box = ScreenBox(box.left, box.top, box.right, box.bottom),
                source = "ocr",
                detail = "label=\"${label.text.trim()}\" at " +
                    "(${box.centerX},${box.centerY})"
            )
        }
        return Target(
            box = fractionBox(frameWidth, frameHeight),
            source = "fraction",
            detail = "label unreadable; documented hammer geometry " +
                "(${FALLBACK_CENTER_X},${FALLBACK_CENTER_Y})"
        )
    }

    private fun fractionBox(frameWidth: Int, frameHeight: Int): ScreenBox {
        // A zero-sized frame still yields a usable box for callers that only
        // log it; the device refuses to dispatch against an empty frame.
        val w = frameWidth.coerceAtLeast(1)
        val h = frameHeight.coerceAtLeast(1)
        val cx = (w * FALLBACK_CENTER_X).toInt()
        val cy = (h * FALLBACK_CENTER_Y).toInt()
        val hw = (w * FALLBACK_HALF_W).toInt().coerceAtLeast(4)
        val hh = (h * FALLBACK_HALF_H).toInt().coerceAtLeast(4)
        return ScreenBox(
            (cx - hw).coerceAtLeast(0),
            (cy - hh).coerceAtLeast(0),
            (cx + hw).coerceAtMost(w),
            (cy + hh).coerceAtMost(h)
        )
    }

    /**
     * The hammer's label. The panel caption ("Buildings & Heroes") must never
     * match: that is the menu this tap is supposed to open, not the way to it.
     */
    private fun isBuildLabel(text: String): Boolean {
        val normalized = text.lowercase().filter { it.isLetter() }
        return normalized == "build"
    }
}
