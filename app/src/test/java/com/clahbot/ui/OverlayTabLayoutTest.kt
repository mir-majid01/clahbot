package com.clahbot.ui

import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Round 4.1 Part 4: the controller tabs must never wrap character by
 * character.
 *
 * "Macros" was stacked vertically in the narrow layout because the tab
 * `TextView`s are `0dp` weight-1 cells with no `maxLines` and no auto-sizing:
 * when the panel (or a vertical/landscape placement) left less width than the
 * word needs, Android broke it at arbitrary characters. The fix is measured, not
 * a wider controller: every tab now declares a single line and uniform
 * auto-sizing, so the text shrinks to fit its share of the row.
 */
class OverlayTabLayoutTest {

    private lateinit var layout: String

    @Before
    fun load() {
        val candidates = listOf(
            File("src/main/res/layout/overlay_controller.xml"),
            File("app/src/main/res/layout/overlay_controller.xml"),
        )
        val file = candidates.firstOrNull { it.isFile }
        assumeTrue(
            "layout file not found from ${File(".").absolutePath}",
            file != null
        )
        layout = file!!.readText(Charsets.UTF_8)
    }

    private fun tabBlock(id: String): String {
        val start = layout.indexOf("android:id=\"@+id/$id\"")
        assertTrue("tab $id must exist in the layout", start >= 0)
        val elementStart = layout.lastIndexOf("<TextView", start)
        val end = layout.indexOf("/>", start)
        assertTrue("tab $id must be a closed TextView", elementStart >= 0 && end > start)
        return layout.substring(elementStart, end)
    }

    @Test
    fun `every controller tab stays on one line`() {
        listOf("btnPageController", "btnPageStats", "btnPageWalls").forEach { id ->
            val block = tabBlock(id)
            assertTrue(
                "$id must not wrap: $block",
                block.contains("android:maxLines=\"1\"")
            )
            assertTrue(
                "$id must not be clipped without shrinking: $block",
                block.contains("android:autoSizeTextType=\"uniform\"")
            )
        }
    }

    @Test
    fun `the Macros tab keeps its label and a bounded shrink range`() {
        val macros = tabBlock("btnPageController")

        assertTrue(macros.contains("android:text=\"Macros\""))
        assertTrue("must never grow past the designed size", macros.contains("android:autoSizeMaxTextSize=\"11sp\""))
        assertTrue("must stay legible when narrow", macros.contains("android:autoSizeMinTextSize=\"7sp\""))
        assertNotNull("auto-size needs a step", macros.indexOf("android:autoSizeStepGranularity"))
    }

    @Test
    fun `tabs still share the row instead of forcing a wider controller`() {
        listOf("btnPageController", "btnPageStats", "btnPageWalls").forEach { id ->
            val block = tabBlock(id)
            assertTrue("$id must keep its weight", block.contains("android:layout_weight=\"1\""))
            assertTrue("$id must stay 0dp inside the weight row", block.contains("android:layout_width=\"0dp\""))
        }
    }
}
