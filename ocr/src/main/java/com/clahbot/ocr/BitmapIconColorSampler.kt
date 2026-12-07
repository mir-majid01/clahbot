package com.clahbot.ocr

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Samples the resource icon immediately beside a row number (either side).
 * Neutral text, panel art and the battlefield are ignored; the saturated coin
 * or elixir blob wins. Loot rows without a recognised icon are dropped rather
 * than assigned by position, which also excludes the Sour Elixir panel.
 *
 * The icon is sampled on BOTH sides of the number, because the wall panel can
 * render the cost icon before the amount instead of after it. When the two
 * sides name different resources, the stronger blob must be at least twice the
 * weaker one to win; comparable evidence on both sides answers `null`. An
 * ambiguous resource is unknown, and an unknown resource is never treated as
 * gold, elixir, affordable or free.
 */
class BitmapIconColorSampler(private val bitmap: Bitmap) : IconColorSampler {

    override fun classify(numberBox: OcrBox): ResourceKind? {
        val sampleHeight = (numberBox.height * 1.4f).toInt().coerceIn(24, 96)
        val sampleWidth = (numberBox.height * 2.0f).toInt().coerceIn(32, 150)
        val gap = maxOf(4, numberBox.height / 4)
        val right = classifyWindow(
            left = (numberBox.right + gap).coerceAtLeast(0),
            width = sampleWidth,
            centerY = numberBox.centerY,
            sampleHeight = sampleHeight,
        )
        val left = classifyWindow(
            left = (numberBox.left - gap - sampleWidth).coerceAtLeast(0),
            width = sampleWidth,
            centerY = numberBox.centerY,
            sampleHeight = sampleHeight,
        )
        return combine(left, right)
    }

    /**
     * Two windows that name different resources prove nothing about THIS
     * number's icon: the wider sample can reach a neighbouring column. A clear
     * winner (twice the pixel evidence) is still that resource — an icon is a
     * large saturated blob, while stray text strokes are a few thin lines. When
     * the two sides are comparably strong the answer is `null`: refuse instead
     * of voting, so a purple cost cannot be reported as gold because a coin
     * happened to sit nearby.
     */
    private fun combine(left: WindowDecision, right: WindowDecision): ResourceKind? = when {
        left.kind == null -> right.kind
        right.kind == null -> left.kind
        left.kind == right.kind -> left.kind
        left.score >= right.score * DOMINANCE_FACTOR -> left.kind
        right.score >= left.score * DOMINANCE_FACTOR -> right.kind
        else -> null
    }

    private data class WindowDecision(val kind: ResourceKind?, val score: Int)

    private fun classifyWindow(
        left: Int,
        width: Int,
        centerY: Int,
        sampleHeight: Int,
    ): WindowDecision {
        val top = (centerY - sampleHeight / 2).coerceAtLeast(0)
        val right = (left + width).coerceAtMost(bitmap.width)
        val bottom = (top + sampleHeight).coerceAtMost(bitmap.height)
        if (right - left < 3 || bottom - top < 3) return WindowDecision(null, 0)

        var gold = 0
        var elixir = 0
        var dark = 0
        val hsv = FloatArray(3)
        for (y in top until bottom) {
            for (x in left until right) {
                val pixel = bitmap.getPixel(x, y)
                if (Color.alpha(pixel) < 128) continue
                val red = Color.red(pixel)
                val green = Color.green(pixel)
                val blue = Color.blue(pixel)
                val max = maxOf(red, green, blue)
                val min = minOf(red, green, blue)
                val saturation = if (max == 0) 0f else (max - min) / max.toFloat()
                val value = max / 255f
                if (value < 0.08f || saturation < 0.18f) continue
                Color.RGBToHSV(red, green, blue, hsv)
                val hue = hsv[0]
                when {
                    // Gold coins sit in warm yellow-gold hues with high saturation and value;
                    // excludes brownish-tan Buildings & Heroes list card backgrounds (H~25..34, S~0.40).
                    hue in 36f..65f && saturation >= 0.56f && value >= 0.52f -> gold++
                    hue in 270f..330f && saturation >= 0.38f && value >= 0.38f -> elixir++
                    // Dark Elixir is strictly dark purple/indigo; never treat brown wood borders
                    // or dark shadows in general hues as Dark Elixir.
                    hue in 250f..325f && saturation >= 0.22f && value < 0.38f -> dark++
                }
            }
        }

        val best = maxOf(gold, elixir, dark)
        if (best < 12) return WindowDecision(null, 0)
        val second = when (best) {
            gold -> maxOf(elixir, dark)
            elixir -> maxOf(gold, dark)
            else -> maxOf(gold, elixir)
        }
        if (best < second + 3) return WindowDecision(null, 0)
        val kind = when (best) {
            gold -> ResourceKind.GOLD
            elixir -> ResourceKind.ELIXIR
            else -> ResourceKind.DARK
        }
        return WindowDecision(kind, best - second)
    }

    private companion object {
        /** One side must show at least this much more evidence to win. */
        const val DOMINANCE_FACTOR = 2
    }
}
