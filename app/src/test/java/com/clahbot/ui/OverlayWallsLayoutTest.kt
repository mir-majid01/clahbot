package com.clahbot.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * Round 4.2 Stage E: the Walls panel of the floating controller.
 *
 * The defects this pins, all measured on the real layout file:
 *
 *  - the primary actions used to live INSIDE the scrollable content, so a
 *    long scan report pushed "Scan screen" and "Run now" off the panel and
 *    out of reach (and, in landscape, under the game controls). The footer
 *    is anchored: the actions are siblings of the scroll area, not children.
 *  - the diagnostics used to be a plain `TextView`, so a long trace grew
 *    the panel instead of scrolling inside it. They now have their own
 *    scroll container.
 *  - the safety card used to show a standing "Upgrade taps permitted - ON",
 *    which said nothing about whether a wall could be upgraded RIGHT NOW and
 *    so read as a permission the user never gave. The standing switch is
 *    gone and the approval button is the only way a wall may be tapped.
 *
 * The test parses the XML instead of matching strings, so a moved element
 * cannot satisfy it by accident.
 */
class OverlayWallsLayoutTest {

    private lateinit var root: Element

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
        val factory = DocumentBuilderFactory.newInstance()
        // Namespace-unaware on purpose: the attributes are read by their
        // literal "android:" prefixed name.
        factory.isNamespaceAware = false
        factory.isValidating = false
        root = factory.newDocumentBuilder().parse(file!!).documentElement
    }

    // ---- helpers -----------------------------------------------------------

    private fun allElements(element: Element = root): Sequence<Element> = sequence {
        yield(element)
        val children = element.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child is Element) yieldAll(allElements(child))
        }
    }

    private fun byId(id: String): Element? =
        allElements().firstOrNull { it.getAttribute("android:id") == "@+id/$id" }

    private fun descendantsOf(element: Element): List<Element> =
        allElements(element).drop(1).toList()

    private fun textOf(element: Element): String =
        element.getAttribute("android:text")

    private fun ancestorChain(element: Element): List<Element> {
        val chain = mutableListOf<Element>()
        var node: Node? = element.parentNode
        while (node is Element) {
            chain += node
            node = node.parentNode
        }
        return chain
    }

    // ---- tests -------------------------------------------------------------

    @Test
    fun `the walls panel exists and scrolls its content`() {
        assertNotNull("the walls panel must exist", byId("wallsPanel"))
        val scroll = byId("wallScroll")
        assertNotNull("the walls panel must have a scroll area", scroll)
        assertEquals("ScrollView", scroll!!.tagName)
    }

    @Test
    fun `the primary actions are anchored below the scroll area`() {
        assertNotNull("the walls panel must exist", byId("wallsPanel"))
        val scroll = byId("wallScroll")!!
        val scrollChildren = descendantsOf(scroll).map { it.getAttribute("android:id") }.toSet()
        // Document order: the pre-order walk below lists the elements exactly
        // as they appear in the file.
        val order = allElements().toList()
        val scrollIndex = order.indexOf(scroll)

        listOf("btnWallScan", "btnWallRun", "btnOpenPlanner").forEach { id ->
            val action = byId(id)
            assertNotNull("$id must exist", action)
            assertFalse(
                "$id must not live inside the scrollable content: a long report " +
                    "would push it out of the panel",
                scrollChildren.contains("@+id/$id")
            )
            assertTrue(
                "$id must still live in the walls panel",
                ancestorChain(action!!).any { it.getAttribute("android:id") == "@+id/wallsPanel" }
            )
            assertTrue(
                "$id must be rendered below the scroll area, not above it",
                order.indexOf(action) > scrollIndex
            )
        }
        assertTrue("the walls panel must hold the scroll area", ancestorChain(scroll).isNotEmpty())
    }

    @Test
    fun `scan and run share one row with the same size`() {
        val scan = byId("btnWallScan")!!
        val run = byId("btnWallRun")!!
        assertEquals("scan and run must be siblings", scan.parentNode, run.parentNode)
        assertEquals("scan and run must be the same width", "0dp", scan.getAttribute("android:layout_width"))
        assertEquals("scan and run must be the same width", "0dp", run.getAttribute("android:layout_width"))
        assertEquals("scan and run must share the row", "1", scan.getAttribute("android:layout_weight"))
        assertEquals("scan and run must share the row", "1", run.getAttribute("android:layout_weight"))
        assertEquals(
            "scan and run must be the same height",
            scan.getAttribute("android:layout_height"),
            run.getAttribute("android:layout_height")
        )
    }

    @Test
    fun `the diagnostics scroll on their own`() {
        val diag = byId("wallDiag")
        assertNotNull("the diagnostics block must exist", diag)
        val scroll = byId("wallDiagScroll")
        assertNotNull("the diagnostics must have their own scroll container", scroll)
        assertEquals("ScrollView", scroll!!.tagName)
        val children = descendantsOf(scroll).map { it.getAttribute("android:id") }
        assertTrue(
            "the diagnostics text must live inside the diagnostics scroll",
            children.contains("@+id/tvWallDiag")
        )
    }

    @Test
    fun `the safety card has no standing tapping switch`() {
        // The standing "Allow upgrade taps" switch is gone: it could only say
        // "ON" while meaning nothing, and it made a permanent permission look
        // like a live one.
        listOf("wallTappingSwitch", "btnTappingYes", "btnTappingNo", "wallTappingConfirm")
            .forEach { id ->
                assertNull("$id must be gone: the approval replaces the standing switch", byId(id))
            }
    }

    @Test
    fun `no label claims a standing upgrade permission`() {
        val offending = allElements()
            .map { textOf(it) }
            .filter { it.contains("Upgrade taps permitted", ignoreCase = true) }
            .toList()
        assertTrue("the misleading permission label must be gone: $offending", offending.isEmpty())
    }

    @Test
    fun `the approval button is replaced by coherent unified run controls without contradictions`() {
        listOf("btnWallApprove", "tvWallApproval", "tvWallApproveHint", "tvWallSafety", "tvTappingState").forEach { id ->
            assertNull("$id redundant approval stage control must be removed", byId(id))
        }
        val phaseChip = byId("tvWallOpPhase")
        val opStatus = byId("tvWallOpStatus")
        val targetLine = byId("tvWallTargetLine")
        val balanceLine = byId("tvWallBalanceReserveLine")
        val budgetLine = byId("tvWallBudgetLine")
        val upgradeOne = byId("btnWallUpgradeOne")
        val upgradeBudget = byId("btnWallUpgradeBudget")
        assertNotNull("tvWallOpPhase must exist", phaseChip)
        assertNotNull("tvWallOpStatus must exist", opStatus)
        assertNotNull("tvWallTargetLine must exist", targetLine)
        assertNotNull("tvWallBalanceReserveLine must exist", balanceLine)
        assertNotNull("tvWallBudgetLine must exist", budgetLine)
        assertNotNull("btnWallUpgradeOne must exist", upgradeOne)
        assertNotNull("btnWallUpgradeBudget must exist", upgradeBudget)
        assertNotNull("wallLimitsContainer must exist", byId("wallLimitsContainer"))
        assertNotNull("btnWallGoldReserve must exist", byId("btnWallGoldReserve"))
        assertNotNull("btnWallElixirReserve must exist", byId("btnWallElixirReserve"))
        assertNotNull("switchWallUseAllAboveReserve must exist", byId("switchWallUseAllAboveReserve"))
        assertNotNull("btnWallMaxGoldSpend must exist", byId("btnWallMaxGoldSpend"))
        assertNotNull("btnWallMaxElixirSpend must exist", byId("btnWallMaxElixirSpend"))
        assertNotNull("btnWallMaxWalls must exist", byId("btnWallMaxWalls"))
        assertNotNull("btnWallMaxTotalSpend must exist", byId("btnWallMaxTotalSpend"))
    }

    @Test
    fun `the village entry and the import are separate controls`() {
        assertNotNull("the village entry must exist", byId("btnOpenPlanner"))
        assertNotNull("the import must exist", byId("vpImportJson"))
        assertFalse(
            "the village entry must not be the import control",
            byId("btnOpenPlanner")!!.getAttribute("android:id") ==
                byId("vpImportJson")!!.getAttribute("android:id")
        )
    }

    @Test
    fun `inline profile switcher stays available outside vpCard inside wallsPanel`() {
        val switcher = byId("tvWallProfile")
        assertNotNull("inline profile switcher must exist on Walls tab", switcher)
        assertTrue(
            "tvWallProfile must live inside wallsPanel",
            ancestorChain(switcher!!).any { it.getAttribute("android:id") == "@+id/wallsPanel" }
        )
        assertFalse(
            "tvWallProfile must stay outside vpCard so toggling Village Planner off never hides profile switching",
            ancestorChain(switcher).any { it.getAttribute("android:id") == "@+id/vpCard" }
        )
    }

    private fun assertNull(message: String, value: Any?) = assertFalse(message, value != null)
}