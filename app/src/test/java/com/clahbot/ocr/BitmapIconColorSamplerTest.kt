package com.clahbot.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Wall Ring button is blue, and this sampler is the only path from a
 * price line to a resource. Blue must never classify: that is what makes
 * "never buy wall rings" structural instead of a rule promise.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BitmapIconColorSamplerTest {

    private fun sampleWith(color: Int?): ResourceKind? {
        val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(30, 30, 30))
        if (color != null) {
            canvas.drawRect(70f, 38f, 105f, 62f, Paint().apply { this.color = color })
        }
        return BitmapIconColorSampler(bitmap).classify(OcrBox(10, 40, 60, 60))
    }

    /** Draws icons at explicit rectangles around the number box. */
    private fun sampleWithRects(vararg rects: Pair<FloatArray, Int>): ResourceKind? {
        val bitmap = Bitmap.createBitmap(260, 140, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(30, 30, 30))
        for ((bounds, color) in rects) {
            canvas.drawRect(bounds[0], bounds[1], bounds[2], bounds[3], Paint().apply { this.color = color })
        }
        return BitmapIconColorSampler(bitmap).classify(OcrBox(100, 60, 150, 80))
    }

    /** Samples with an explicit number box, so sizes and positions vary. */
    private fun sampleAt(numberBox: OcrBox, vararg rects: Pair<FloatArray, Int>): ResourceKind? {
        val bitmap = Bitmap.createBitmap(420, 220, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(30, 30, 30))
        for ((bounds, color) in rects) {
            canvas.drawRect(bounds[0], bounds[1], bounds[2], bounds[3], Paint().apply { this.color = color })
        }
        return BitmapIconColorSampler(bitmap).classify(numberBox)
    }

    private val goldPixel = Color.rgb(255, 190, 40)
    private val elixirPixel = Color.rgb(200, 40, 230)

    /** A few thin strokes, as OCR-rendered text would be, not a solid icon. */
    private fun textStrokes(x: Float, y: Float, color: Int): Array<Pair<FloatArray, Int>> = arrayOf(
        (floatArrayOf(x, y, x + 2f, y + 18f)) to color,
        (floatArrayOf(x + 6f, y, x + 8f, y + 18f)) to color,
        (floatArrayOf(x + 12f, y, x + 14f, y + 18f)) to color,
    )

    @Test
    fun `gold coin is gold`() {
        assertEquals(ResourceKind.GOLD, sampleWith(Color.rgb(255, 190, 40)))
    }

    @Test
    fun `elixir blob is elixir`() {
        assertEquals(ResourceKind.ELIXIR, sampleWith(Color.rgb(200, 40, 230)))
    }

    @Test
    fun `wall ring blue is never classified`() {
        assertNull(sampleWith(Color.rgb(40, 120, 240)))
        assertNull(sampleWith(Color.rgb(30, 90, 200)))
        assertNull(sampleWith(Color.rgb(70, 150, 255)))
    }

    @Test
    fun `gem green is never gold or elixir`() {
        assertNull(sampleWith(Color.rgb(40, 220, 60)))
    }

    @Test
    fun `empty space with no icon is null`() {
        assertNull(sampleWith(null))
    }

    @Test
    fun `a purple elixir icon left of the price is elixir, not gold`() {
        val elixir = floatArrayOf(70f, 60f, 92f, 80f)
        assertEquals(
            ResourceKind.ELIXIR,
            sampleWithRects(elixir to Color.rgb(200, 40, 230)),
        )
    }

    @Test
    fun `a purple icon right of the price is elixir`() {
        val elixir = floatArrayOf(160f, 60f, 182f, 80f)
        assertEquals(
            ResourceKind.ELIXIR,
            sampleWithRects(elixir to Color.rgb(200, 40, 230)),
        )
    }

    @Test
    fun `a purple cost next to a neighbouring gold icon is unknown, never gold`() {
        // Left window sees the row's own purple elixir icon; the wider right
        // window reaches a neighbouring column's gold coin. The two sides
        // disagree, so the resource must stay unknown.
        val elixir = floatArrayOf(70f, 60f, 92f, 80f)
        val gold = floatArrayOf(160f, 60f, 182f, 80f)
        assertNull(
            sampleWithRects(
                elixir to Color.rgb(200, 40, 230),
                gold to Color.rgb(255, 190, 40),
            )
        )
    }

    @Test
    fun `a gold icon is gold on either side of the price at several sizes`() {
        // Small price box (height 20): right and left icons.
        val boxSmall = OcrBox(100, 60, 150, 80)
        assertEquals(
            ResourceKind.GOLD,
            sampleAt(boxSmall, (floatArrayOf(156f, 60f, 178f, 80f)) to goldPixel),
        )
        assertEquals(
            ResourceKind.GOLD,
            sampleAt(boxSmall, (floatArrayOf(72f, 60f, 94f, 80f)) to goldPixel),
        )
        // Taller price box (height 44): the window grows with the row.
        val boxTall = OcrBox(100, 50, 190, 94)
        assertEquals(
            ResourceKind.GOLD,
            sampleAt(boxTall, (floatArrayOf(205f, 50f, 250f, 94f)) to goldPixel),
        )
        assertEquals(
            ResourceKind.GOLD,
            sampleAt(boxTall, (floatArrayOf(30f, 50f, 75f, 94f)) to goldPixel),
        )
    }

    @Test
    fun `a purple icon with nearby gold text stays elixir`() {
        val box = OcrBox(100, 60, 150, 80)
        val rects = arrayOf<Pair<FloatArray, Int>>(
            (floatArrayOf(72f, 60f, 94f, 80f)) to elixirPixel,
        ) + textStrokes(162f, 62f, goldPixel)
        assertEquals(ResourceKind.ELIXIR, sampleAt(box, *rects))
    }

    @Test
    fun `a gold icon with nearby purple text stays gold`() {
        val box = OcrBox(100, 60, 150, 80)
        val rects = arrayOf<Pair<FloatArray, Int>>(
            (floatArrayOf(156f, 60f, 178f, 80f)) to goldPixel,
        ) + textStrokes(72f, 62f, elixirPixel)
        assertEquals(ResourceKind.GOLD, sampleAt(box, *rects))
    }

    @Test
    fun `both sides agreeing on gold is gold`() {
        val box = OcrBox(100, 60, 150, 80)
        assertEquals(
            ResourceKind.GOLD,
            sampleAt(
                box,
                (floatArrayOf(72f, 60f, 94f, 80f)) to goldPixel,
                (floatArrayOf(156f, 60f, 178f, 80f)) to goldPixel,
            ),
        )
    }
}
