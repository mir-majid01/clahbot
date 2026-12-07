package com.clahbot.walls

import com.clahbot.game.GameState
import com.clahbot.game.ScreenBox
import com.clahbot.game.ScreenObservation
import com.clahbot.ocr.BuilderFaceKind
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.ocr.ResourceKind
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Round 4.1 scanner gate: the traversal may only start on a positively
 * identified Wall list.
 *
 * The defect being pinned: Run now opened the build menu, scrolled it to the
 * bottom, and reported eight viewports with zero wall rows. That menu lists
 * traps, buildings and heroes and was never the Wall list, so the honest
 * outcome is WRONG_SCREEN with no swipe and no bottom.
 */
class WallScreenGateTest {

    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("clahbot-screen-gate").toFile()
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun repository() = AutoWallsRepository(
        File(directory, "auto_walls_config.json"),
        File(directory, "auto_walls_run.json"),
        File(directory, "auto_walls_history.json"),
        File(directory, "auto_walls_trigger.json"),
        File(directory, "auto_walls_scan.json"),
    )

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrLine(text, OcrBox(left, top, right, bottom), emptyList())

    private val header = line("Buildings & Heroes", 300, 100, 800, 140)

    /** A right-hand list row with a real price, so the menu looks "open". */
    private fun row(title: String, price: String, top: Int): List<OcrLine> = listOf(
        line("12", 620, top, 660, top + 34),
        line(title, 700, top, 900, top + 34),
        line(price, 920, top, 1040, top + 34),
    )

    private fun frame(
        lines: List<OcrLine>,
        state: GameState = GameState.UPGRADE_PANEL,
    ): WallFrame {
        val observation = ScreenObservation(
            state = state,
            confidence = 0.9f,
            frameWidth = 1080,
            frameHeight = 2400,
        )
        val wallFrame = WallFrame(observation, lines, 1080, 2400) { _: OcrBox ->
            ResourceKind.GOLD
        }
        wallFrame.builderFaceAt = { _: OcrBox -> null as BuilderFaceKind? }
        return wallFrame
    }

    private fun homeFrame() = frame(emptyList(), state = GameState.HOME)

    /** The menu in the screenshots: traps, buildings and heroes, no walls. */
    private fun buildingsMenuFrame() = frame(
        listOf(header) +
            row("Cannon", "1,800,000", 300) +
            row("Archer Tower", "2,000,000", 360) +
            row("Giant Bomb", "1,600,000", 420) +
            row("Barbarian King", "25,000", 480)
    )

    private fun wallListFrame() = frame(
        listOf(header) +
            listOf(
                line("17", 620, 300, 660, 334),
                line("Wall x 317", 700, 300, 900, 334),
                line("2,500,000", 920, 300, 1040, 334),
            ) +
            listOf(
                line("16", 620, 360, 660, 394),
                line("Wall x 275", 700, 360, 900, 394),
                line("1,500,000", 920, 360, 1040, 394),
            )
    )

    private class FakeDevice(vararg frames: WallFrame) : WallDevice {
        val queue = ArrayDeque(frames.toList())
        var last: WallFrame? = null
        var scrolls = 0
        var taps = 0
        var keepLastFrame = true

        override var scanOwnerId: Long = 0L

        override suspend fun observe(): WallFrame? {
            val next = queue.removeFirstOrNull() ?: if (keepLastFrame) last else null
            if (next != null) last = next
            return next
        }

        override suspend fun observeAgain(): WallFrame? = last

        override suspend fun tap(box: ScreenBox): Boolean {
            taps++
            return true
        }

        override suspend fun tapBuildButton(box: ScreenBox): Boolean {
            taps++
            return true
        }

        override suspend fun scroll(panel: WallListTraversal.WallListPanel?): Boolean {
            scrolls++
            return true
        }

        val scrollBackCalls = mutableListOf<Int>()

        override suspend fun scrollBack(
            steps: Int,
            panel: WallListTraversal.WallListPanel?,
        ): Int {
            scrollBackCalls += steps
            return steps
        }

        override suspend fun wait(ms: Long) = Unit

        override fun now(): Long = 0L

        override fun endWallTxn() = Unit
    }

    private fun scanner(device: WallDevice) = AutoWallsScanner(
        repository = repository(),
        device = device,
        foreground = { "com.supercell.clashofclans" },
        profileTag = { "#QP2YG0JRJ" },
    )

    @Test
    fun `run now traverses a buildings menu and refuses when it has no Wall entry`() = runBlocking {
        // Round 4.2: the Build menu is not refused on its entry frame any more
        // (the Wall entry can be below the fold). Discovery gets a bounded
        // budget, proves the menu stopped moving, then refuses honestly and
        // restores the menu. It never starts a traversal.
        val device = FakeDevice(homeFrame(), buildingsMenuFrame(), buildingsMenuFrame())

        val report = scanner(device).runNow()

        assertEquals("the Build menu is still opened once", 1, device.taps)
        assertEquals(
            "discovery scrolls until two proven no-movement swipes",
            2,
            device.scrolls
        )
        assertFalse("a wrong menu has no bottom", report.bottomReached)
        assertEquals("no traversal, so no viewport", 0, report.viewports)
        assertTrue(report.candidates.isEmpty())
        assertNotNull(report.reason)
        assertTrue(
            "the refusal must name the traversed menu: " + report.reason,
            report.reason!!.contains(WallListVerifier.WALL_ENTRY_NOT_FOUND)
        )
        assertTrue(
            "the refusal must quote what the menu actually lists: " + report.reason,
            report.reason!!.contains("Cannon")
        )
        assertEquals(ScanOutcome.BOTTOM_UNCONFIRMED, report.outcome)
        assertTrue(report.scanNote!!.contains(WallListVerifier.WALL_ENTRY_NOT_FOUND))
        assertEquals("the traversed menu is put back", listOf(2), device.scrollBackCalls)
    }

    @Test
    fun `a manual scan of the buildings menu reports open menu without WRONG_SCREEN or swipes`() = runBlocking {
        val device = FakeDevice(buildingsMenuFrame(), buildingsMenuFrame())

        val report = scanner(device).scan()

        assertEquals(0, device.scrolls)
        assertEquals(0, device.taps)
        assertFalse(report.bottomReached)
        assertEquals(0, report.viewports)
        assertFalse(
            "open Buildings & Heroes menu must not be labeled WRONG_SCREEN: ${report.reason}",
            report.reason!!.contains(WallListVerifier.WRONG_SCREEN)
        )
        assertTrue(report.reason!!.contains("Buildings & Heroes is open"))
        assertTrue(report.reason!!.contains("Cannon"))
    }

    @Test
    fun `an empty wall list cannot be reported as an empty village`() = runBlocking {
        // Header readable, list provably "open", not a single wall row: the
        // scan must not scroll or claim the village has no walls.
        val device = FakeDevice(frame(listOf(header)))

        val report = scanner(device).scan()

        assertEquals(0, device.scrolls)
        assertFalse(report.bottomReached)
        assertFalse(report.reason!!.contains(WallListVerifier.WRONG_SCREEN))
        assertTrue(report.reason!!.contains("Buildings & Heroes is open"))
        assertTrue("zero rows are not an empty village", report.candidates.isEmpty())
    }

    @Test
    fun `Build menu with walls outside viewport distinguishes manual Scan screen from Run now`() = runBlocking {
        val wallMenu = wallListFrame()
        val aboveOrBelowWalls = buildingsMenuFrame()

        // Manual Scan screen on Build menu scrolled away from walls must NOT navigate/scroll
        val manualDevice = FakeDevice(aboveOrBelowWalls)
        val manualReport = scanner(manualDevice).scan()
        assertEquals(0, manualDevice.scrolls)
        assertEquals(0, manualDevice.taps)
        assertTrue(manualReport.reason!!.contains("Buildings & Heroes is open"))
        assertFalse(manualReport.reason!!.contains(WallListVerifier.WRONG_SCREEN))

        // Run now on the same open Build menu scrolls cleanly to locate the Wall row
        val runNowDevice = FakeDevice(aboveOrBelowWalls, wallMenu, wallMenu, wallMenu).apply {
            keepLastFrame = true
        }
        val runNowReport = scanner(runNowDevice).runNow()
        assertTrue(runNowDevice.scrolls > 0)
        assertTrue(runNowReport.bottomReached)
        assertTrue(runNowReport.candidates.isNotEmpty())
    }

    @Test
    fun `a genuine unrelated screen with a close control is reported as WRONG_SCREEN`() = runBlocking {
        val unrelated = frame(
            lines = listOf(
                line("Pet Upgrades", 300, 200, 600, 250),
                line("Mighty Yak", 700, 320, 920, 360),
                line("Close", 930, 60, 1020, 110),
            ),
            state = GameState.UNKNOWN,
        )
        val device = FakeDevice(unrelated)

        val report = scanner(device).scan()

        assertEquals(0, device.scrolls)
        assertEquals(0, report.viewports)
        assertTrue(
            "expected WRONG_SCREEN for unrelated menu, got: ${report.reason}",
            report.reason!!.contains(WallListVerifier.WRONG_SCREEN)
        )
    }

    @Test
    fun `run now scans a positively identified wall list`() = runBlocking {
        val device = FakeDevice(homeFrame(), wallListFrame(), wallListFrame(), wallListFrame())

        val report = scanner(device).runNow()

        assertEquals(1, device.taps)
        assertTrue("the proven wall list must be traversed", device.scrolls > 0)
        assertTrue(report.bottomReached)
        assertTrue(report.candidates.isNotEmpty())
        assertFalse(
            "a proven wall list must not be refused: " + report.reason,
            report.reason?.contains(WallListVerifier.WRONG_SCREEN) == true
        )
    }

    @Test
    fun `the refusal leaves the list where it was`() = runBlocking {
        val device = FakeDevice(buildingsMenuFrame())

        scanner(device).scan()

        assertEquals("nothing moved, so nothing is restored", 0, device.scrolls)
        assertEquals(0, device.taps)
    }
}
