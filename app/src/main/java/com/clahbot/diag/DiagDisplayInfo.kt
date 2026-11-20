package com.clahbot.diag

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface

/**
 * The display facts a capture was taken in.
 *
 * The diagnostic records the rotation and the physical panel size so the
 * relationship between the captured bitmap, the screen coordinates and the
 * physical panel can be checked later. The app itself never converts screen
 * coordinates into physical sensor coordinates, so no such transform is
 * applied here — only the raw numbers are kept.
 */
data class DiagDisplayFacts(
    val width: Int,
    val height: Int,
    val rotation: Int,
    val physicalWidth: Int,
    val physicalHeight: Int,
    val orientation: String,
    val densityDpi: Int
)

/** Reads the current display facts. */
object DiagDisplayInfo {

    @Suppress("DEPRECATION")
    fun capture(context: Context): DiagDisplayFacts {
        val metrics = context.resources.displayMetrics
        val display = displayOf(context)
        val mode = display?.mode
        val rotation = display?.rotation ?: Surface.ROTATION_0
        return DiagDisplayFacts(
            width = metrics.widthPixels,
            height = metrics.heightPixels,
            rotation = rotation,
            physicalWidth = mode?.physicalWidth ?: 0,
            physicalHeight = mode?.physicalHeight ?: 0,
            orientation = if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
                "landscape"
            } else {
                "portrait"
            },
            densityDpi = metrics.densityDpi
        )
    }

    private fun displayOf(context: Context): Display? {
        val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        return manager?.getDisplay(Display.DEFAULT_DISPLAY)
    }
}
