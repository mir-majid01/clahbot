package com.clahbot.walls

import com.clahbot.game.GameState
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
 * Target following through the production scanner: the scan stops on evidence
 * without a further swipe, leaves the list in place when it found the row,
 * restores after a failed follow, and never taps.
 */
class AutoWallsScannerTargetTest {

    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("clahbot-target-follow").toFile()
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

    private fun rowLines(level: Int, count: Int, price: String, top: Int): List<OcrLine> = listOf(
        line("$level", 40, top, 120, top + 40),
        line("Wall x $count", 200, top, 500, top + 40),
        line(price, 700, top, 1000, top + 40),
    )

    private fun frame(rows: List<List<OcrLine>>): WallFrame {
        val observation = ScreenObservation(
            state = GameState.UPGRADE_PANEL,
            confidence = 0.9f,
            frameWidth = 1080,
            frameHeight = 2400,
        )
        return WallFrame(
            observation = observation,
            lines = listOf(header) + rows.flatten(),
            width = 1080,
            height = 2400,
            classify = { ResourceKind.GOLD },
        )
    }

    private fun otherFrame(top: Int = 300) = frame(listOf(rowLines(12, 100, "3,000,000", top)))

    private fun targetFrame(top: Int = 300) = frame(listOf(rowLines(13, 297, "2,000,000", top)))

    private val spec = WallTargetSpec(
        mode = TargetMode.EXPLICIT,
        level = 13,
        count = 297,
        price = 2_000_000,
        currency = "gold",
    )

    private class FakeDevice(vararg frames: WallFrame) : WallDevice {
        val queue = ArrayDeque(frames.toList())
        var last: WallFrame? = null
        var scrolls = 0
        val scrollBackCalls = mutableListOf<Int>()
        var taps = 0
        var keepLastFrame = true

        override var scanOwnerId: Long = 0L

        override suspend fun observe(): WallFrame? {
            val next = queue.removeFirstOrNull() ?: if (keepLastFrame) last else null
            if (next != null) last = next
            return next
        }

        override suspend fun observeAgain(): WallFrame? = last

        override suspend fun tap(box: com.clahbot.game.ScreenBox): Boolean {
            taps++
            return true
        }

        override suspend fun scroll(panel: WallListTraversal.WallListPanel?): Boolean {
            scrolls++
            return true
        }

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

    private fun scanner(device: WallDevice, target: WallTargetSpec) = AutoWallsScanner(
        repository = repository(),
        device = device,
        foreground = { "com.supercell.clashofclans" },
        profileTag = { "#QP2YG0JRJ" },
        target = target,
    )

    @Test
    fun `a target in the first viewport stops before any swipe`() = runBlocking {
        val device = FakeDevice(targetFrame())
        val report = scanner(device, spec).scan()

        assertNotNull(report.target)
        assertEquals(TargetFollowStatus.FOUND, report.target!!.status)
        assertTrue(report.target!!.stoppedEarly)
        assertEquals(1, report.target!!.viewport)
        assertEquals(0, device.scrolls)
        assertTrue(device.scrollBackCalls.isEmpty())
        // The list was left exactly where the row was proven.
        assertFalse(report.bottomReached)
        assertEquals(0, device.taps)
    }

    @Test
    fun `a target found after one scroll stops there without restoring`() = runBlocking {
        val device = FakeDevice(otherFrame(), targetFrame())
        val report = scanner(device, spec).scan()

        assertEquals(TargetFollowStatus.FOUND, report.target!!.status)
        assertEquals(2, report.target!!.viewport)
        assertEquals(1, device.scrolls)
        assertTrue("no restore after a confirmed target stop", device.scrollBackCalls.isEmpty())
        assertEquals(13, report.target!!.level)
        assertNotNull(report.target!!.rowId)
        assertEquals(0, device.taps)
    }

    @Test
    fun `a target absent at the bottom is reported and the list is restored`() = runBlocking {
        val device = FakeDevice(otherFrame(), otherFrame(), otherFrame())
        val report = scanner(device, spec).scan()

        val follow = report.target!!
        assertEquals(TargetFollowStatus.NOT_FOUND, follow.status)
        assertFalse(follow.found)
        assertTrue(follow.detail.contains("bottom"))
        assertTrue(device.scrollBackCalls.isNotEmpty())
        assertEquals(0, device.taps)
    }

    @Test
    fun `two matching rows abort before a gesture`() = runBlocking {
        val device = FakeDevice(
            frame(
                listOf(
                    rowLines(13, 297, "2,000,000", 300),
                    rowLines(13, 297, "2,000,000", 400),
                )
            )
        )
        val report = scanner(device, spec).scan()

        assertEquals(TargetFollowStatus.AMBIGUOUS, report.target!!.status)
        assertEquals(0, device.scrolls)
        assertTrue(device.scrollBackCalls.isEmpty())
        assertEquals(0, device.taps)
    }

    @Test
    fun `a changed identity aborts instead of following a different row`() = runBlocking {
        val device = FakeDevice(frame(listOf(rowLines(13, 296, "2,000,000", 300))))
        val report = scanner(device, spec).scan()

        assertEquals(TargetFollowStatus.IDENTITY_CHANGED, report.target!!.status)
        assertEquals(0, device.scrolls)
        assertEquals(0, device.taps)
    }

    @Test
    fun `an ordinary scan records no target evidence`() = runBlocking {
        val device = FakeDevice(otherFrame(), otherFrame(), otherFrame())
        val report = AutoWallsScanner(
            repository = repository(),
            device = device,
            foreground = { "com.supercell.clashofclans" },
            profileTag = { "#QP2YG0JRJ" },
        ).scan()

        assertEquals(null, report.target)
    }
}
