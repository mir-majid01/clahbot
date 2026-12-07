package com.clahbot.walls

import com.clahbot.game.GameState
import com.clahbot.game.PopupKind
import com.clahbot.game.ScreenBox
import com.clahbot.game.ScreenObservation
import com.clahbot.ocr.BuilderFaceKind
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.ocr.ResourceKind
import com.clahbot.walls.BuilderValidationGate
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.File
import java.nio.file.Files

/**
 * Auto Walls 2.0 runtime wiring (PRD §3–§9). A fake [WallDevice] serves captured
 * frames and records taps/scrolls, so the whole scan → select → tap → confirm →
 * reserve re-check → verify → counter pipeline is exercised on the JVM. The real
 * Android adapter is the only untested glue. Production runs with allowTapping
 * false; the tapping tests open the gate ONLY in the fake to prove the downstream
 * wiring, never bypassing a safety or verification check.
 */
class AutoWallsRuntimeTest {

    /**
     * Every test here drives a fake device, so anything that runs longer than
     * this is a deadlock, not slowness. Without the rule a wedged coroutine
     * hangs the whole Gradle test task and no result XML is written.
     */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Before
    fun setUp() {
        // Enable builder validation gate for tests that exercise the full
        // upgrade flow. Real-world authorization stays OFF until device
        // evidence is manually validated.
        BuilderValidationGate.realFrameValidationEnabled = true
    }

    // ---- fake device -------------------------------------------------------

    private class FakeDevice : WallDevice {
        val frames = ArrayDeque<WallFrame>()
        var fallback: WallFrame? = null
        val taps = mutableListOf<ScreenBox>()
        var tapResult = true
        var scrollResult = true
        var scrolls = 0
        var upScrolls = 0
        var onScrollUp: (() -> Unit)? = null
        var clock = 1_000L
        val waits = mutableListOf<Long>()
        /** If > 0, wait() actually suspends for this many ms, allowing cancellation windows. */
        var waitDelayMs: Long = 0

        override var scanOwnerId: Long = 0L

        /** The frame the last [observe] served; re-reads return this same screen. */
        private var lastServed: WallFrame? = null
        val freshCaptures = ArrayDeque<WallFrame>()

        override suspend fun observe(): WallFrame? {
            val next = if (frames.isNotEmpty()) frames.removeFirst() else fallback
            if (next != null) lastServed = next
            return next
        }

        /**
         * A field re-read captures the screen that is already showing again. It
         * must NOT consume the scripted queue: `frames` models successive
         * screens across scrolls, and a builder re-capture would otherwise eat
         * the next screen and make every later assertion lie.
         */
        override suspend fun observeAgain(): WallFrame? =
            freshCaptures.removeFirstOrNull() ?: lastServed ?: fallback

        override suspend fun tap(box: ScreenBox): Boolean {
            taps += box
            return tapResult
        }

        override suspend fun scroll(panel: WallListTraversal.WallListPanel?): Boolean {
            scrolls++
            return scrollResult
        }

        override suspend fun scrollUp(panel: WallListTraversal.WallListPanel?): Boolean {
            upScrolls++
            onScrollUp?.invoke()
            return scrollResult
        }

        override suspend fun wait(ms: Long) {
            waits += ms
            clock += ms
            if (waitDelayMs > 0) delay(waitDelayMs)
        }

        override fun now(): Long = clock

        override fun endWallTxn() {
            // No-op for fake device; ownership tracking is in GestureAuthority.
        }
    }

    // ---- frame builders ----------------------------------------------------

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrLine(text, OcrBox(left, top, right, bottom), emptyList())

    private fun frame(
        state: GameState,
        lines: List<OcrLine>,
        classify: (OcrBox) -> ResourceKind? = { null },
        confirmButton: ScreenBox? = null,
        forbidden: List<ScreenBox> = emptyList(),
        width: Int = 1080,
        height: Int = 2400,
        popupKind: PopupKind? = null,
    ): WallFrame {
        val allLines = lines + listOf(line("Builder 3", 100, 100, 200, 120))
        val observation = ScreenObservation(
            state = state,
            confidence = 0.9f,
            popupKind = popupKind,
            frameWidth = width,
            frameHeight = height,
            confirmButton = confirmButton,
            forbidden = forbidden
        )
        return WallFrame(observation, allLines, width, height, System.currentTimeMillis(), classify)
    }

    private val goldCounter = line("5 000 000", 700, 100, 1000, 160)
    private val classifyVillage: (OcrBox) -> ResourceKind? =
        { box -> if (box.top in 100..160) ResourceKind.GOLD else null }

    /**
     * A real village frame: the gold counter up top and a regular builder strip
     * at the bottom right whose left-most slot reads `6/6` with a regular face.
     * The builder evidence gate is fail-closed, so a village fixture without a
     * genuine fraction+face could never authorize an upgrade — and a test that
     * reaches the tap path must model that evidence honestly.
     */
    private fun village(): WallFrame {
        val frame = frame(
            GameState.HOME,
            listOf(goldCounter, line("6/6", 820, 1700, 900, 1760)),
            classifyVillage
        )
        frame.builderFaceAt = { BuilderFaceKind.REGULAR }
        return frame
    }

    /** One wall-level group row: badge level, "Wall x N" label, gold price. */
    private fun wallRow(level: Int, count: Int, price: String, top: Int = 300): List<OcrLine> = listOf(
        line("$level", 40, top, 120, top + 40),
        line("Wall x $count", 40, top + 50, 400, top + 100),
        line(price, 40, top + 110, 400, top + 160)
    )

    // The real icon sampler reads currency from the icon, not the y position, so
    // the fake classifies any left-side list price as gold wherever it scrolls.
    private val classifyList: (OcrBox) -> ResourceKind? =
        { box -> if (box.left < 500) ResourceKind.GOLD else null }

    /**
     * The same list classifier plus the HUD counter at the top of the frame.
     * The counter is what makes the affordability re-check possible.
     */
    private val classifyListWithCounter: (OcrBox) -> ResourceKind? =
        { box -> if (box.left < 500 || box.top in 100..160) ResourceKind.GOLD else null }

    /**
     * The wall list with its live gold counter.
     *
     * [gold] is the counter text, so a frame AFTER an upgrade can show the
     * money that was really spent. The verification compares the balance
     * before and after the confirm tap, and a balance that did not change is
     * not proof of an upgrade.
     */
    private fun list(count: Int, level: Int = 17, gold: String = "5 000 000") =
        frame(
            GameState.UPGRADE_PANEL,
            listOf(line(gold, 700, 100, 1000, 160)) + wallRow(level, count, "2 500 000"),
            classifyListWithCounter
        )

    private val confirmBox = ScreenBox(760, 560, 980, 620, kind = "confirm")

    private fun confirmation(level: Int = 17) = frame(
        GameState.UPGRADE_PANEL,
        listOf(
            line("Upgrade Wall to Level $level?", 300, 20, 900, 60),
            line("CONFIRM", 760, 560, 880, 590),
            line("2 500 000", 760, 592, 880, 622),
            goldCounter
        ),
        { box -> if (box.top in 100..160 || box.top in 588..630) ResourceKind.GOLD else null },
        confirmButton = confirmBox
    )

    // ---- session -----------------------------------------------------------

    private fun session(allowTapping: Boolean): Pair<AutoWallsSession, File> {
        val dir = Files.createTempDirectory("auto-walls-runtime").toFile()
        val repository = AutoWallsRepository(
            File(dir, "config.json"), File(dir, "run.json"), File(dir, "history.json"),
            File(dir, "trigger.json")
        )
        repository.saveConfig(AutoWallsConfig(enabled = true, allowTapping = allowTapping))
        repository.saveTrigger(
            WallTriggerState(
                config = WallTriggerConfig(
                    attacksBetweenUpgrades = 10,
                    goldThreshold = 1_000_000, elixirThreshold = 1_000_000,
                    goldReserve = 1_000_000, elixirReserve = 1_000_000
                ),
                counters = WallTriggerCounters(attacksSinceVerified = 10)
            )
        )
        val session = AutoWallsSession(repository)
        session.start(allowTapping = allowTapping)
        return session to dir
    }

    private fun runtime(
        session: AutoWallsSession,
        device: FakeDevice,
        allowRepeat: Boolean = false,
        maxRepeats: Int = 5,
        speed: Float = 1f,
        allowFinalConfirmation: Boolean = true
    ) = AutoWallsRuntime(
        session = session,
        device = device,
        speed = speed,
        allowRepeat = allowRepeat,
        maxRepeats = maxRepeats,
        allowFinalConfirmation = allowFinalConfirmation
    )

    // ---- fixture sanity ----------------------------------------------------

    @Test
    fun `the wall-list fixture yields one identified candidate`() {
        // If this fails, the runtime tests below can only ever fail downstream:
        // a fixture that does not parse cannot be selected or tapped.
        val rows = list(317).candidates()
        assertEquals(
            "fixture must produce exactly one identified wall: $rows",
            1,
            rows.count { it.state == WallRowState.IDENTIFIED }
        )
        assertEquals(17, rows.first().level)
        assertEquals(2_500_000L, rows.first().price)
        assertEquals("gold", rows.first().currency)
        assertEquals(WallRowState.IDENTIFIED, rows.first().state)
    }

    // ---- production gate ---------------------------------------------------

    @Test
    fun `with tapping disabled the runtime scans and selects but never taps`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = false)
        val device = FakeDevice()
        device.frames.addAll(listOf(village(), list(317)))
        device.fallback = village()
        val outcome = runtime(session, device).run()
        assertEquals(AutoWallsState.SAFETY_BLOCKED, outcome.state)
        assertTrue(outcome.reason.contains("tapping is disabled"))
        assertTrue("no tap may happen while gated", device.taps.isEmpty())
        assertEquals(0, outcome.verifiedUpgrades)
        dir.deleteRecursively()
    }

    @Test
    fun `an unreadable balance keeps the runtime waiting without scanning`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = false)
        val device = FakeDevice()
        // No counter line: the balance is unknown, so the trigger must wait.
        device.frames.add(frame(GameState.HOME, emptyList()))
        device.fallback = frame(GameState.HOME, emptyList())
        val outcome = runtime(session, device).run()
        assertEquals(AutoWallsState.WAITING_FOR_TRIGGER, outcome.state)
        assertTrue(device.taps.isEmpty())
        dir.deleteRecursively()
    }

    // ---- manual run (controller "Run now") ---------------------------------

    @Test
    fun `a manual run discovers walls without waiting for the trigger`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = false)
        val device = FakeDevice()
        // The trigger needs 10 attacks; only 2 have been completed, so an
        // automatic run would sit waiting. Manual bypasses the counters only.
        val state = session.loadTriggerState()
        session.saveTriggerState(
            state.copy(counters = state.counters.copy(attacksSinceVerified = 2))
        )
        device.frames.addAll(listOf(village(), list(317)))
        device.fallback = village()
        val outcome = runtime(session, device).run(manual = true)
        // The trigger was bypassed; the tap gate was not: scan + select, then stop.
        assertEquals(AutoWallsState.SAFETY_BLOCKED, outcome.state)
        assertTrue(outcome.reason.contains("tapping is disabled"))
        assertTrue(device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `an automatic run still waits when the attack count is short`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = false)
        val device = FakeDevice()
        val state = session.loadTriggerState()
        session.saveTriggerState(
            state.copy(counters = state.counters.copy(attacksSinceVerified = 2))
        )
        device.frames.add(village())
        device.fallback = village()
        val outcome = runtime(session, device).run()
        assertEquals(AutoWallsState.WAITING_FOR_TRIGGER, outcome.state)
        assertTrue(outcome.reason.contains("attacks"))
        assertTrue(device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `a manual run is refused while Auto Walls is switched off`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = false)
        session.machine?.disable()
        val device = FakeDevice()
        val outcome = runtime(session, device).run(manual = true)
        assertEquals(AutoWallsState.DISABLED, outcome.state)
        assertTrue(device.taps.isEmpty())
        dir.deleteRecursively()
    }

    // ---- full pipeline (gate opened in the fake only) ----------------------

    @Test
    fun `a passing trigger discovers selects taps confirms and verifies from real OCR`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(
            listOf(village(), list(317), confirmation(), confirmation(), list(316, gold = "2 500 000"))
        )
        device.fallback = village()
        val outcome = runtime(session, device).run()
        assertEquals(1, outcome.verifiedUpgrades)
        // Two taps: the wall row label, then the confirm button.
        assertEquals(2, device.taps.size)
        assertEquals(ScreenBox(40, 350, 400, 400), device.taps[0])
        assertEquals(confirmBox, device.taps[1])
        assertTrue(session.machine!!.statuses().contains(WallEventStatus.VERIFIED))
        dir.deleteRecursively()
    }

    @Test
    fun `Stop before confirm tap cancels the pending confirmation`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(listOf(village(), list(317), confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = village()
        // Give the runtime a cancellation window between row tap and confirm tap.
        device.waitDelayMs = 100

        val job = launch {
            runtime(session, device).run()
        }

        // Wait for the row tap to complete.
        while (device.taps.isEmpty()) {
            delay(10)
        }

        // Stop is pressed: cancel the runtime job.
        job.cancel()
        job.join()

        // Only the row tap must have happened; the confirm tap must NOT occur.
        assertTrue("Confirm tap must not execute after Stop",
            device.taps.size == 1)
        dir.deleteRecursively()
    }

    @Test
    fun `the row tap uses the fresh label box from the current scan`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // The wall sits 200 px lower than the default row position.
        val scrolledList = frame(
            GameState.UPGRADE_PANEL,
            listOf(goldCounter) + wallRow(17, 317, "2 500 000", top = 500),
            classifyListWithCounter
        )
        device.frames.addAll(listOf(village(), scrolledList, confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = village()
        runtime(session, device).run()
        assertEquals(ScreenBox(40, 550, 400, 600), device.taps.first())
        dir.deleteRecursively()
    }

    @Test
    fun `a successful confirm tap is not a verified upgrade until the re-scan proves it`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // Re-scan shows the count unchanged: the tap proved nothing.
        device.frames.addAll(listOf(village(), list(317), confirmation(), confirmation(), list(317)))
        device.fallback = village()
        val outcome = runtime(session, device).run()
        assertEquals(0, outcome.verifiedUpgrades)
        assertFalse(session.machine!!.statuses().contains(WallEventStatus.VERIFIED))
        // The attack counter must NOT reset on an unverified attempt.
        assertEquals(10, session.loadTriggerState().counters.attacksSinceVerified)
        dir.deleteRecursively()
    }

    // ---- reserve re-check (stage 5) ----------------------------------------

    @Test
    fun `the reserve re-check stops before confirm when the discounted price breaks it`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // Balance fell to 3M: 3M - 2.5M = 0.5M, below the 1M reserve.
        val poorVillage = frame(
            GameState.HOME, listOf(line("3 000 000", 700, 100, 1000, 160)), classifyVillage
        )
        val poorConfirm = frame(
            GameState.UPGRADE_PANEL,
            listOf(
                line("Upgrade Wall to Level 17?", 300, 20, 900, 60),
                line("CONFIRM", 760, 560, 880, 590),
                line("2 500 000", 760, 592, 880, 622),
                line("3 000 000", 700, 100, 1000, 160)
            ),
            { box -> if (box.top in 100..160 || box.top in 588..630) ResourceKind.GOLD else null },
            confirmButton = confirmBox
        )
        device.frames.addAll(listOf(village(), list(317), confirmation(), poorConfirm))
        device.fallback = poorVillage
        val outcome = runtime(session, device).run()
        assertTrue(outcome.reason.contains("breaks reserve"))
        // Only the row was tapped; the confirm tap never happened.
        assertEquals(1, device.taps.size)
        assertEquals(0, outcome.verifiedUpgrades)
        dir.deleteRecursively()
    }

    @Test
    fun `the reserve re-check refuses an unreadable balance before confirm`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        val blindConfirm = frame(
            GameState.UPGRADE_PANEL,
            listOf(
                line("Upgrade Wall to Level 17?", 300, 20, 900, 60),
                line("CONFIRM", 760, 560, 880, 590),
                line("2 500 000", 760, 592, 880, 622)
            ),
            { box -> if (box.top in 588..630) ResourceKind.GOLD else null },
            confirmButton = confirmBox
        )
        device.frames.addAll(listOf(village(), list(317), confirmation(), blindConfirm))
        device.fallback = village()
        val outcome = runtime(session, device).run()
        assertTrue(outcome.reason.contains("not readable before confirm"))
        assertEquals(1, device.taps.size)
        dir.deleteRecursively()
    }

    // ---- never-press guard -------------------------------------------------

    @Test
    fun `a row overlapping a never-press box is refused before any tap`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        val guarded = frame(
            GameState.UPGRADE_PANEL,
            listOf(goldCounter) + wallRow(17, 317, "2 500 000"),
            classifyListWithCounter,
            forbidden = listOf(ScreenBox(0, 340, 500, 410, kind = "ring"))
        )
        device.frames.addAll(listOf(village(), guarded))
        device.fallback = village()
        val outcome = runtime(session, device).run()
        assertTrue(outcome.reason.contains("never-press"))
        assertTrue(device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `a popup before the row tap stops the runtime safely`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        val popup = frame(GameState.POPUP, wallRow(17, 317, "2 500 000"), classifyList)
        device.frames.addAll(listOf(village(), popup))
        device.fallback = village()
        val outcome = runtime(session, device).run()
        assertTrue(outcome.reason.contains("screen changed"))
        assertTrue(device.taps.isEmpty())
        dir.deleteRecursively()
    }

    // ---- counter feed (stage 7) --------------------------------------------

    @Test
    fun `a verified upgrade feeds the counter and resets the attack count`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(listOf(village(), list(317), confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = village()
        runtime(session, device).run()
        val counters = session.loadTriggerState().counters
        assertEquals(0, counters.attacksSinceVerified)
        assertEquals(1, counters.upgradesThisRun)
        dir.deleteRecursively()
    }

    @Test
    fun `onAttackCompleted increments the persisted attack counter`() {
        val (session, dir) = session(allowTapping = false)
        val device = FakeDevice()
        val runtime = runtime(session, device)
        runtime.onAttackCompleted()
        runtime.onAttackCompleted()
        assertEquals(12, session.loadTriggerState().counters.attacksSinceVerified)
        dir.deleteRecursively()
    }

    // ---- repeat (stage 8, §5.5) --------------------------------------------

    @Test
    fun `repeat upgrades a second wall only after the first is verified`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // Two full cycles; the second list shows a fresh wall at level 13.
        // The counters model the real spend: 5,000,000 -> 2,500,000 -> 0.
        device.frames.addAll(
            listOf(
                village(), list(317), confirmation(), confirmation(),
                list(316, gold = "2 500 000"),
                list(230, level = 13, gold = "2 500 000"),
                confirmation(level = 13), confirmation(level = 13),
                list(229, level = 13, gold = "0")
            )
        )
        device.fallback = village()
        val outcome = runtime(session, device, allowRepeat = true, maxRepeats = 5).run()
        assertEquals(2, outcome.verifiedUpgrades)
        assertEquals(2, session.loadTriggerState().counters.upgradesThisRun)
        dir.deleteRecursively()
    }

    @Test
    fun `repeat is refused when the previous upgrade was not verified`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // First attempt unverified (count unchanged); no repeat may follow.
        device.frames.addAll(listOf(village(), list(317), confirmation(), confirmation(), list(317)))
        device.fallback = village()
        val outcome = runtime(session, device, allowRepeat = true, maxRepeats = 5).run()
        assertEquals(0, outcome.verifiedUpgrades)
        // Exactly one row tap + one confirm tap; no second cycle.
        assertEquals(2, device.taps.size)
        dir.deleteRecursively()
    }

    @Test
    fun `repeat stops at the configured ceiling`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // Two full verifiable cycles; maxRepeats = 1 must stop a third.
        device.frames.addAll(
            listOf(
                village(), list(317), confirmation(), confirmation(),
                list(316, gold = "2 500 000"),
                list(315, gold = "2 500 000"),
                confirmation(), confirmation(),
                list(314, gold = "0")
            )
        )
        // A third wall is available, so only the ceiling — not a missing wall — stops it.
        device.fallback = list(313)
        val outcome = runtime(session, device, allowRepeat = true, maxRepeats = 1).run()
        // maxRepeats = 1 → the first upgrade plus one repeat.
        assertEquals(2, outcome.verifiedUpgrades)
        // Two cycles = two row taps + two confirm taps; the ceiling blocks a third row tap.
        assertEquals(4, device.taps.size)
        dir.deleteRecursively()
    }

    // ---- execution speed (stage 8, §5.6) -----------------------------------

    @Test
    fun `speed scales the inter-action delays`() {
        val (session, dir) = session(allowTapping = false)
        val device = FakeDevice()
        val normal = runtime(session, device, speed = 1f)
        val fast = runtime(session, device, speed = 2f)
        assertEquals(1200L, normal.delayMs(1200L))
        assertEquals(600L, fast.delayMs(1200L))
        dir.deleteRecursively()
    }

    @Test
    fun `a faster speed shortens the waits between actions`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(listOf(village(), list(317), confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = village()
        runtime(session, device, speed = 2f).run()
        assertTrue("every wait is scaled down", device.waits.all { it <= 600L })
        assertTrue(device.waits.isNotEmpty())
        dir.deleteRecursively()
    }

    // ---- reserve helper unit checks ----------------------------------------

    @Test
    fun `reserve recheck passes when the balance keeps the reserve after the cost`() {
        val result = AutoWallsReserve.recheck(5_000_000, 1_000_000, 2_500_000, "gold")
        assertTrue(result.ok)
    }

    @Test
    fun `reserve recheck refuses when the cost breaks the reserve`() {
        val result = AutoWallsReserve.recheck(3_000_000, 1_000_000, 2_500_000, "gold")
        assertFalse(result.ok)
        assertTrue(result.reason.contains("breaks reserve"))
    }

    @Test
    fun `reserve recheck refuses an unreadable balance or price`() {
        assertFalse(AutoWallsReserve.recheck(null, 1_000_000, 2_500_000, "gold").ok)
        assertFalse(AutoWallsReserve.recheck(5_000_000, 1_000_000, 0, "gold").ok)
    }

    // ---- Round 4.2: the approved single-wall upgrade ------------------------

    /**
     * The approved single-wall flow (Round 4.2 Stage D).
     *
     * The contract these tests pin:
     *  - no approval means no gesture at all;
     *  - the approval must BE the row the last scan selected, and that scan
     *    must still be fresh;
     *  - the row is re-located by IDENTITY on the open wall list, never by a
     *    replayed coordinate;
     *  - only a readable positive gold/elixir price may be tapped;
     *  - a free builder must be proven live (or by the fresh scan's live
     *    reading);
     *  - exactly ONE wall is upgraded, and the run stops there even when
     *    repeats are enabled and a second wall is on the list.
     */

    /**
     * A wall-list frame whose builder strip is visible: 6/6 free, regular face.
     *
     * The live gold counter is part of the frame because the real Buildings &
     * Heroes panel shows the resource HUD. The runtime re-checks affordability
     * on this frame before it selects the row, so a fixture without a readable
     * balance could not model a real, safe run.
     */
    private fun wallListWithBuilders(
        level: Int = 17,
        count: Int = 317,
        price: String = "2 500 000",
        classify: (OcrBox) -> ResourceKind? = classifyListWithCounter,
    ): WallFrame {
        val built = frame(
            GameState.UPGRADE_PANEL,
            listOf(goldCounter) + wallRow(level, count, price) +
                listOf(line("6/6", 820, 1700, 900, 1760)),
            classify
        )
        built.builderFaceAt = { BuilderFaceKind.REGULAR }
        return built
    }

    /** A wall-list frame with NO readable price on the row. */
    private fun wallListWithoutPrice(level: Int = 17, count: Int = 317): WallFrame {
        val built = frame(
            GameState.UPGRADE_PANEL,
            listOf(
                line("$level", 40, 300, 120, 340),
                line("Wall x $count", 40, 350, 400, 400)
            ),
            classifyList
        )
        built.builderFaceAt = { BuilderFaceKind.REGULAR }
        return built
    }

    /** The classifier that reads a list price as a gem/dark payment. */
    private val classifyDark: (OcrBox) -> ResourceKind? =
        { box -> if (box.left < 500) ResourceKind.DARK else null }

    private fun candidate(
        level: Int = 17,
        price: Long = 2_500_000L,
        currency: String = "gold",
        count: Int? = 317,
    ) = WallCandidate(
        id = "wall:L$level:C${count ?: -1}:P$price:$currency",
        level = level,
        price = price,
        currency = currency,
        listIndex = 0,
        confidence = 0.9f,
        count = count,
        title = "Wall x $count",
        state = WallRowState.IDENTIFIED,
    )

    /** A scan report that stands behind an approval. */
    private fun scanReport(
        selected: WallCandidate?,
        at: Long = System.currentTimeMillis(),
        builderFree: Int? = 6,
        builderConfidence: Float = 0.9f,
        builderEvidence: String = WallBuilderState.EVIDENCE_LIVE,
    ) = AutoWallsScanReport(
        at = at,
        foregroundPackage = AutoWallsScan.GAME_PACKAGE,
        gameForeground = true,
        captured = true,
        candidates = listOfNotNull(selected),
        eligible = listOfNotNull(selected),
        selected = selected,
        builderDetected = builderFree != null,
        builderStatus = if (builderFree != null) "AVAILABLE" else "UNCERTAIN",
        builderFree = builderFree,
        builderTotal = 6,
        builderBusy = 0,
        builderConfidence = builderConfidence,
        builderEvidence = builderEvidence,
        selectedAffordable = true,
        scanId = 4242L,
        profileTag = "#TEST",
    )

    @Test
    fun `an approved run without an approval refuses and never taps`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(listOf(wallListWithBuilders(), confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = wallListWithBuilders()
        val outcome = runtime(session, device).runOnce(null, scanReport(candidate()))
        assertEquals(AutoWallsState.SAFETY_BLOCKED, outcome.state)
        assertTrue(outcome.reason.contains("one explicit approval is required"))
        assertTrue("no approval means no gesture", device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `an approved run upgrades exactly one wall and stops`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // The verification frame shows the upgraded group AND a second, cheaper
        // wall: the single-wall flow must not go for the second one.
        device.frames.addAll(
            listOf(
                wallListWithBuilders(), confirmation(), confirmation(),
                frame(
                    GameState.UPGRADE_PANEL,
                    wallRow(17, 316, "2 500 000", top = 300) +
                        wallRow(13, 230, "1 000 000", top = 500),
                    classifyList
                )
            )
        )
        device.fallback = wallListWithBuilders()
        val outcome = runtime(session, device).runOnce(candidate(), scanReport(candidate()))
        assertEquals(1, outcome.verifiedUpgrades)
        assertEquals("one row tap and one confirm tap", 2, device.taps.size)
        assertEquals(
            ScreenBox(40, 350, 400, 400),
            device.taps[0]
        )
        assertEquals(confirmBox, device.taps[1])
        assertEquals("only one upgrade is counted", 1, session.loadTriggerState().counters.upgradesThisRun)
        dir.deleteRecursively()
    }

    @Test
    fun `an approved run never repeats even when repeats are enabled`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // Enough frames for TWO complete cycles; the single-wall flow may only
        // run the first one.
        device.frames.addAll(
            listOf(
                wallListWithBuilders(), confirmation(), confirmation(), list(316, gold = "2 500 000"),
                list(230, level = 13), confirmation(level = 13), confirmation(level = 13), list(229, level = 13)
            )
        )
        device.fallback = wallListWithBuilders()
        val outcome = runtime(session, device, allowRepeat = true, maxRepeats = 5)
            .runOnce(candidate(), scanReport(candidate()))
        assertEquals(1, outcome.verifiedUpgrades)
        assertEquals("no second wall may be tapped", 2, device.taps.size)
        dir.deleteRecursively()
    }

    @Test
    fun `an approved run refuses when the approval is not the scanned row`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(listOf(wallListWithBuilders(), confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = wallListWithBuilders()
        val approved = candidate(price = 1_500_000L)
        val outcome = runtime(session, device).runOnce(approved, scanReport(candidate()))
        assertTrue(outcome.reason.contains("not the wall the last scan selected"))
        assertTrue("a mismatched approval may never tap", device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `an approved run refuses a stale scan`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(listOf(wallListWithBuilders(), confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = wallListWithBuilders()
        val stale = scanReport(
            candidate(),
            at = System.currentTimeMillis() - AutoWallsRuntime.APPROVED_SCAN_MAX_AGE_MS - 1L
        )
        val outcome = runtime(session, device).runOnce(candidate(), stale)
        assertTrue(outcome.reason.contains("too old"))
        assertTrue("a stale approval may never tap", device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `an approved run refuses a gem payment`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(
            listOf(
                wallListWithBuilders(classify = classifyDark), confirmation(), confirmation(), list(316, gold = "2 500 000")
            )
        )
        device.fallback = wallListWithBuilders(classify = classifyDark)
        val dark = candidate(currency = "dark")
        val outcome = runtime(session, device).runOnce(dark, scanReport(dark))
        assertTrue(outcome.reason.contains("only gold or elixir"))
        assertTrue("a gem-paid wall may never be tapped", device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `an approved run refuses a row whose price was not read`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(
            listOf(wallListWithoutPrice(), confirmation(), confirmation(), list(316, gold = "2 500 000"))
        )
        device.fallback = wallListWithoutPrice()
        // The scan selected the partially-read row (price 0, currency unknown).
        val partial = WallCandidate(
            id = "wall:L17:C317:P0:unknown",
            level = 17,
            price = 0L,
            currency = "unknown",
            listIndex = 0,
            confidence = 0.35f,
            count = 317,
            title = "Wall x 317",
            state = WallRowState.PARTIAL,
        )
        val outcome = runtime(session, device).runOnce(partial, scanReport(partial))
        assertTrue(
            "the refusal must name the unreadable price: ${outcome.reason}",
            outcome.reason.contains("price was not readable") ||
                outcome.reason.contains("no readable price")
        )
        assertTrue("an unreadable price may never be tapped", device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `an approved run refuses when no builder is proven free`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // No builder strip in the live frame and none in the scan: there is no
        // evidence that a builder is free.
        device.frames.addAll(listOf(list(317), confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = list(317)
        val scan = scanReport(candidate(), builderFree = null, builderEvidence = WallBuilderState.EVIDENCE_NONE)
        val outcome = runtime(session, device).runOnce(candidate(), scan)
        assertTrue(outcome.reason.contains("builder not available"))
        assertTrue("no builder evidence means no tap", device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `an approved run falls back to the fresh scan's builder reading`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // The open list hides the builder strip, but the scan the approval came
        // from read it live.
        device.frames.addAll(listOf(list(317), confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = list(317)
        val scan = scanReport(candidate(), builderFree = 6, builderConfidence = 0.9f)
        val outcome = runtime(session, device).runOnce(candidate(), scan)
        assertEquals(1, outcome.verifiedUpgrades)
        assertEquals(2, device.taps.size)
        dir.deleteRecursively()
    }

    @Test
    fun `an approved run refuses when the wall list is not open`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(listOf(village(), confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = village()
        val outcome = runtime(session, device).runOnce(candidate(), scanReport(candidate()))
        assertTrue(outcome.reason.contains("wall list is not open"))
        assertTrue("the village screen may never be tapped", device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `an approved wall is re-located by identity after a read-only scroll`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // The first viewport shows a different wall; the approved one is found
        // by scrolling down, never by replaying a coordinate.
        device.frames.addAll(
            listOf(
                wallListWithBuilders(level = 16, count = 275, price = "1 500 000"),
                wallListWithBuilders(),
                confirmation(),
                confirmation(),
                list(316, gold = "2 500 000")
            )
        )
        device.fallback = wallListWithBuilders()
        val outcome = runtime(session, device).runOnce(candidate(), scanReport(candidate()))
        assertEquals(1, outcome.verifiedUpgrades)
        assertEquals("the approved row was found after one read-only scroll", 1, device.scrolls)
        assertEquals(2, device.taps.size)
        dir.deleteRecursively()
    }

    @Test
    fun `an approved wall that is not on the list is never substituted`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // The list only ever shows a different wall.
        device.frames.addAll(
            listOf(
                wallListWithBuilders(level = 16, count = 275, price = "1 500 000"),
                wallListWithBuilders(level = 16, count = 275, price = "1 500 000"),
                confirmation(),
                confirmation(),
                list(274)
            )
        )
        device.fallback = wallListWithBuilders(level = 16, count = 275, price = "1 500 000")
        val outcome = runtime(session, device).runOnce(candidate(), scanReport(candidate()))
        assertTrue(outcome.reason.contains("approved wall was not found"))
        assertTrue("a different wall may never be tapped", device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `an approved run is refused while tapping is disabled`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = false)
        val device = FakeDevice()
        device.frames.addAll(listOf(wallListWithBuilders(), confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = wallListWithBuilders()
        val outcome = runtime(session, device).runOnce(candidate(), scanReport(candidate()))
        assertEquals(AutoWallsState.SAFETY_BLOCKED, outcome.state)
        assertTrue(outcome.reason.contains("tapping is disabled"))
        assertTrue(device.taps.isEmpty())
        dir.deleteRecursively()
    }

    // ---- Round 4.4 Stage 5: the controlled one-wall path --------------------

    @Test
    fun `the final confirmation tap is withheld until device validation proves it`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(listOf(wallListWithBuilders(), confirmation(), confirmation()))
        device.fallback = wallListWithBuilders()
        // The default of the runtime is that the final spend tap is disabled.
        val outcome = runtime(session, device, allowFinalConfirmation = false)
            .runOnce(candidate(), scanReport(candidate()))
        assertEquals(AutoWallsState.SAFETY_BLOCKED, outcome.state)
        assertTrue(
            "the reason must name the missing validation: ${outcome.reason}",
            outcome.reason.contains("final confirmation tap is disabled")
        )
        // The row WAS selected (one tap) but the spend never happened.
        assertEquals("only the row tap, never the confirm tap", 1, device.taps.size)
        assertEquals(0, outcome.verifiedUpgrades)
        assertTrue(
            "the dialog was validated before the stop",
            session.machine!!.statuses().contains(WallEventStatus.CONFIRMATION_VALIDATED)
        )
        dir.deleteRecursively()
    }

    @Test
    fun `an unreadable balance stops the run before the row tap`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // The HUD counter is not readable on this frame.
        val blind = frame(
            GameState.UPGRADE_PANEL,
            wallRow(17, 317, "2 500 000"),
            classifyList
        )
        blind.builderFaceAt = { BuilderFaceKind.REGULAR }
        device.frames.addAll(listOf(blind, confirmation(), confirmation()))
        device.fallback = blind
        val outcome = runtime(session, device).runOnce(candidate(), scanReport(candidate()))
        assertTrue(
            "the reason must name the affordability re-check: ${outcome.reason}",
            outcome.reason.contains("affordability re-check failed")
        )
        assertTrue("an unknown balance may never authorize a tap", device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `a balance that cannot cover the price stops the run before the row tap`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        val poor = frame(
            GameState.UPGRADE_PANEL,
            listOf(line("1 000 000", 700, 100, 1000, 160)) + wallRow(17, 317, "2 500 000"),
            classifyListWithCounter
        )
        poor.builderFaceAt = { BuilderFaceKind.REGULAR }
        device.frames.addAll(listOf(poor, confirmation(), confirmation()))
        device.fallback = poor
        val outcome = runtime(session, device).runOnce(candidate(), scanReport(candidate()))
        assertTrue(
            "the reason must name the affordability re-check: ${outcome.reason}",
            outcome.reason.contains("affordability re-check failed")
        )
        assertTrue("an unaffordable wall may never be tapped", device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `an approved run reverses upward via scrollUp when starting at the bottom`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        val bottomFrame = frame(
            GameState.UPGRADE_PANEL,
            listOf(
                line("Buildings & Heroes", 1200, 40, 2300, 90),
                line("50 000 000", 700, 100, 1000, 160),
                line("Bomb x 8", 1220, 250, 1800, 290),
                line("Town Hall", 1220, 620, 1800, 660),
                line("6/6", 1250, 960, 1340, 995)
            ),
            { box ->
                when {
                    box.top < 170 -> ResourceKind.GOLD
                    else -> ResourceKind.GOLD
                }
            },
            width = 2400,
            height = 1080
        ).apply { builderFaceAt = { BuilderFaceKind.REGULAR } }

        val targetFrame = wallListWithBuilders()
        // While at bottom, observe() keeps returning bottomFrame until scrollUp switches the viewport.
        var atTop = false
        device.onScrollUp = {
            atTop = true
            device.frames.addLast(targetFrame)
        }
        device.frames.addLast(bottomFrame)
        device.frames.addLast(bottomFrame)
        device.fallback = confirmation()
        val outcome = runtime(session, device, allowFinalConfirmation = false)
            .runOnce(candidate(), scanReport(candidate()))

        assertTrue("must have reversed upward using scrollUp", device.upScrolls >= 1)
        assertTrue("must have scrolled down first to detect bottom: ${device.scrolls}", device.scrolls >= 1)
        assertTrue(atTop)
        assertEquals("must tap the re-acquired approved row", 1, device.taps.size)
        assertTrue(outcome.reason.contains("final confirmation tap is disabled"))
        dir.deleteRecursively()
    }

    @Test
    fun `TapRow proceeds when raw state is UNKNOWN but WallMenu proves the list is open`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        // Same Wall x 317 panel, except raw classifier returned UNKNOWN due to header text OCR variance.
        val unknownHeaderList = frame(
            GameState.UNKNOWN,
            wallRow(17, 317, "2 500 000") +
                listOf(line("5 000 000", 700, 100, 1000, 160), line("2/5", 100, 1950, 180, 2000)),
            classifyListWithCounter
        ).apply { builderFaceAt = { BuilderFaceKind.REGULAR } }

        device.frames.addAll(listOf(unknownHeaderList, confirmation(), confirmation(), list(316, gold = "2 500 000")))
        device.fallback = unknownHeaderList
        val outcome = runtime(session, device, allowFinalConfirmation = false)
            .runOnce(candidate(), scanReport(candidate()))

        assertFalse("must not falsely abort with screen changed: ${outcome.reason}", outcome.reason.contains("screen changed"))
        assertEquals(1, device.taps.size)
        dir.deleteRecursively()
    }

    @Test
    fun `live screen only approved run stops safely after selecting exact wall row`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(listOf(wallListWithBuilders(), confirmation(), confirmation()))
        device.fallback = wallListWithBuilders()
        val liveOnlyReport = scanReport(candidate()).copy(
            profileTag = null,
            goldBalance = 5_000_000L,
            goldState = BalanceState.READABLE_AND_VERIFIED,
            bottomReached = true,
            viewports = 1,
            outcome = ScanOutcome.ROWS_DETECTED,
            builderEvidence = WallBuilderState.EVIDENCE_LIVE,
        )

        val outcome = runtime(session, device, allowFinalConfirmation = false)
            .runOnce(candidate(), liveOnlyReport)

        assertEquals(AutoWallsState.SAFETY_BLOCKED, outcome.state)
        assertEquals("only the row tap must execute before stopping on game confirm", 1, device.taps.size)
        assertEquals(0, outcome.verifiedUpgrades)
        dir.deleteRecursively()
    }

    @Test
    fun `live screen only approved run refuses retained builder reading without live strip`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        device.frames.addAll(listOf(list(317), confirmation(), confirmation()))
        device.fallback = list(317)
        val retainedLiveReport = scanReport(
            candidate(),
            builderFree = 6,
            builderConfidence = 0.9f,
            builderEvidence = WallBuilderState.EVIDENCE_RETAINED
        ).copy(profileTag = null)

        val outcome = runtime(session, device, allowFinalConfirmation = false)
            .runOnce(candidate(), retainedLiveReport)

        assertTrue(outcome.reason.contains("builder not available"))
        assertTrue("retained builder without live evidence must never tap in live-only mode", device.taps.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `runOnce validates live Wall Level 16 action dock and recovers builder majority after uncertain first read`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        fun elixirListFrame(fraction: String, face: BuilderFaceKind?) = frame(
            GameState.UPGRADE_PANEL,
            listOf(
                line("Buildings & Heroes", 1780, 35, 2240, 85),
                line("26 000 000", 1120, 100, 1460, 140),
                line("17", 1680, 365, 1730, 415),
                line("Wall x 30", 1740, 365, 1930, 405),
                line("5 000 000", 2040, 415, 2270, 445),
                line(fraction, 1740, 960, 1820, 995),
            ),
            { box -> if (box.top in 100..140 || box.top in 410..450) ResourceKind.ELIXIR else null },
            width = 2400,
            height = 1080,
        ).apply { builderFaceAt = { face } }

        val dockFrame = frame(
            GameState.UPGRADE_PANEL,
            listOf(
                line("Buildings & Heroes", 1780, 35, 2240, 85),
                line("Wall x 30", 1740, 365, 1930, 405),
                line("5 000 000", 2040, 415, 2270, 445),
                line("Wall (Level 16)", 630, 600, 1010, 650),
                line("Info", 590, 795, 665, 830),
                line("Select ROW", 770, 775, 895, 835),
                line("Upgrade MORE", 955, 765, 1100, 835),
                line("5 000 000", 545, 862, 685, 890),
                line("Upgrade", 560, 960, 695, 995),
                line("5 000 000", 755, 862, 895, 890),
                line("Upgrade", 768, 960, 905, 995),
                line("5", 1020, 835, 1065, 875),
                line("Upgrade", 975, 960, 1110, 995),
            ),
            { box ->
                when {
                    box.left in 520..700 && box.top in 850..905 -> ResourceKind.GOLD
                    box.left in 730..920 && box.top in 850..905 -> ResourceKind.ELIXIR
                    else -> null
                }
            },
            width = 2400,
            height = 1080,
        )

        device.frames.addAll(listOf(elixirListFrame("1/5", null), dockFrame, dockFrame))
        device.freshCaptures.addAll(
            listOf(
                elixirListFrame("1/5", BuilderFaceKind.REGULAR),
                elixirListFrame("1/5", BuilderFaceKind.REGULAR),
                elixirListFrame("1/5", BuilderFaceKind.REGULAR),
            )
        )
        device.fallback = dockFrame

        val approvedWall = candidate(level = 17, price = 5_000_000L, currency = "elixir", count = 30)
        val liveOnlyReport = scanReport(
            approvedWall,
            builderFree = null,
            builderEvidence = WallBuilderState.EVIDENCE_NONE,
        ).copy(
            builderDetected = false,
            builderStatus = "UNCERTAIN",
            builderTotal = null,
            builderBusy = null,
            profileTag = null,
        )

        val outcome = runtime(session, device, allowFinalConfirmation = false)
            .runOnce(approvedWall, liveOnlyReport)

        assertEquals(outcome.reason, AutoWallsState.SAFETY_BLOCKED, outcome.state)
        assertTrue(outcome.reason, outcome.reason.contains("final confirmation tap is disabled"))
        assertEquals(1, device.taps.size)
        assertEquals(0, outcome.verifiedUpgrades)
        assertTrue(session.machine!!.statuses().contains(WallEventStatus.CONFIRMATION_VALIDATED))
        dir.deleteRecursively()
    }

    @Test
    fun `runOnce does not abort on false screen changed when pre-tap recapture of open wall list is classified as generic POPUP`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        val popupWallList = frame(
            state = GameState.POPUP,
            lines = listOf(
                line("Buildings & Heroes", 1780, 35, 2240, 85),
                line("5 000 000", 1020, 40, 1340, 82),
                line("17", 1680, 365, 1730, 415),
                line("Wall x 317", 1740, 365, 1930, 405),
                line("2 500 000", 2040, 415, 2270, 445),
                line("6/6", 1740, 960, 1820, 995),
            ),
            classify = { box ->
                when {
                    box.top in 35..85 && box.left in 980..1400 -> ResourceKind.GOLD
                    box.top in 410..450 && box.left >= 1900 -> ResourceKind.GOLD
                    else -> null
                }
            },
            width = 2400,
            height = 1080,
            popupKind = PopupKind.GENERIC,
        ).apply { builderFaceAt = { BuilderFaceKind.REGULAR } }

        device.frames.addAll(
            listOf(
                popupWallList,
                confirmation(),
                confirmation(),
                list(316, gold = "2 500 000"),
            )
        )
        device.fallback = list(316, gold = "2 500 000")

        val outcome = runtime(session, device, allowFinalConfirmation = true)
            .runOnce(candidate(), scanReport(candidate()))

        assertEquals(outcome.reason, 1, outcome.verifiedUpgrades)
        assertTrue(session.machine!!.statuses().contains(WallEventStatus.VERIFIED))
        assertFalse(outcome.reason.contains("screen changed", ignoreCase = true))
        dir.deleteRecursively()
    }

    @Test
    fun `runOnce recovers live builders when scan report had NONE evidence and open list shows 3 of 6 free`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        val liveList3Of6 = frame(
            state = GameState.UPGRADE_PANEL,
            lines = listOf(
                line("Buildings & Heroes", 1780, 35, 2240, 85),
                line("5 000 000", 1020, 40, 1340, 82),
                line("17", 1680, 365, 1730, 415),
                line("Wall x 317", 1740, 365, 1930, 405),
                line("2 500 000", 2040, 415, 2270, 445),
                line("3/6", 1740, 960, 1820, 995),
            ),
            classify = { box ->
                when {
                    box.top in 35..85 && box.left in 980..1400 -> ResourceKind.GOLD
                    box.top in 410..450 && box.left >= 1900 -> ResourceKind.GOLD
                    else -> null
                }
            },
            width = 2400,
            height = 1080,
        ).apply { builderFaceAt = { BuilderFaceKind.REGULAR } }

        device.frames.addAll(
            listOf(
                liveList3Of6,
                confirmation(),
                confirmation(),
                list(316, gold = "2 500 000"),
            )
        )
        device.fallback = list(316, gold = "2 500 000")

        val scanWithMissingBuilders = scanReport(
            selected = candidate(),
            builderFree = null,
            builderConfidence = 0f,
            builderEvidence = WallBuilderState.EVIDENCE_NONE,
        )

        val outcome = runtime(session, device, allowFinalConfirmation = true)
            .runOnce(candidate(), scanWithMissingBuilders)

        assertEquals(outcome.reason, 1, outcome.verifiedUpgrades)
        assertTrue(session.machine!!.statuses().contains(WallEventStatus.VERIFIED))
        dir.deleteRecursively()
    }

    @Test
    fun `runOnce validates stacked Wall plus Level 15 action dock instead of rejecting as not a wall upgrade dialog`(): Unit = runBlocking {
        val (session, dir) = session(allowTapping = true)
        val device = FakeDevice()
        val listL16 = frame(
            GameState.UPGRADE_PANEL,
            listOf(
                line("Buildings & Heroes", 1780, 35, 2240, 85),
                line("26 000 000", 1120, 100, 1460, 140),
                line("16", 1680, 365, 1730, 415),
                line("Wall x 240", 1740, 365, 1930, 405),
                line("4 000 000", 2040, 415, 2270, 445),
                line("3/6", 1740, 960, 1820, 995),
            ),
            { box -> if (box.top in 100..140 || box.top in 410..450) ResourceKind.ELIXIR else null },
            width = 2400,
            height = 1080,
        ).apply { builderFaceAt = { BuilderFaceKind.REGULAR } }

        // Matches v1 recording: stacked floating "Wall" and "Level 15" above action buttons
        val stackedDock = frame(
            GameState.UPGRADE_PANEL,
            listOf(
                line("Buildings & Heroes", 1780, 35, 2240, 85),
                line("Wall x 240", 1740, 365, 1930, 405),
                line("4 000 000", 2040, 415, 2270, 445),
                line("Wall", 780, 560, 860, 600),
                line("Level 15", 740, 605, 900, 645),
                line("Info", 590, 795, 665, 830),
                line("Select ROW", 770, 775, 895, 835),
                line("Upgrade MORE", 955, 765, 1100, 835),
                line("4 000 000", 545, 862, 685, 890),
                line("Upgrade", 560, 960, 695, 995),
                line("4 000 000", 755, 862, 895, 890),
                line("Upgrade", 768, 960, 905, 995),
                line("4", 1020, 835, 1065, 875),
                line("Upgrade", 975, 960, 1110, 995),
            ),
            { box ->
                when {
                    box.left in 520..700 && box.top in 850..905 -> ResourceKind.GOLD
                    box.left in 730..920 && box.top in 850..905 -> ResourceKind.ELIXIR
                    else -> null
                }
            },
            width = 2400,
            height = 1080,
        )

        val l16Candidate = candidate(
            level = 16,
            price = 4_000_000L,
            currency = "elixir",
            count = 240,
        )
        device.frames.addAll(listOf(listL16, stackedDock, stackedDock))
        device.fallback = stackedDock

        val outcome = runtime(session, device, allowFinalConfirmation = false)
            .runOnce(l16Candidate, scanReport(l16Candidate, builderFree = 3))

        assertEquals(outcome.reason, AutoWallsState.SAFETY_BLOCKED, outcome.state)
        assertTrue(outcome.reason, outcome.reason.contains("final confirmation tap is disabled"))
        assertFalse(outcome.reason.contains("not a wall upgrade dialog", ignoreCase = true))
        assertEquals(1, device.taps.size)
        assertTrue(session.machine!!.statuses().contains(WallEventStatus.CONFIRMATION_VALIDATED))
        dir.deleteRecursively()
    }

    private fun AutoWallsMachine.statuses(): List<WallEventStatus> = events.map { it.status }
}