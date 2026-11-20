package com.clahbot.diag

/**
 * The mapping between captured pixels and the coordinate space the
 * accessibility gesture API uses.
 *
 * Round 3 could not say whether the scanner's 0.78 swipe coordinate lands in
 * the list panel, because the code that checks it compares a screen coordinate
 * against a frame-width constant and is therefore true by construction. This
 * mapper records the real relationship instead:
 *
 *  - the captured bitmap has its own pixel grid;
 *  - the game window occupies a box in *screen* coordinates;
 *  - `dispatchGesture` uses that same screen space, which is why the
 *    production mapping (`GameInput.toScreen`) scales the frame box into the
 *    window box.
 *
 * The arithmetic below is deliberately identical to the production formula
 * (`bounds.left + frameX * bounds.width() / bitmap.width`) so the diagnostic
 * reports the coordinate the scanner would really use.
 */
object DiagCoordinateMapper {

    /**
     * Maps a captured-frame pixel into screen (gesture) coordinates.
     *
     * With no window bounds the captured pixels are treated as screen pixels,
     * which is the behaviour of the production mapping as well.
     */
    fun bitmapToDisplay(
        x: Int,
        y: Int,
        bitmapWidth: Int,
        bitmapHeight: Int,
        windowBounds: DiagBox?
    ): DiagPoint? {
        if (bitmapWidth <= 0 || bitmapHeight <= 0) return null
        val bounds = windowBounds
        if (bounds == null || bounds.width <= 0 || bounds.height <= 0) {
            return DiagPoint(x, y)
        }
        return DiagPoint(
            bounds.left + x * bounds.width / bitmapWidth,
            bounds.top + y * bounds.height / bitmapHeight
        )
    }

    /**
     * The screen coordinate of a frame fraction, for example the swipe x.
     */
    fun fractionToDisplay(
        xFraction: Double,
        yFraction: Double,
        bitmapWidth: Int,
        bitmapHeight: Int,
        windowBounds: DiagBox?
    ): DiagPoint? = bitmapToDisplay(
        (bitmapWidth * xFraction).toInt(),
        (bitmapHeight * yFraction).toInt(),
        bitmapWidth,
        bitmapHeight,
        windowBounds
    )

    /**
     * A one-line description of the four spaces, for the manifest.
     *
     * The rotation is reported, not interpreted: the app never converts
     * screen coordinates into physical sensor coordinates, and the diagnostic
     * does not want to invent a transform it has not measured.
     */
    fun describe(space: DiagCoordinateSpace): String {
        val window = space.windowBounds?.format() ?: "none"
        return "bitmap=${space.bitmapWidth}x${space.bitmapHeight} " +
            "window=$window display=${space.displayWidth}x${space.displayHeight} " +
            "rotation=${space.displayRotation} " +
            "physical=${space.physicalWidth}x${space.physicalHeight} " +
            "scale=${space.horizontalScale}x${space.verticalScale} " +
            "gestureSpace=screen-logical"
    }
}
