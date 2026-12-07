package com.clahbot.walls

import com.clahbot.game.GameState
import com.clahbot.game.ScreenObservation
import com.clahbot.gesture.ScanGate
import com.clahbot.ocr.BuilderFaceKind
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.ocr.ResourceKind
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The controlled scan loop: stop rules for empty viewports, bottom detection
 * that must be verified against actual list movement, scroll restore after
 * every outcome (cancellation included), and exclusive screen ownership while
 * the scanner scrolls the list. Everything runs through the real production
 * pipeline — [AutoWallsScanner] over a fake [WallDevice] whose frames are read
 * by the real [WallDiscovery].
 */
class AutoWallsScannerTest {

    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("clahbot-auto-walls-scanner").toFile()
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
        File(directory, "auto_walls_scan.json")
    )

    // ---- frames ------------------------------------------------------------

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrLine(text, OcrBox(left, top, right, bottom), emptyList())

    private val header = line("Buildings & Heroes", 300, 100, 800, 140)

    /**
     * One wall-level group row: badge level, "Wall x N" label, price on one
     * line. A null price models a viewport where the price (and with it the
     * currency icon) was unreadable — a PARTIAL row.
     */
    private fun wallRow(level: Int, count: Int, price: String?, top: Int): List<OcrLine> {
        val lines = mutableListOf(
            line("$level", 40, top, 120, top + 40),
            line("Wall x $count", 200, top, 500, top + 40)
        )
        if (price != null) lines += line(price, 700, top, 1000, top + 40)
        return lines
    }

    private fun frame(
        lines: List<OcrLine>,
        currencyTop: Int? = null,
        face: BuilderFaceKind? = null
    ): WallFrame {
        val observation = ScreenObservation(
            state = GameState.UPGRADE_PANEL,
            confidence = 0.9f,
            frameWidth = 1080,
            frameHeight = 2400
        )
        val wallFrame = WallFrame(observation, listOf(header) + lines, 1080, 2400) { box ->
            if (currencyTop != null && box.top == currencyTop) ResourceKind.GOLD else null
        }
        wallFrame.builderFaceAt = { face }
        return wallFrame
    }

    // ---- fake device -------------------------------------------------------

    private class FakeDevice(vararg frames: WallFrame) : WallDevice {
        val queue = ArrayDeque(frames.toList())
        var scrolls = 0
        var scrollResult = true
        val scrollBackCalls = mutableListOf<Int>()
        val scrollUpCalls = mutableListOf<Int>()
        /** The measured panel the scanner passed to every scroll, in order. */
        val panelsSeen = mutableListOf<WallListTraversal.WallListPanel?>()
        val firstObserved = CompletableDeferred<Unit>()
        val afterScroll = CompletableDeferred<Unit>()
        /** When true, wait() suspends until the caller cancels the scan. */
        var waitSuspends = false
        /**
         * When true the fake keeps showing its last frame after the queued
         * frames run out (a real screen does not go blank). Off by default so
         * the "capture failed after scrolling" path stays reachable.
         */
        var keepLastFrame = false
        /** Scan-gate state observed at every device call, for exclusivity checks. */
        val gateStateDuringCalls = mutableListOf<Boolean>()
        /** The scan owner id seen at every device call. */
        val scanOwnerIds = mutableListOf<Long>()

        override var scanOwnerId: Long = 0L

        override suspend fun observe(): WallFrame? {
            firstObserved.complete(Unit)
            gateStateDuringCalls += ScanGate.isActive()
            scanOwnerIds += scanOwnerId
            val next = queue.removeFirstOrNull() ?: if (keepLastFrame) lastObservedFrame else null
            if (next != null) lastObservedFrame = next
            return next
        }

        val freshCaptures = ArrayDeque<WallFrame>()
        var observeAgainCalls = 0

        /**
         * A builder/field re-read captures the same screen again. It must not
         * consume the scripted queue, which models successive screens across
         * scrolls. Tests simulating bounded fresh retries can enqueue frames in
         * [freshCaptures].
         */
        override suspend fun observeAgain(): WallFrame? {
            observeAgainCalls++
            gateStateDuringCalls += ScanGate.isActive()
            scanOwnerIds += scanOwnerId
            val nextFresh = freshCaptures.removeFirstOrNull()
            if (nextFresh != null) {
                lastObservedFrame = nextFresh
                return nextFresh
            }
            return lastObservedFrame
        }

        private var lastObservedFrame: WallFrame? = null

        override suspend fun tap(box: com.clahbot.game.ScreenBox): Boolean = false

        /** Whether the one Run-now navigation tap succeeds. */
        var buildTapResult = true
        /** The boxes Run now navigated with, in order. */
        val buildTapBoxes = mutableListOf<com.clahbot.game.ScreenBox>()

        override suspend fun tapBuildButton(box: com.clahbot.game.ScreenBox): Boolean {
            buildTapBoxes += box
            gateStateDuringCalls += ScanGate.isActive()
            scanOwnerIds += scanOwnerId
            return buildTapResult
        }

        /** Whether the plain `Wall` navigation-row tap succeeds. */
        var wallEntryTapResult = true
        /** The boxes the Wall navigation row was tapped at, in order. */
        val wallEntryTapBoxes = mutableListOf<com.clahbot.game.ScreenBox>()

        override suspend fun tapWallEntry(box: com.clahbot.game.ScreenBox): Boolean {
            wallEntryTapBoxes += box
            gateStateDuringCalls += ScanGate.isActive()
            scanOwnerIds += scanOwnerId
            return wallEntryTapResult
        }

        override suspend fun scroll(panel: WallListTraversal.WallListPanel?): Boolean {
            scrolls++
            panelsSeen += panel
            lastObservedFrame = queue.lastOrNull()
                ?: if (keepLastFrame) lastObservedFrame else null
            gateStateDuringCalls += ScanGate.isActive()
            scanOwnerIds += scanOwnerId
            afterScroll.complete(Unit)
            return scrollResult
        }

        override suspend fun scrollBack(steps: Int, panel: WallListTraversal.WallListPanel?): Int {
            scrollBackCalls += steps
            scanOwnerIds += scanOwnerId
            return steps
        }

        override suspend fun scrollUp(panel: WallListTraversal.WallListPanel?): Boolean {
            scrollUpCalls += 1
            scanOwnerIds += scanOwnerId
            return true
        }

        override suspend fun wait(ms: Long) {
            if (waitSuspends) awaitCancellation()
        }

        override fun now(): Long = 1_000L

        override fun endWallTxn() = Unit
    }

    private fun scanner(
        device: WallDevice,
        logs: MutableList<String>,
        startedAtMillis: Long = 0L,
        clock: () -> Long = System::currentTimeMillis,
        onPhase: (RunNowPhase, String) -> Unit = { _, _ -> },
    ) = AutoWallsScanner(
        repository = repository(),
        device = device,
        now = clock,
        foreground = { "com.supercell.clashofclans" },
        log = { logs += it },
        startedAtMillis = startedAtMillis,
        onPhase = onPhase
    )

    // ---- tests -------------------------------------------------------------

    @Test
    fun `a wall-free menu is refused instead of scanned to its bottom`() {
        // Round 4.1 defect: a menu that lists traps, buildings and heroes was
        // scrolled to its bottom and reported as a wall scan with zero rows.
        // Without a single strict wall row the screen is not the Wall list, so
        // the scan now refuses before the first swipe.
        val top = frame(listOf(line("Suggested upgrades", 200, 300, 600, 340)))
        val middle = frame(listOf(line("Spring Trap 850 000", 200, 300, 600, 340)))
        val device = FakeDevice(top, middle, middle, middle)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals("open Build menu is not scrolled by manual Scan screen", 0, device.scrolls)
        assertEquals(0, report.viewports)
        assertFalse("an un-scrolled menu has no bottom", report.bottomReached)
        assertTrue(report.candidates.isEmpty())
        assertNotNull(report.reason)
        assertFalse(report.reason!!.contains(WallListVerifier.WRONG_SCREEN))
        assertTrue(report.reason!!.contains("Buildings & Heroes is open"))
        assertEquals(0, device.scrollBackCalls.size)
    }

    @Test
    fun `a single viewport without wall rows is refused, not scrolled`() {
        // The panel is structurally open but holds no wall row: identity is
        // unproven, so no swipe is sent and nothing is concluded.
        val device = FakeDevice(
            frame(listOf(line("Suggested upgrades", 200, 300, 600, 340)))
        )
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(0, device.scrolls)
        assertEquals(0, report.viewports)
        assertFalse(report.bottomReached)
        assertTrue(report.candidates.isEmpty())
        assertNotNull(report.reason)
        assertFalse(report.reason!!.contains(WallListVerifier.WRONG_SCREEN))
        assertTrue(report.reason!!.contains("Buildings & Heroes is open"))
        assertEquals(0, device.scrollBackCalls.size)
    }

    /** A frame where the list header failed to read (the 10:52:55 failure). */
    private fun frameWithoutHeader(
        lines: List<OcrLine>,
        state: GameState = GameState.UPGRADE_PANEL,
        face: BuilderFaceKind? = null
    ): WallFrame {
        val observation = ScreenObservation(
            state = state,
            confidence = 0.9f,
            frameWidth = 1080,
            frameHeight = 2400
        )
        val wallFrame = WallFrame(observation, lines, 1080, 2400) { null }
        wallFrame.builderFaceAt = { face }
        return wallFrame
    }

    @Test
    fun `a missed header read is retried with read-only captures instead of refusing`() {
        // Device recording: with the list plainly open, one scan refused while
        // the next attempt on the same screen succeeded. A flaky header OCR
        // pass must not abort the scan: re-capture read-only (never scroll
        // before those retries) and only refuse after the retries also miss.
        val device = FakeDevice(
            frameWithoutHeader(listOf(line("Suggested upgrades", 200, 300, 600, 340))),
            frameWithoutHeader(listOf(line("Suggested upgrades", 200, 300, 600, 340))),
            // Round 4.1: the third frame must hold a wall row, because the scan
            // may only start on a positively identified Wall list.
            frame(wallRow(17, 317, "2 500 000", 300))
        )
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        // The scan proceeded to reading the list. The two header retries used
        // no scroll; the one scroll in the count is the ordinary "the visible
        // section had no wall rows, look further down" attempt.
        assertEquals(1, device.scrolls)
        assertEquals(1, report.viewports)
        // The identified frame carries a wall row whose price/currency did not
        // read, so nothing is eligible; the scan still ran (it was not refused).
        assertTrue(report.candidates.isNotEmpty())
        assertTrue(
            "the reason must explain the empty selection: " + report.reason,
            report.reason!!.contains("none pass Pay with")
        )
        assertTrue(report.scanNote!!.contains("capture failed"))
        assertEquals(listOf(1), device.scrollBackCalls)
    }

    @Test
    fun `a refused scan still reports the builders visible on the frame`() {
        // Device recording: on the refusal frame the `0/6 | 1/2 | 0/1` strip
        // was plainly visible, yet the panel said "Builders: not detected".
        val device = FakeDevice(
            frameWithoutHeader(
                listOf(
                    line("Home village", 100, 200, 500, 240),
                    OcrLine("0/6", OcrBox(600, 2200, 700, 2260), emptyList())
                ),
                face = BuilderFaceKind.REGULAR
            )
        )
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertTrue(report.reason!!.contains("Buildings & Heroes"))
        assertEquals("NONE_AVAILABLE", report.builderStatus)
        assertEquals(0, report.builderFree)
        assertEquals(6, report.builderTotal)
        assertEquals(6, report.builderBusy)
        assertTrue(report.builderDetected)
        assertEquals(0.90f, report.builderConfidence, 0.0001f)
        assertEquals(0, device.scrolls)
        assertTrue(device.scrollBackCalls.isEmpty())
    }

    @Test
    fun `a merged duplicate does not end the scan while the list provably moves`() {
        // Viewport 2 re-reads the same wall group, but this time its price was
        // unreadable. It merges into the known row (added = 0) and the list
        // content DID change between the frames, so this must not be called the
        // bottom — the scan continues past it.
        val frameA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val frameB = frame(wallRow(17, 317, null, 300), currencyTop = 300)
        val device = FakeDevice(frameA, frameB)
        val logs = mutableListOf<String>()

        runBlocking {
            val job = async(start = CoroutineStart.DEFAULT) { scanner(device, logs).scan() }
            val report = job.await()
            // Every device call of the scan ran while the scan owned the
            // screen (recorded inside the fake, so it is race-free).
            assertTrue(
                "gate states recorded: " + device.gateStateDuringCalls,
                device.gateStateDuringCalls.isNotEmpty()
            )
            assertTrue(
                "gate held during every device call: " + device.gateStateDuringCalls,
                device.gateStateDuringCalls.all { it }
            )
            assertFalse(ScanGate.isActive())

            // The duplicate did NOT end the scan: it scrolled on past it
            // (two swipes) instead of declaring the bottom at viewport 2. The
            // queue then ran out and the loop ended with a capture note.
            // Losing the price is not positional movement, so the second frame
            // does not add a distinct viewport.
            assertEquals(2, device.scrolls)
            assertEquals(1, report.viewports)
            assertFalse(report.bottomReached)
            assertEquals(1, report.candidates.size)
            assertEquals(317, report.candidates.single().count)
            // The starting position is restored even on this early end.
            assertEquals(listOf(2), device.scrollBackCalls)
        }
    }

    @Test
    fun `the bottom is declared when two scrolls stop moving the list`() {
        // A completed swipe is not proof of movement: here the list clamps at
        // the end, so consecutive frames are identical. Two such scrolls in a
        // row are the proof; one is not (a late-loading list looks the same).
        val frame = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val device = FakeDevice(frame, frame, frame)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(2, device.scrolls)
        // The list never moved, so there is exactly one viewport POSITION; the
        // two swipes are attempts, not positions.
        assertEquals(1, report.viewports)
        assertTrue(report.bottomReached)
        assertEquals(1, report.candidates.size)
        assertEquals(listOf(2), device.scrollBackCalls)
        assertTrue(logs.any { it.contains("did not move the list") })
    }

    @Test
    fun `an unreadable duplicate followed by two unmoved lists still ends honestly`() {
        // A (price read) -> B (same row, price unreadable) -> B -> B.
        //
        // Round 3.5 Stage D: the first scroll did NOT move the list either —
        // only one price field became unreadable between A and B, and the
        // positional anchors stay at the same place. That frame therefore
        // counts as the first unchanged scroll instead of a movement, so the
        // bottom is confirmed after the second unchanged scroll (B -> B) and
        // the scan ends one viewport earlier than it used to. The rule is
        // unchanged: two consecutive scrolls that provably left the list in
        // place, and never fewer.
        val frameA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val frameB = frame(wallRow(17, 317, null, 300), currencyTop = 300)
        val device = FakeDevice(frameA, frameB, frameB, frameB)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(2, device.scrolls)
        // Neither swipe produced a new position: A and B are the same place.
        assertEquals(1, report.viewports)
        assertTrue(report.bottomReached)
        assertEquals(listOf(2), device.scrollBackCalls)
    }

    @Test
    fun `wall-free viewports do not stop the scan before the real bottom`() {
        // Rows found first, then non-wall rows only. The scan keeps going until
        // the list itself stops moving, instead of stopping after a fixed
        // number of wall-free viewports.
        val frameA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val frameB = frame(listOf(line("Spring Trap 850 000", 200, 300, 600, 340)))
        val frameC = frame(listOf(line("Giant Bomb 1 600 000", 200, 300, 600, 340)))
        val frameD = frame(listOf(line("Air Bomb 300 000", 200, 300, 600, 340)))
        val device = FakeDevice(frameA, frameB, frameC, frameD, frameD, frameD)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(5, device.scrolls)
        // Four distinct positions (A, B, C, D); the two clamped swipes at D
        // are attempts, not new positions.
        assertEquals(4, report.viewports)
        assertTrue(report.bottomReached)
        assertEquals(1, report.candidates.size)
        assertEquals(listOf(5), device.scrollBackCalls)
        assertTrue(logs.any { it.contains("viewport=3 empty") })
    }

    /**
     * Attaches a coarse pixel profile to a frame. The scanner compares these
     * bands only as corroboration; the positional anchors always govern.
     */
    private fun withPixels(frame: WallFrame, band: Int): WallFrame {
        frame.visualProfile = { WallListTraversal.WallVisualProfile(List(24) { band }) }
        return frame
    }

    @Test
    fun `noisy pixels at the true bottom cannot restart the swipe loop`() {
        // Device recording 857735: at the real bottom the rows stayed put while
        // a single changed pixel band (an animation, the loot cart) made the
        // visual signal report movement. The old rule OR-ed the two signals, so
        // every noisy frame reset unchangedScrolls and the scan swiped to its
        // 20-attempt cap. Anchors now govern: rows that did not move are the
        // bottom even when the pixels flicker.
        val top = withPixels(frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300), 10)
        val bottom = withPixels(frame(wallRow(16, 12, "1 000 000", 300), currencyTop = 300), 30)
        val noiseA = withPixels(frame(wallRow(16, 12, "1 000 000", 300), currencyTop = 300), 60)
        val noiseB = withPixels(frame(wallRow(16, 12, "1 000 000", 300), currencyTop = 300), 90)
        val device = FakeDevice(top, bottom, noiseA, noiseB)
        device.keepLastFrame = true
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        // One scroll moves the list, two noisy-but-static scrolls confirm the
        // bottom. The old rule would have needed the full attempt cap.
        assertEquals(3, device.scrolls)
        assertTrue("the real bottom must still be confirmed", report.bottomReached)
        assertTrue(
            "the pixel disagreement must be named, not obeyed: $logs",
            logs.any { it.contains("visual disagreed") && it.contains("anchors govern") }
        )
        assertTrue(
            "the bottom must latch with the machinery reason: $logs",
            logs.any { it.contains("BOTTOM_CONFIRMED") }
        )
        val restore = logs.single { it.contains("scan restore") }
        assertTrue(
            "the stop reason must be recorded: $restore",
            restore.contains("stopReason=bottom-confirmed")
        )
        assertTrue(
            "no gesture may be sent after the bottom is proven: $restore",
            restore.contains("gesturesAfterBottom=0")
        )
        assertTrue(
            "the loop must leave before the suppressed-swipe guard: $logs",
            logs.none { it.contains("BUG scroll suppressed") }
        )
        assertEquals(listOf(3), device.scrollBackCalls)
    }

    @Test
    fun `three consecutive unreadable captures stop the scan honestly`() {
        // The header stays readable, so the menu guard does not fire, but each
        // capture produces no anchors at all. NO_EVIDENCE may never count as
        // movement or as the bottom, and it must not reset the no-movement
        // counter either. A hard unreadable cap stops the scan instead of
        // burning the 20-swipe budget on captures that can never prove
        // anything.
        val readable = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val unreadable = frame(emptyList())
        val device = FakeDevice(readable, unreadable)
        device.keepLastFrame = true
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(
            "the scan must stop at the unreadable cap of 3, not the swipe cap",
            3,
            device.scrolls
        )
        assertFalse("an all-unreadable traversal is not complete", report.bottomReached)
        assertTrue(
            "the stop must say the bottom was not proven: ${report.scanNote}",
            report.scanNote!!.contains("without proving the bottom")
        )
        assertTrue(
            "every unreadable capture must advance the streak: $logs",
            logs.count { it.contains("produced no usable evidence") } >= 3
        )
        val restore = logs.single { it.contains("scan restore") }
        assertTrue(
            "the machinery reason must survive into the restore log: $restore",
            restore.contains("stopReason=unreadable-cap")
        )
        assertTrue(
            "the bottom latch never fired, so no swipe was suppressed: $restore",
            restore.contains("gesturesAfterBottom=0")
        )
    }

    @Test
    fun `an incomplete traversal never emits a complete phase`() {
        // Near-bottom honesty: the list moves once, then the remaining captures
        // prove nothing. The scan stops at the unreadable cap with the bottom
        // unproven, and the Run-now phase stream must say ABORTED instead of
        // COMPLETE so the panel never reports a partial traversal as done.
        val top = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val shifted = frame(wallRow(16, 12, "1 000 000", 300), currencyTop = 300)
        val device = FakeDevice(top, shifted, frame(emptyList()))
        device.keepLastFrame = true
        val logs = mutableListOf<String>()
        val phases = mutableListOf<RunNowPhase>()

        val report = runBlocking {
            scanner(device, logs) { phase, _ -> phases += phase }.scan()
        }

        assertFalse("an unreadable ending is not a completed scan", report.bottomReached)
        assertTrue(
            "the rows actually read must still be reported: ${report.candidates}",
            report.candidates.isNotEmpty()
        )
        assertEquals(
            "the last emitted phase must not be COMPLETE",
            RunNowPhase.ABORTED,
            phases.last()
        )
        assertTrue(
            "no COMPLETE phase may be emitted for a partial traversal: $phases",
            RunNowPhase.COMPLETE !in phases
        )
        assertEquals(2, report.viewports)
        assertEquals(4, device.scrolls)
        assertEquals(listOf(4), device.scrollBackCalls)
    }

    @Test
    fun `a failed scroll stops the scan without a restore`() {
        val frameA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val device = FakeDevice(frameA)
        device.scrollResult = false
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(1, device.scrolls)
        assertEquals(1, report.viewports)
        assertFalse(report.bottomReached)
        assertTrue(report.scanNote!!.contains("could not scroll"))
        assertTrue(device.scrollBackCalls.isEmpty())
    }

    @Test
    fun `cancelling mid-scan still restores the scroll position and releases the gate`() {
        // A decisive builder read on the first frame means no builder re-capture
        // wait happens before the scroll: the only suspension point the test
        // cancels at is the settle wait after the scroll.
        val frameA = frame(
            wallRow(17, 317, "2 500 000", 300) + line("5/6", 820, 1700, 900, 1760),
            currencyTop = 300,
            face = BuilderFaceKind.REGULAR
        )
        val frameB = frame(wallRow(16, 12, "1 000 000", 300), currencyTop = 300)
        val device = FakeDevice(frameA, frameB)
        device.waitSuspends = true
        val logs = mutableListOf<String>()

        runBlocking {
            val job = async { scanner(device, logs).scan() }
            // Deterministic stop: the scan has scrolled once and is waiting
            // for the list to settle when we cancel it.
            device.afterScroll.await()
            assertTrue(ScanGate.isActive())
            job.cancelAndJoin()

            assertEquals(1, device.scrolls)
            assertEquals(listOf(1), device.scrollBackCalls)
            assertFalse(ScanGate.isActive())
            assertTrue(logs.any { it.contains("restore scrolled=1") })
        }
    }

    @Test
    fun `the scan publishes its owner id so the shared authority recognises its own swipe`() {
        val frameA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val frameB = frame(wallRow(16, 12, "1 000 000", 300), currencyTop = 300)
        val device = FakeDevice(frameA, frameB)
        val logs = mutableListOf<String>()

        runBlocking { scanner(device, logs).scan() }

        // Every device call happened while the scan held the gate and knew its
        // own owner id, so the shared GestureAuthority can let the scan's
        // swipe through and refuse everybody else.
        assertTrue(device.scanOwnerIds.isNotEmpty())
        assertTrue(
            "scan owner id must be non-zero during the scan: " + device.scanOwnerIds,
            device.scanOwnerIds.all { it != 0L }
        )
        assertEquals(
            "the scan must use one owner id for the whole scan",
            1,
            device.scanOwnerIds.distinct().size
        )
    }

    @Test
    fun `the restore is verified by signature and corrected with upward swipes when it differs`() {
        // The list signature after the restore differs from the pre-scan top
        // signature: the swipe count is not proof, so the scanner must compare
        // signatures and apply corrective upward swipes until they match.
        val top = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val middle = frame(wallRow(16, 12, "1 000 000", 300), currencyTop = 300)
        val device = FakeDevice(top, middle)
        device.keepLastFrame = true
        val logs = mutableListOf<String>()

        runBlocking { scanner(device, logs).scan() }

        // The restore ran once per scroll the scan performed.
        assertEquals(listOf(device.scrolls), device.scrollBackCalls)
        // The verification found a different list and corrected it.
        assertTrue(
            "a signature mismatch must be logged: " + logs,
            logs.any { it.contains("restore verify MISMATCH") }
        )
        assertTrue(
            "a corrective upward swipe must have been sent: " + logs,
            device.scrollUpCalls.isNotEmpty()
        )
        assertTrue(
            "the corrective swipe must be logged: " + logs,
            logs.any { it.contains("restore corrective swipe") }
        )
    }

    // ---- Round 3.4 Stage A: abort classification ---------------------------

    @Test
    fun `a header miss after a scroll that did not move the list is a stop not an abort`() {
        // Round 3.3 recording: a header miss on a list that never moved must be
        // a stop, not a "screen changed" abort. Round 4.1 moved refusal BEFORE
        // the first swipe when no wall row is visible; Round 4.7 preserves that
        // zero-swipe / zero-tap boundary while reporting accurately that
        // Buildings & Heroes is open (instead of falsely claiming WRONG_SCREEN).
        // The mid-scan phase transition is covered by
        // `a genuine screen transition mid-scan names the phase in its note`.
        val top = frame(listOf(line("Suggested upgrades", 200, 300, 600, 340)))
        val afterScroll = frameWithoutHeader(listOf(line("Suggested upgrades", 200, 300, 600, 340)))
        val device = FakeDevice(top, afterScroll)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals("a wall-free screen is never swiped", 0, device.scrolls)
        assertEquals(0, report.viewports)
        assertFalse(report.bottomReached)
        assertTrue(
            "the refusal must name the open panel instead of WRONG_SCREEN: " + report.reason,
            report.reason!!.contains("Buildings & Heroes is open") &&
                !report.reason!!.contains(WallListVerifier.WRONG_SCREEN)
        )
        assertTrue(
            "a wall-free screen is not a navigation: " + report.reason,
            !report.reason!!.contains("header disappeared")
        )
        assertEquals(0, device.scrollBackCalls.size)
    }

    @Test
    fun `a genuine screen transition mid-scan names the phase in its note`() {
        // A real navigation: the state changes from the panel to a popup and
        // the header is gone. The note must keep "screen changed mid-scan" and
        // name the TRANSITIONING phase, not an unreadable list.
        val frameA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val frameB = frameWithoutHeader(
            listOf(line("Goblin Builder Offer", 200, 300, 600, 340)),
            state = GameState.POPUP
        )
        val device = FakeDevice(frameA, frameB)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(1, device.scrolls)
        assertEquals(2, report.viewports)
        assertNotNull(report.scanNote)
        assertTrue(
            "a real navigation is a screen change: " + report.scanNote,
            report.scanNote!!.contains("screen changed mid-scan")
        )
        assertTrue(
            "the note must name the TRANSITIONING phase: " + report.scanNote,
            report.scanNote!!.contains("TRANSITIONING")
        )
        assertTrue(
            "the phase transition to TRANSITIONING must be logged: " + logs,
            logs.any { it.contains("phase WALL_LIST_VISIBLE -> TRANSITIONING") }
        )
        assertEquals(listOf(1), device.scrollBackCalls)
    }

    @Test
    fun `the header disappearing after a proven traversal keeps the safety abort wording`() {
        // The list provably moved (two different viewports) and THEN the
        // header read failed: a genuine safety abort, wording unchanged.
        val frameA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val frameB = frame(wallRow(16, 12, "1 000 000", 300), currencyTop = 300)
        val frameC = frameWithoutHeader(listOf(line("Suggested upgrades", 200, 300, 600, 340)))
        val device = FakeDevice(frameA, frameB, frameC)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(2, device.scrolls)
        assertEquals(3, report.viewports)
        assertNotNull(report.scanNote)
        assertTrue(
            "a traversal that demonstrated movement must still abort: " + report.scanNote,
            report.scanNote!!.contains("safety abort: header disappeared")
        )
        assertFalse(
            "a moved list must not be called a no-traversal stop: " + report.scanNote,
            report.scanNote!!.contains("no list traversal demonstrated")
        )
        assertFalse(
            "no state change happened, so no transition note: " + report.scanNote,
            report.scanNote!!.contains("screen changed mid-scan")
        )
    }

    @Test
    fun `the restore is not corrected when the signature already matches`() {
        val top = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val same = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val device = FakeDevice(top, same)
        device.keepLastFrame = true
        val logs = mutableListOf<String>()

        runBlocking { scanner(device, logs).scan() }

        assertTrue(
            "a matching signature must be logged: " + logs,
            logs.any { it.contains("restore verify signature matches top") }
        )
        assertTrue(
            "no corrective swipe may be sent when the signature matches: " + logs,
            device.scrollUpCalls.isEmpty()
        )
    }

    // ---- Round 3.5 conflict C1: the scan gate is fail-closed ----------------

    @Test
    fun `C1 a scan that cannot acquire the gate refuses without touching the device`() {
        // A second scan must never observe or scroll the list while a first
        // one holds the gate: previously the failure was only logged and the
        // scan ran un-gated, letting two scans scroll concurrently.
        val device = FakeDevice(frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300))
        val logs = mutableListOf<String>()

        val report = runBlocking {
            assertTrue(ScanGate.begin(9_999L))
            try {
                scanner(device, logs).scan()
            } finally {
                ScanGate.end(9_999L)
            }
        }

        assertFalse(report.captured)
        assertTrue(
            "the report must name the unavailable gate: " + report.reason,
            report.reason!!.contains("scan gate unavailable")
        )
        assertTrue("no wall row may be reported", report.candidates.isEmpty())
        assertTrue(
            "the device must never be observed or scrolled: observed=" +
                device.gateStateDuringCalls + " scrolls=" + device.scrolls,
            device.gateStateDuringCalls.isEmpty() && device.scrolls == 0
        )
        assertTrue(
            "the refusal must be logged: " + logs,
            logs.any { it.contains("scan gate unavailable: another scan holds the screen") }
        )
        // The refusal is persisted so a later reader sees why nothing ran.
        val stored = repository().loadScan()
        assertEquals(
            "the stored report must carry the refusal",
            "scan gate unavailable: another scan holds the screen",
            stored?.reason
        )
        assertTrue(
            "the stored refusal must carry the scan id (C8): " + stored?.scanId,
            stored!!.scanId > 0L
        )
    }

    @Test
    fun `C8 a completed scan persists its scan id with the report`() {
        val device = FakeDevice(frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300))
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertTrue(
            "the returned report must carry the scan id that owned the gate: " + report.scanId,
            report.scanId > 0L
        )
        val stored = repository().loadScan()
        assertEquals(
            "the stored report must carry the same scan id",
            report.scanId,
            stored!!.scanId
        )
    }

    // ---- Round 3.5 Stage D: movement, bottom and panel geometry -------------

    /** One frame with an explicit engine classification and confidence. */
    private fun frameWithState(
        lines: List<OcrLine>,
        state: GameState,
        confidence: Float,
    ): WallFrame {
        val observation = ScreenObservation(
            state = state,
            confidence = confidence,
            frameWidth = 1080,
            frameHeight = 2400
        )
        val wallFrame = WallFrame(observation, listOf(header) + lines, 1080, 2400) { null }
        wallFrame.builderFaceAt = { null }
        return wallFrame
    }

    /** A village frame: no panel, an explicit HOME classification. */
    private fun homeFrame(
        lines: List<OcrLine> = emptyList(),
        confidence: Float = 0.9f
    ): WallFrame {
        val observation = ScreenObservation(
            state = GameState.HOME,
            confidence = confidence,
            frameWidth = 1080,
            frameHeight = 2400
        )
        val wallFrame = WallFrame(observation, lines, 1080, 2400) { null }
        wallFrame.builderFaceAt = { null }
        return wallFrame
    }

    /** A frame with a custom classification and no panel header. */
    private fun bareStateFrame(
        state: GameState,
        confidence: Float,
        lines: List<OcrLine> = emptyList()
    ): WallFrame {
        val observation = ScreenObservation(
            state = state,
            confidence = confidence,
            frameWidth = 1080,
            frameHeight = 2400
        )
        val wallFrame = WallFrame(observation, lines, 1080, 2400) { null }
        wallFrame.builderFaceAt = { null }
        return wallFrame
    }

    @Test
    fun `the measured panel is passed to the scroll seam`() {
        // The swipe must travel inside the panel the capture actually shows,
        // not at a fixed fraction of the screen that was never measured.
        val device = FakeDevice(
            frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300),
            frame(wallRow(16, 12, "1 000 000", 300), currencyTop = 300)
        )
        val logs = mutableListOf<String>()

        runBlocking { scanner(device, logs).scan() }

        assertTrue(
            "the scroll seam must be told the panel: " + device.panelsSeen,
            device.panelsSeen.isNotEmpty()
        )
        assertTrue(
            "every scroll must carry a measured panel: " + device.panelsSeen,
            device.panelsSeen.all { it != null }
        )
        val panel = device.panelsSeen.first()!!
        assertEquals("the panel starts below the header box", 140, panel.listTop)
        assertTrue("the panel must stay above the builder strip", panel.listBottom < 2400)
        assertTrue("the panel must cover the list rows", panel.listTop < 300)
        assertTrue(
            "the measured panel must be logged: " + logs,
            logs.any { it.contains("panel x=") }
        )
    }

    @Test
    fun `a capture that proves nothing is neither movement nor the bottom`() {
        // Header only, no rows: the capture produced no anchors and no visual
        // profile. The old rule compared text signatures, so a blank capture
        // after a scroll was counted as "did not move" — and two of them as a
        // proven bottom, with the report claiming the village holds no walls.
        val readable = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val unreadable = frame(emptyList())
        val device = FakeDevice(readable, unreadable)
        device.keepLastFrame = true
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertFalse(
            "an unreadable viewport must never prove the bottom: " + report.scanNote,
            report.bottomReached
        )
        // The captures added no new POSITION (the header stayed readable, so
        // the loop kept trying) and the attempt cap stopped it honestly.
        assertEquals(1, report.viewports)
        assertTrue(
            "the attempt cap must stop the scan: " + report.scanNote,
            report.scanNote!!.contains("without proving the bottom")
        )
        assertTrue(
            "an unproven empty scan must not claim the bottom: " + report.scanNote,
            !report.scanNote!!.contains("scrolled to its bottom")
        )
        assertTrue(
            "the no-evidence viewports must be logged: " + logs,
            logs.any { it.contains("produced no usable evidence") }
        )
    }

    @Test
    fun `a confident screen change aborts the traversal`() {
        // A real navigation: the engine is confident about a different screen.
        val frameA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val frameB = frameWithState(
            listOf(line("Wall x 317", 200, 240, 600, 280)),
            GameState.POPUP,
            0.9f
        )
        val device = FakeDevice(frameA, frameB)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(1, device.scrolls)
        assertTrue(
            "a confident screen change must stop the scan: " + report.scanNote,
            report.scanNote!!.contains("screen changed mid-scan")
        )
        assertTrue(
            "the state change must be logged with its confidence: " + logs,
            logs.any { it.contains("screen state changed viewport=2 UPGRADE_PANEL -> POPUP") }
        )
    }

    @Test
    fun `an unreadable classification of a valid panel does not abort the traversal`() {
        // Round 3.5 Stage D root cause: GameScreenEngine answers UNKNOWN at 0.1
        // for many valid Buildings & Heroes frames (a header OCR variant such as
        // "Buildigs HeROes", or a viewport that shows only wall rows). The scan
        // used to abort those frames with "screen changed mid-scan" after it had
        // already scrolled — which is why it never reached the wall rows or the
        // bottom.
        val frameA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val frameB = frameWithState(
            listOf(line("Wall x 317", 200, 300, 600, 340)),
            GameState.UNKNOWN,
            0.1f
        )
        val device = FakeDevice(frameA, frameB, frameB)
        device.keepLastFrame = true
        val logs = mutableListOf<String>()

        runBlocking { scanner(device, logs).scan() }

        assertTrue(
            "the traversal must scroll past a flaky classification: scrolls=" + device.scrolls,
            device.scrolls > 1
        )
    }

    @Test
    fun `a list that never moves cannot claim a wall-less bottom`() {
        // A readable list with no wall rows that provably never moves: every
        // scroll was dispatched and every capture agrees. The honest verdict is
        // "the bottom is unverified", not "this village has no walls".
        val same = frame(listOf(line("Suggested upgrades", 200, 300, 600, 340)))
        val device = FakeDevice(same, same, same)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        // Without a wall row on the entry frame the manual scan stops before
        // swiping and never claims a wall-less bottom (Round 4.7 distinguishes
        // an open Buildings & Heroes menu with no Wall row visible from an
        // unrelated screen).
        assertFalse(report.bottomReached)
        assertTrue(report.candidates.isEmpty())
        assertEquals(0, device.scrolls)
        assertTrue(
            "the refusal must identify the open panel without WRONG_SCREEN: " + report.reason,
            report.reason!!.contains("Buildings & Heroes is open") &&
                !report.reason!!.contains(WallListVerifier.WRONG_SCREEN)
        )
    }

    // ---- Round 3.5 Next Update: Run now ------------------------------------

    @Test
    fun `run now taps Build once, waits for the panel and scans it`() {
        val menu = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val device = FakeDevice(homeFrame(), menu, menu, menu)
        val logs = mutableListOf<String>()
        val phases = mutableListOf<RunNowPhase>()

        val report = runBlocking {
            scanner(device, logs) { phase, _ -> phases += phase }.runNow()
        }

        assertEquals("exactly one navigation tap", 1, device.buildTapBoxes.size)
        assertTrue(
            "the tap must land in the bottom-right Build band",
            device.buildTapBoxes.single().centerX > 540 &&
                device.buildTapBoxes.single().centerY > 1200
        )
        assertEquals(
            listOf(
                RunNowPhase.HOME,
                RunNowPhase.OPENING_BUILD_MENU,
                RunNowPhase.BUILD_MENU_STABLE,
                RunNowPhase.SCANNING_LIST,
                RunNowPhase.VERIFYING_BOTTOM,
                RunNowPhase.ANALYSING_WALL_ROWS,
                RunNowPhase.COMPLETE
            ),
            phases
        )
        assertTrue(report.bottomReached)
        assertEquals(1, report.candidates.size)
        assertEquals(listOf(2), device.scrollBackCalls)
        // The tap itself was scanned under the same exclusive gate.
        assertTrue(device.gateStateDuringCalls.all { it })
    }

    @Test
    fun `run now records its timing landmarks against the button press`() {
        // The panel acknowledgement is synchronous in the service, but the scan
        // must also prove from the log that the lock, the navigation gesture
        // and the menu-ready wait really happened. Every line carries the
        // offset from the click so a slow phase can be found without guesswork.
        val menu = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val device = FakeDevice(homeFrame(), menu, menu, menu)
        val logs = mutableListOf<String>()

        runBlocking {
            scanner(device, logs, startedAtMillis = 900L, clock = { 1_000L }).runNow()
        }

        val lock = logs.single { it.contains("scan-lock-acquired") }
        val dispatch = logs.single { it.contains("build-gesture-dispatch") }
        val ready = logs.single { it.contains("build-menu-ready") }
        assertTrue("the lock offset must be measured: $lock", lock.contains("sinceClickMs=100"))
        assertTrue(
            "the gesture offset must be measured: $dispatch",
            dispatch.contains("sinceClickMs=100")
        )
        assertTrue("the ready offset must be measured: $ready", ready.contains("sinceClickMs=100"))
        assertTrue(
            "the dispatch must be logged before the menu is ready: $logs",
            logs.indexOf(dispatch) < logs.indexOf(ready)
        )
    }

    @Test
    fun `run now does not tap Build when the panel is already open`() {
        val menu = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val device = FakeDevice(menu, menu, menu)
        val logs = mutableListOf<String>()
        val phases = mutableListOf<RunNowPhase>()

        val report = runBlocking {
            scanner(device, logs) { phase, _ -> phases += phase }.runNow()
        }

        assertTrue("no Build tap on an open panel", device.buildTapBoxes.isEmpty())
        assertFalse(
            "the opening phase must be skipped: $phases",
            phases.contains(RunNowPhase.OPENING_BUILD_MENU)
        )
        assertEquals(2, device.scrolls)
        assertTrue(report.bottomReached)
        assertTrue(logs.any { it.contains("header attempt=0 detected=true") })
    }

    @Test
    fun `run now waits through a delayed panel opening`() {
        val blank = frameWithoutHeader(emptyList(), state = GameState.HOME)
        val menu = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val device = FakeDevice(homeFrame(), blank, menu, menu, menu)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).runNow() }

        assertEquals(1, device.buildTapBoxes.size)
        assertTrue(
            "the first post-tap capture must be classified as not-ready: " + logs,
            logs.any { it.contains("run opening attempt=1") && it.contains("decision=Wait") }
        )
        assertTrue(
            "the second capture must confirm the panel: " + logs,
            logs.any { it.contains("run opening attempt=2") && it.contains("decision=Ready") }
        )
        assertTrue(report.bottomReached)
    }

    @Test
    fun `an unreadable menu caption keeps the panel open when structure proves it`() {
        // After the Build tap the caption OCR misses, but wall rows are on the
        // frame. That is structural proof of an open panel: no second tap and
        // no abort.
        val structural = frameWithoutHeader(
            wallRow(17, 317, "2 500 000", 300),
            state = GameState.HOME
        )
        val device = FakeDevice(homeFrame(), structural, structural, structural)
        val logs = mutableListOf<String>()
        val phases = mutableListOf<RunNowPhase>()

        val report = runBlocking {
            scanner(device, logs) { phase, _ -> phases += phase }.runNow()
        }

        assertEquals(1, device.buildTapBoxes.size)
        assertTrue(phases.contains(RunNowPhase.BUILD_MENU_STABLE))
        assertTrue(logs.any {
            it.contains("menu visually confirmed") && it.contains("wallTitles=1")
        })
        assertTrue(report.bottomReached)
        assertEquals(1, report.candidates.size)
    }

    @Test
    fun `run now stops without scrolling when a popup opens after the tap`() {
        val popup = frameWithoutHeader(emptyList(), state = GameState.POPUP)
        val device = FakeDevice(homeFrame(), popup)
        val logs = mutableListOf<String>()
        val phases = mutableListOf<RunNowPhase>()

        val report = runBlocking {
            scanner(device, logs) { phase, _ -> phases += phase }.runNow()
        }

        assertEquals(1, device.buildTapBoxes.size)
        assertEquals("no scroll after the popup", 0, device.scrolls)
        assertTrue(phases.contains(RunNowPhase.ABORTED))
        assertTrue(
            "the note must record the popup: " + report.reason,
            report.reason!!.contains("popup opened instead")
        )
    }

    @Test
    fun `run now refuses an unknown screen without tapping`() {
        val unknown = bareStateFrame(
            GameState.UNKNOWN,
            0.1f,
            listOf(line("unrelated", 100, 300, 400, 340))
        )
        val device = FakeDevice(unknown)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).runNow() }

        assertTrue("no gesture on an unknown screen", device.buildTapBoxes.isEmpty())
        assertEquals(0, device.scrolls)
        assertTrue(
            "the note must name the unknown screen: " + report.reason,
            report.reason!!.contains("screen state unknown")
        )
    }

    @Test
    fun `run now aborts without a fallback gesture when the Build tap fails`() {
        val device = FakeDevice(homeFrame())
        device.buildTapResult = false
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).runNow() }

        assertEquals(1, device.buildTapBoxes.size)
        assertEquals("no scroll after a failed tap", 0, device.scrolls)
        assertTrue(
            "the note must refuse to fall back: " + report.reason,
            report.reason!!.contains("no fallback gesture")
        )
    }

    @Test
    fun `run now reaches the bottom after several real viewport moves`() {
        val menuA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val menuB = frame(wallRow(16, 12, "1 000 000", 300), currencyTop = 300)
        val device = FakeDevice(homeFrame(), menuA, menuB, menuB, menuB)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).runNow() }

        assertEquals(1, device.buildTapBoxes.size)
        assertEquals(3, device.scrolls)
        assertEquals("two distinct positions", 2, report.viewports)
        assertTrue(report.bottomReached)
        assertEquals(2, report.candidates.size)
    }

    @Test
    fun `run now retries weak HOME 0_45 capture and succeeds when fresh capture corroborates HOME`() {
        val weakHome = bareStateFrame(GameState.HOME, 0.45f)
        val strongHome = bareStateFrame(GameState.HOME, 0.65f)
        val menu = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val device = FakeDevice(weakHome, menu, menu, menu)
        device.freshCaptures += strongHome
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).runNow() }

        assertTrue(device.freshCaptures.isEmpty())
        assertEquals("Build must be tapped once fresh capture confirms HOME", 1, device.buildTapBoxes.size)
        assertTrue(logs.any { it.contains("home-retry=1") })
        assertFalse("should stop retrying immediately once HOME >= 0.60", logs.any { it.contains("home-retry=2") })
        assertEquals(1, report.candidates.size)
    }

    @Test
    fun `run now aborts without tapping Build when HOME stays at 0_45 after bounded retries`() {
        val weakHome = bareStateFrame(GameState.HOME, 0.45f)
        val device = FakeDevice(weakHome)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).runNow() }

        assertEquals(AutoWallsScanner.HOME_RECAPTURES, device.observeAgainCalls)
        assertTrue("weak HOME must never tap Build", device.buildTapBoxes.isEmpty())
        assertEquals(0, device.scrolls)
        assertNotNull(report.reason)
        assertTrue(
            "expected confidence failure reason, was: ${report.reason}",
            report.reason!!.contains("HOME at confidence 0.45")
        )
    }

    // ---- Round 4.2 Stage B: Build-menu discovery ---------------------------

    @Test
    fun `run now discovers wall rows below the fold and restores the menu`() {
        // The Build menu opens on a viewport with traps/buildings and no wall
        // row. Round 4.1 refused here; Round 4.2 scrolls the menu, finds the
        // wall group on the next viewport, and scans from there. Discovery's
        // swipe is included in the restore so the menu is left at the top.
        val menuTop = frame(
            listOf(
                line("Army Camp", 200, 300, 500, 340),
                line("Barracks", 200, 420, 500, 460),
            )
        )
        val wallFrame = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val device = FakeDevice(
            homeFrame(), menuTop, wallFrame, wallFrame, wallFrame, wallFrame
        )
        device.keepLastFrame = true
        val logs = mutableListOf<String>()
        val phases = mutableListOf<RunNowPhase>()

        val report = runBlocking {
            scanner(device, logs) { phase, _ -> phases += phase }.runNow()
        }

        assertEquals("exactly one Build tap", 1, device.buildTapBoxes.size)
        assertEquals("one discovery swipe plus two traversal swipes", 3, device.scrolls)
        assertEquals(1, report.candidates.size)
        assertTrue(report.bottomReached)
        assertTrue(
            "the discovery phase must be reported: $phases",
            phases.contains(RunNowPhase.DISCOVERING_WALL_ROWS)
        )
        assertTrue(
            "the confirmation phase must be reported: $phases",
            phases.contains(RunNowPhase.WALL_LIST_CONFIRMED)
        )
        assertEquals(
            "the discovery swipe is part of the restore",
            listOf(3),
            device.scrollBackCalls
        )
        assertTrue(
            "the hand-off must be logged: $logs",
            logs.any { it.contains("wall rows found after 1 Build-menu scroll") }
        )
    }

    @Test
    fun `run now opens a plain Wall navigation row and scans the wall screen`() {
        // Device reality: the Build menu lists a plain `Wall` entry that opens
        // a separate wall screen. Discovery taps only that navigation row and
        // requires the wall screen to prove itself with `Wall x N`.
        val menu = frame(listOf(line("Wall", 700, 300, 900, 340)))
        val wallScreen = frameWithoutHeader(wallRow(17, 317, "2 500 000", 300))
        val device = FakeDevice(
            homeFrame(), menu, wallScreen, wallScreen, wallScreen, wallScreen
        )
        device.keepLastFrame = true
        val logs = mutableListOf<String>()
        val phases = mutableListOf<RunNowPhase>()

        val report = runBlocking {
            scanner(device, logs) { phase, _ -> phases += phase }.runNow()
        }

        assertEquals("exactly one Build tap", 1, device.buildTapBoxes.size)
        assertEquals("exactly one Wall-entry tap", 1, device.wallEntryTapBoxes.size)
        assertTrue(
            "the Wall tap must land in the right-hand menu panel",
            device.wallEntryTapBoxes.single().centerX > 540
        )
        assertTrue(phases.contains(RunNowPhase.DISCOVERING_WALL_ROWS))
        assertTrue(phases.contains(RunNowPhase.WALL_LIST_CONFIRMED))
        assertEquals(1, report.candidates.size)
        assertTrue(report.bottomReached)
        assertEquals(listOf(2), device.scrollBackCalls)
        assertTrue(
            "the wall screen must be the scan entry: $logs",
            logs.any { it.contains("wall screen opened from the Wall entry") }
        )
    }

    @Test
    fun `run now refuses a traversed menu with no Wall entry and restores it`() {
        // The menu is genuinely open but holds no Wall entry. Discovery must
        // traverse it (not refuse on the entry frame), then report the honest
        // WALL_ENTRY_NOT_FOUND and put the list back at the top.
        val menu = frame(
            listOf(
                line("Army Camp", 200, 300, 500, 340),
                line("Barracks", 200, 420, 500, 460),
            )
        )
        val device = FakeDevice(homeFrame(), menu, menu, menu, menu)
        device.keepLastFrame = true
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).runNow() }

        assertEquals("only the Build-menu navigation tap", 1, device.buildTapBoxes.size)
        assertEquals("discovery traverses the menu", 2, device.scrolls)
        assertTrue(report.candidates.isEmpty())
        assertNotNull(report.reason)
        assertTrue(
            "the refusal must name the traversed menu: " + report.reason,
            report.reason!!.contains(WallListVerifier.WALL_ENTRY_NOT_FOUND)
        )
        assertEquals("the traversed menu is restored", listOf(2), device.scrollBackCalls)
        assertTrue("no Wall-entry tap", device.wallEntryTapBoxes.isEmpty())
    }

    @Test
    fun `run now never reports an unaffordable row as affordable or a missing balance as zero`() {
        // The row is detected and selectable, but the price box is the only
        // classified resource: no live counter was read. Affordability must be
        // unknown, and the balance must not be invented as zero.
        val menu = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val device = FakeDevice(homeFrame(), menu, menu, menu)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).runNow() }

        assertEquals(1, report.candidates.size)
        assertNotNull("the row is still detected and selected", report.selected)
        assertNull("an unreadable balance is unknown", report.goldBalance)
        assertNull("unknown balance is not affordability", report.selectedAffordable)
        assertTrue(report.selectedAffordability.contains("unknown"))
    }

    @Test
    fun `a detected wall row with no readable price is not upgradeable`() {
        // Rows were detected but none were readable enough to select. That is
        // "no upgradeable wall", not an empty list and not a failed scan.
        val menu = frame(wallRow(17, 317, null, 300))
        val device = FakeDevice(homeFrame(), menu, menu, menu)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).runNow() }

        assertTrue(report.candidates.isNotEmpty())
        assertTrue(report.partialRows > 0)
        assertTrue(report.eligible.isEmpty())
        assertNull(report.selected)
        assertNotNull("the reason must explain the empty selection", report.reason)
        assertNull(report.selectedAffordable)
    }

    @Test
    fun `a validated builder reading survives a later unreadable scan`() {
        // First scan: a real wall list with a readable bottom strip (`0/6`,
        // regular face). The wall row is what proves the screen under Round
        // 4.1's identity gate.
        val builderLines = listOf(
            line("Home village", 100, 200, 500, 240),
            OcrLine("0/6", OcrBox(600, 2200, 700, 2260), emptyList())
        ) + wallRow(17, 317, "2 500 000", 300)
        val firstDevice = FakeDevice(frame(builderLines, face = BuilderFaceKind.REGULAR))
        val firstLogs = mutableListOf<String>()

        val first = runBlocking { scanner(firstDevice, firstLogs).scan() }

        assertEquals(0, first.builderFree)
        assertEquals(6, first.builderTotal)
        assertEquals(WallBuilderState.EVIDENCE_LIVE, first.builderEvidence)

        // Second scan: the strip is unreadable, but the repository still holds
        // the validated reading. It must be retained, with its age — never
        // replaced by "uncertain".
        val secondDevice = FakeDevice(frame(emptyList()))
        val secondLogs = mutableListOf<String>()

        val second = runBlocking { scanner(secondDevice, secondLogs).scan() }

        // Round 4.1: the wall-free frame is refused before any traversal, but
        // the refusal report must still carry the retained builder evidence and
        // must say why it refused.
        assertEquals(WallBuilderState.EVIDENCE_RETAINED, second.builderEvidence)
        assertEquals(0, second.builderFree)
        assertEquals(6, second.builderTotal)
        assertTrue("the retained reading carries its age", second.builderAge.isNotEmpty())
        assertTrue(
            "the open-menu without visible walls must be logged: " + secondLogs,
            secondLogs.any { it.contains("BUILD_MENU_NO_WALL_IN_VIEWPORT") }
        )
    }

    // ---- screen-state continuity: compatible states must not abort ----------

    @Test
    fun `a home state frame does not abort a scan that started as upgrade panel`() {
        // HOME and UPGRADE_PANEL are compatible descriptions of the same open
        // Buildings & Heroes panel. A state label change between them must not
        // trigger the "screen changed mid-scan" abort.
        val frameA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val frameB = frameWithoutHeader(
            wallRow(16, 12, "1 000 000", 300),
            state = GameState.HOME
        )
        val device = FakeDevice(frameA, frameB, frameB)
        device.keepLastFrame = true
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertTrue(
            "compatible states must not abort: " + report.scanNote,
            report.scanNote == null || !report.scanNote!!.contains("screen changed")
        )
        assertTrue("the traversal must scroll past the state label change", device.scrolls > 1)
        assertEquals(2, report.candidates.size)
        assertEquals(ScanOutcome.ROWS_DETECTED, report.outcome)
    }

    @Test
    fun `an upgrade panel state frame does not abort a scan that started as home`() {
        // The reverse direction: first frame HOME, second frame UPGRADE_PANEL.
        // Both describe the same open panel; no abort.
        val frameA = frameWithoutHeader(
            wallRow(17, 317, "2 500 000", 300),
            state = GameState.HOME
        )
        val frameB = frame(wallRow(16, 12, "1 000 000", 300), currencyTop = 300)
        val device = FakeDevice(frameA, frameB, frameB)
        device.keepLastFrame = true
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertTrue(
            "compatible states must not abort: " + report.scanNote,
            report.scanNote == null || !report.scanNote!!.contains("screen changed")
        )
        assertTrue("the traversal must scroll past the state label change", device.scrolls > 1)
        assertEquals(2, report.candidates.size)
        assertEquals(ScanOutcome.ROWS_DETECTED, report.outcome)
    }

    @Test
    fun `a genuine popup transition still aborts the scan`() {
        // A change to a genuinely incompatible state (POPUP) must still abort
        // with "screen changed mid-scan" and name the TRANSITIONING phase.
        val frameA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val frameB = frameWithoutHeader(
            listOf(line("Goblin Builder Offer", 200, 300, 600, 340)),
            state = GameState.POPUP
        )
        val device = FakeDevice(frameA, frameB)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertTrue(
            "a genuine transition must abort: " + report.scanNote,
            report.scanNote!!.contains("screen changed mid-scan")
        )
        assertEquals(1, device.scrolls)
        assertEquals(ScanOutcome.SCREEN_ABORT, report.outcome)
    }

    // ---- scan outcome reporting ---------------------------------------------

    @Test
    fun `outcome is rows detected when identified walls are found`() {
        val menu = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val device = FakeDevice(menu, menu, menu)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(ScanOutcome.ROWS_DETECTED, report.outcome)
        assertTrue(report.identifiedRows > 0)
    }

    @Test
    fun `outcome is wall like uncertain when rows exist but none are identified`() {
        // A wall row without a readable price is PARTIAL, not IDENTIFIED.
        val menu = frame(wallRow(17, 317, null, 300))
        val device = FakeDevice(menu, menu, menu)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(ScanOutcome.WALL_LIKE_UNCERTAIN, report.outcome)
        assertTrue(report.candidates.isNotEmpty())
        assertEquals(0, report.identifiedRows)
        assertTrue(report.partialRows > 0)
    }

    @Test
    fun `a wrong menu leaves the outcome unconfirmed, never a verified empty list`() {
        val top = frame(listOf(line("Suggested upgrades", 200, 300, 600, 340)))
        val middle = frame(listOf(line("Spring Trap 850 000", 200, 300, 600, 340)))
        val device = FakeDevice(top, middle, middle, middle)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(ScanOutcome.BOTTOM_UNCONFIRMED, report.outcome)
        assertFalse(report.bottomReached)
        assertTrue(report.candidates.isEmpty())
        assertTrue(report.reason!!.contains("Buildings & Heroes is open"))
    }

    @Test
    fun `genuine wrong screen with only close control still emits WRONG_SCREEN`() {
        val unrelated = frameWithoutHeader(
            lines = listOf(
                line("Pet Upgrades", 200, 260, 500, 300),
                line("Close", 920, 60, 1020, 110),
            ),
            state = GameState.UNKNOWN,
        )
        val device = FakeDevice(unrelated)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(0, device.scrolls)
        assertEquals(0, report.viewports)
        assertTrue(report.reason!!.contains(WallListVerifier.WRONG_SCREEN))
    }

    @Test
    fun `outcome is bottom unconfirmed when the scan ends without proving the bottom`() {
        // A single viewport that can't scroll: the scan never proves the bottom.
        val device = FakeDevice(
            frame(listOf(line("Suggested upgrades", 200, 300, 600, 340)))
        )
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(ScanOutcome.BOTTOM_UNCONFIRMED, report.outcome)
        assertFalse(report.bottomReached)
    }

    @Test
    fun `outcome is partial scan when rows are found but the bottom is not proven`() {
        val menuA = frame(wallRow(17, 317, "2 500 000", 300), currencyTop = 300)
        val menuB = frame(listOf(line("Spring Trap 850 000", 200, 300, 600, 340)))
        val device = FakeDevice(menuA, menuB)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(ScanOutcome.PARTIAL_SCAN, report.outcome)
        assertTrue(report.candidates.isNotEmpty())
        assertFalse(report.bottomReached)
    }

    @Test
    fun `long 15-viewport list completes past old 12-viewport cap and keeps verified balances`() {
        fun liveViewport(
            extra: List<OcrLine>,
            fromCache: Boolean = false,
            face: BuilderFaceKind? = BuilderFaceKind.REGULAR,
        ): WallFrame {
            val lines = listOf(
                header,
                line("21 353 247", 700, 20, 1000, 50),
                line("26 000 000", 700, 55, 1000, 85),
                line("0/5", 820, 1700, 900, 1760),
            ) + extra
            return WallFrame(
                observation = ScreenObservation(
                    state = GameState.UPGRADE_PANEL,
                    confidence = 0.9f,
                    frameWidth = 1080,
                    frameHeight = 2400,
                ),
                lines = lines,
                width = 1080,
                height = 2400,
            ) { box ->
                when (box.top) {
                    20 -> ResourceKind.GOLD
                    55, 300 -> ResourceKind.ELIXIR
                    else -> null
                }
            }.apply {
                this.fromCache = fromCache
                this.builderFaceAt = { face }
            }
        }

        val first = liveViewport(
            extra = listOf(wallRow(18, 25, "8 000 000", 300)).flatten(),
        )
        val frames = mutableListOf<WallFrame>()
        for (i in 2..14) {
            val extra = if (i == 13) {
                wallRow(17, 30, "5 000 000", 300)
            } else {
                listOf(line("Building $i", 200, 300, 600, 340))
            }
            frames += withPixels(liveViewport(extra), band = i * 15)
        }
        val bottom = withPixels(
            liveViewport(
                listOf(
                    line("Bomb 40 000", 200, 300, 600, 340),
                    line("Town Hall", 200, 380, 600, 420),
                ),
            ),
            band = 225,
        )
        // Simulate viewport-1 observeAgain() hitting cache, so balance agreement comes
        // from later live viewports 2..15 without getting overwritten by carrier state.
        val cachedRecapture = liveViewport(wallRow(18, 25, "8 000 000", 300), fromCache = true)
        val device = FakeDevice(first, *(frames + listOf(bottom, bottom, bottom)).toTypedArray())
        device.freshCaptures.addLast(cachedRecapture)
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertTrue(report.scanNote ?: "", report.bottomReached)
        assertEquals(15, report.viewports)
        assertEquals(ScanOutcome.ROWS_DETECTED, report.outcome)
        assertEquals(21_353_247L, report.goldBalance)
        assertEquals(26_000_000L, report.elixirBalance)
        assertEquals(BalanceState.READABLE_AND_VERIFIED, report.goldState)
        assertEquals(BalanceState.READABLE_AND_VERIFIED, report.elixirState)
        assertFalse(report.goldStale)
        assertFalse(report.elixirStale)
        assertEquals(0, report.builderFree)
        assertEquals(5, report.builderTotal)
        assertEquals(WallBuilderState.EVIDENCE_LIVE, report.builderEvidence)
    }

    @Test
    fun `uncertain first builder frame takes second agreeing recapture instead of stopping at one`() {
        val unclearFirst = frame(
            wallRow(17, 30, "5 000 000", 300) + line("0/5", 820, 1700, 900, 1760),
            currencyTop = 300,
            face = null,
        )
        val recaptureA = frame(
            wallRow(17, 30, "5 000 000", 300) + line("0/5", 820, 1700, 900, 1760),
            currencyTop = 300,
            face = BuilderFaceKind.REGULAR,
        )
        val recaptureB = frame(
            wallRow(17, 30, "5 000 000", 300) + line("0/5", 820, 1700, 900, 1760),
            currencyTop = 300,
            face = BuilderFaceKind.REGULAR,
        )
        val bottom = withPixels(
            frame(
                wallRow(17, 30, "5 000 000", 300) +
                    line("0/5", 820, 1700, 900, 1760) +
                    line("Town Hall", 200, 420, 500, 460),
                currencyTop = 300,
                face = BuilderFaceKind.REGULAR,
            ),
            band = 45,
        )
        val device = FakeDevice(unclearFirst, bottom, bottom)
        // readBalanceSamples calls observeAgain() 2x (for 3 total balance samples), then
        // readBuilders calls observeAgain() 2x (recovering from first-frame uncertain).
        device.freshCaptures.addAll(listOf(unclearFirst, unclearFirst, recaptureA, recaptureB))
        val logs = mutableListOf<String>()

        val report = runBlocking { scanner(device, logs).scan() }

        assertEquals(4, device.observeAgainCalls)
        assertEquals(0, report.builderFree)
        assertEquals(5, report.builderTotal)
        assertEquals(WallBuilderState.EVIDENCE_LIVE, report.builderEvidence)
    }
}
