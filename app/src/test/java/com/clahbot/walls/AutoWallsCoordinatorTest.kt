package com.clahbot.walls

import com.clahbot.game.GameState
import com.clahbot.game.ScreenBox
import com.clahbot.game.ScreenObservation
import com.clahbot.gesture.GestureAuthority
import com.clahbot.ocr.BuilderFaceKind
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.ocr.ResourceKind
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.File
import java.nio.file.Files

class AutoWallsCoordinatorTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private lateinit var tempDir: File
    private lateinit var repository: AutoWallsRepository
    private lateinit var authority: GestureAuthority

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("coordinator_test").toFile()
        repository = AutoWallsRepository(
            File(tempDir, "cfg.json"),
            File(tempDir, "run.json"),
            File(tempDir, "hist.json"),
            File(tempDir, "trig.json"),
            File(tempDir, "scan.json"),
            File(tempDir, "bld.json"),
        )
        authority = GestureAuthority()
    }

    @After
    fun tearDown() {
        authority.cancelAll()
        tempDir.deleteRecursively()
    }

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrLine(text, OcrBox(left, top, right, bottom), emptyList())

    private fun wallRowLines(level: Int, count: Int, price: String, top: Int): List<OcrLine> = listOf(
        line("Buildings & Heroes", 1400, 30, 1980, 90),
        line(level.toString(), 1430, top + 60, 1490, top + 105),
        line("Wall x $count", 1560, top, 1820, top + 45),
        line(price, 1920, top + 55, 2180, top + 95),
    )

    private fun hudLines(gold: String, elixir: String, builders: String): List<OcrLine> = listOf(
        line(gold, 1020, 40, 1340, 82),
        line(elixir, 1020, 110, 1340, 152),
        line(builders, 1650, 960, 1790, 1030),
    )

    private fun listFrame(
        gold: String = "8 320 855",
        elixir: String = "13 800 155",
        builders: String = "3/6",
        wallLevel: Int = 16,
        wallCount: Int? = 240,
        wallPrice: String = "4 000 000",
        bottomTitle: String? = null,
        face: BuilderFaceKind = BuilderFaceKind.REGULAR,
        bandProfile: Int = 100,
    ): WallFrame {
        val lines = mutableListOf<OcrLine>()
        lines += hudLines(gold, elixir, builders)
        lines += line("Buildings & Heroes", 1400, 30, 1980, 90)
        if (wallCount != null) {
            lines += wallRowLines(wallLevel, wallCount, wallPrice, 340)
        }
        if (bottomTitle != null) {
            lines += line(bottomTitle, 1560, 620, 1950, 665)
            lines += line("15 000 000", 1920, 670, 2180, 710)
        }
        val classify: (OcrBox) -> ResourceKind? = { box ->
            when {
                box.top in 35..85 -> ResourceKind.GOLD
                box.top in 105..155 -> ResourceKind.ELIXIR
                box.top in 380..450 -> ResourceKind.ELIXIR
                box.top in 660..720 -> ResourceKind.GOLD
                else -> null
            }
        }
        val obs = ScreenObservation(
            state = GameState.UPGRADE_PANEL,
            confidence = 0.9f,
        )
        return WallFrame(obs, lines, 2400, 1080, 10_000L, classify).apply {
            builderFaceAt = { face }
            visualProfile = {
                WallListTraversal.WallVisualProfile(
                    bands = List(WallListTraversal.VISUAL_BANDS) { idx -> bandProfile + idx },
                )
            }
        }
    }

    /** Matches physical Clash dock seen in recordings (stacked "Wall" + "Level 15" + Gold/Elixir/Ring buttons). */
    private fun dockFrame(
        currentLevel: Int = 15,
        price: String = "4 000 000",
        gold: String = "8 320 855",
        elixir: String = "13 800 155",
    ): WallFrame {
        val lines = hudLines(gold, elixir, "3/6") + listOf(
            line("Buildings & Heroes", 1400, 30, 1980, 90),
            line("16", 1430, 400, 1490, 445),
            line("Wall x 240", 1560, 340, 1820, 385),
            line(price, 1920, 395, 2180, 435),
            // Stacked dock tooltip (causes v1 "not a wall upgrade dialog" when single-line omitted)
            line("Wall", 780, 400, 880, 435),
            line("Level $currentLevel", 750, 442, 910, 478),
            // Dock top row (bulk & info)
            line("Info", 550, 720, 680, 790),
            line("Select Row", 740, 720, 900, 790),
            line("Upgrade More", 940, 720, 1110, 790),
            // Dock bottom row (Gold / Elixir / Ring)
            line(price, 535, 865, 695, 895),
            line("Upgrade", 545, 920, 685, 975),
            line(price, 745, 865, 905, 895),
            line("Upgrade", 755, 920, 895, 975),
            line("4", 980, 860, 1020, 895),
            line("Upgrade", 955, 920, 1095, 975),
        )
        val classify: (OcrBox) -> ResourceKind? = { box ->
            when {
                box.top in 35..85 -> ResourceKind.GOLD
                box.top in 105..155 -> ResourceKind.ELIXIR
                box.top in 390..445 && box.left >= 1800 -> ResourceKind.ELIXIR
                box.top in 860..905 && box.centerX in 530..700 -> ResourceKind.GOLD
                box.top in 860..905 && box.centerX in 740..910 -> ResourceKind.ELIXIR
                else -> null
            }
        }
        val ringForbidden = ScreenBox(940, 850, 1120, 990)
        return WallFrame(
            ScreenObservation(state = GameState.UPGRADE_PANEL, confidence = 0.9f, forbidden = listOf(ringForbidden)),
            lines,
            2400,
            1080,
            10_000L,
            classify,
        ).apply { builderFaceAt = { BuilderFaceKind.REGULAR } }
    }

    private fun homeFrame(builders: String = "3/6"): WallFrame {
        val lines = hudLines("8 320 855", "13 800 155", builders) + listOf(
            line("Battle", 80, 920, 220, 990),
            line("Build", 2100, 920, 2280, 990),
        )
        val classify: (OcrBox) -> ResourceKind? = { box ->
            when {
                box.top in 35..85 -> ResourceKind.GOLD
                box.top in 105..155 -> ResourceKind.ELIXIR
                else -> null
            }
        }
        return WallFrame(
            ScreenObservation(state = GameState.HOME, confidence = 0.9f),
            lines,
            2400,
            1080,
            10_000L,
            classify,
        ).apply { builderFaceAt = { BuilderFaceKind.REGULAR } }
    }

    private class FakeDevice(var frames: MutableList<WallFrame>) : WallDevice {
        var idx = 0
        var scrollDowns = 0
        var scrollUps = 0
        var scrollBacks = 0
        var buildTaps = 0
        val rowTaps = mutableListOf<ScreenBox>()
        val confirmTaps = mutableListOf<ScreenBox>()
        var waitHook: (suspend () -> Unit)? = null
        override var scanOwnerId: Long = 0L

        private fun current(): WallFrame = frames[idx.coerceAtMost(frames.lastIndex)]

        override suspend fun observe(): WallFrame? = current()
        override suspend fun observeAgain(): WallFrame? = current()

        override suspend fun tap(box: ScreenBox): Boolean = true
        override suspend fun tapBuildButton(box: ScreenBox): Boolean {
            buildTaps++
            if (idx < frames.lastIndex) idx++
            return true
        }
        override suspend fun tapWallEntry(box: ScreenBox): Boolean = true
        override suspend fun scroll(panel: WallListTraversal.WallListPanel?): Boolean {
            scrollDowns++
            if (idx < frames.lastIndex) idx++
            return true
        }
        override suspend fun scrollUp(panel: WallListTraversal.WallListPanel?): Boolean {
            scrollUps++
            if (idx < frames.lastIndex) idx++
            return true
        }
        override suspend fun scrollBack(steps: Int, panel: WallListTraversal.WallListPanel?): Int {
            scrollBacks += steps
            return steps
        }
        override suspend fun tapRow(box: ScreenBox): Boolean {
            rowTaps += box
            if (idx < frames.lastIndex) idx++
            return true
        }
        override suspend fun tapConfirm(box: ScreenBox): Boolean {
            confirmTaps += box
            if (idx < frames.lastIndex) idx++
            return true
        }
        override suspend fun wait(ms: Long) {
            waitHook?.invoke()
        }
        override fun now(): Long = 20_000L
        override fun endWallTxn() = authority_nop()
        private fun authority_nop() = Unit
    }

    private fun buildCoordinator(
        device: FakeDevice,
        allowFinalConfirmation: Boolean,
        fg: () -> String? = { AutoWallsScan.GAME_PACKAGE },
    ) = AutoWallsCoordinator(
        repository = repository,
        device = device,
        gestureAuthority = authority,
        allowFinalConfirmation = allowFinalConfirmation,
        foreground = fg,
    )

    @Test
    fun `non game foreground aborts safely in preflight without tapping`() = runBlocking {
        repository.saveConfig(AutoWallsConfig(enabled = true))
        val device = FakeDevice(mutableListOf(homeFrame()))
        val result = buildCoordinator(device, allowFinalConfirmation = false, fg = { "com.android.launcher" }).run()
        assertEquals(AutoWallsOpPhase.FAILED, result.phase)
        assertTrue(result.detail.contains("not in the foreground", ignoreCase = true))
        assertEquals(0, device.buildTaps)
        assertTrue(device.rowTaps.isEmpty())
    }

    @Test
    fun `zero free builders aborts in preflight without scrolling the Build menu`() = runBlocking {
        repository.saveConfig(AutoWallsConfig(enabled = true, upgradeMode = WallUpgradeMode.ONE_WALL))
        val device = FakeDevice(mutableListOf(homeFrame(builders = "0/5")))
        val result = buildCoordinator(device, allowFinalConfirmation = true).run()

        assertEquals(AutoWallsOpPhase.FAILED, result.phase)
        assertTrue(result.detail.contains("No free builders (0/5 free)"))
        assertEquals(0, device.buildTaps)
        assertEquals(0, device.scrollDowns)
        assertTrue(device.rowTaps.isEmpty())
    }

    @Test
    fun `single-pass scan revisits target directly without rewinding to top and respects safety guard`() = runBlocking {
        repository.saveConfig(AutoWallsConfig(enabled = true, upgradeMode = WallUpgradeMode.ONE_WALL))
        val wallView = listFrame(wallCount = 240, bandProfile = 120)
        val bottomView1 = listFrame(wallCount = null, bottomTitle = "Town Hall", bandProfile = 240)
        val bottomView2 = listFrame(wallCount = null, bottomTitle = "Town Hall", bandProfile = 240)
        val device = FakeDevice(
            mutableListOf(
                homeFrame(),     // initial HUD check
                wallView,        // after Build tap -> vp0 has Wall x 240
                bottomView1,     // scroll 1 -> Town Hall
                bottomView2,     // scroll 2 -> bottom unchanged #1
                bottomView2,     // scroll 3 -> bottom unchanged #2 -> BOTTOM_CONFIRMED
                wallView,        // targeted scrollUp brings Wall x 240 back without scrollBack(3)
                dockFrame(),     // after row tap -> stacked "Wall\nLevel 15" dock
            )
        )

        val progress = buildCoordinator(device, allowFinalConfirmation = false).run()

        assertEquals(AutoWallsOpPhase.STOPPED, progress.phase)
        assertEquals(0, device.scrollBacks) // Single-pass targeted revisit, zero blind full rewind!
        assertEquals(1, device.buildTaps)
        assertEquals(1, device.rowTaps.size)
        assertTrue(device.confirmTaps.isEmpty()) // Safety guard prevented spend tap!
        assertEquals(15, progress.dockCurrentLevel)
        assertEquals(16, progress.dockNextLevel)
        assertTrue(progress.detail.contains("Lv 15 -> 16"))
    }

    @Test
    fun `budget mode upgrades multiple walls one by one and stops cleanly at reserve`() = runBlocking {
        repository.saveConfig(
            AutoWallsConfig(
                enabled = true,
                upgradeMode = WallUpgradeMode.BUDGET_MODE,
                selection = WallCurrencyPolicy.ELIXIR_ONLY.toSelectionConfig(WallSelectionConfig()),
            )
        )
        repository.saveTrigger(
            WallTriggerState(
                config = WallTriggerConfig(
                    goldReserve = 1_000_000L,
                    elixirReserve = 4_000_000L,
                    maxUpgradesPerRun = 5,
                )
            )
        )
        // Starting Elixir: 13,800,155 with 4,000,000 reserve -> 9,800,155 spendable -> can buy TWO 4M walls, third blocked (1.8M < 4M).
        val vp240 = listFrame(elixir = "13 800 155", wallCount = 240, bandProfile = 100)
        val dock240 = dockFrame(elixir = "13 800 155")
        val vp239 = listFrame(elixir = "9 800 155", wallCount = 239, bandProfile = 100)
        val dock239 = dockFrame(elixir = "9 800 155")
        val vp238 = listFrame(elixir = "5 800 155", wallCount = 238, bandProfile = 100)

        val device = FakeDevice(
            mutableListOf(
                vp240,     // initial open menu check
                vp240,     // bottom check #1 (240 visible, single viewport -> 2 unchanged hits -> bottom)
                vp240,     // bottom unchanged #2
                dock240,   // after wall #1 row tap
                vp239,     // immediate completion back to list after Elixir Upgrade button tap -> verified 240->239
                dock239,   // after wall #2 row tap
                vp238,     // verified 239->238 & Elixir 5,800,155 -> 1,800,155 above 4M reserve -> stop cleanly!
            )
        )

        val result = buildCoordinator(device, allowFinalConfirmation = true).run()

        assertEquals(AutoWallsOpPhase.COMPLETED, result.phase)
        assertEquals(2, result.completedUpgrades)
        assertEquals(8_000_000L, result.elixirSpent)
        assertEquals(0L, result.goldSpent)
        assertEquals(2, device.rowTaps.size)
        assertEquals(2, device.confirmTaps.size)
        // Must have tapped the ELIXIR Upgrade button box (centerX ~ 825), NOT Gold (~615) or Wall Ring (~1025)!
        assertTrue(device.confirmTaps.all { it.centerX in 740..910 })
    }

    @Test
    fun `unverified post-tap state is rejected honestly and never counted as upgraded`() = runBlocking {
        repository.saveConfig(AutoWallsConfig(enabled = true, upgradeMode = WallUpgradeMode.ONE_WALL))
        val vp240 = listFrame(elixir = "13 800 155", wallCount = 240, bandProfile = 100)
        val dock240 = dockFrame(elixir = "13 800 155")
        // Post-upgrade frame shows NO count drop (still 240!) and NO Elixir drop!
        val fakeUnchanged = listFrame(elixir = "13 800 155", wallCount = 240, bandProfile = 100)
        val device = FakeDevice(mutableListOf(vp240, vp240, vp240, dock240, fakeUnchanged))

        val result = buildCoordinator(device, allowFinalConfirmation = true).run()

        assertEquals(AutoWallsOpPhase.FAILED, result.phase)
        assertEquals(0, result.completedUpgrades)
        assertTrue(result.detail.contains("unverified"))
        assertEquals(WallEventStatus.FAILED, repository.history().first().status)
    }

    @Test
    fun `requestStop cancels running coordinator immediately and revokes grants`() = runBlocking {
        repository.saveConfig(AutoWallsConfig(enabled = true))
        val device = FakeDevice(mutableListOf(listFrame(wallCount = 240)))
        var hitWait = false
        val coordinator = buildCoordinator(device, allowFinalConfirmation = false)
        device.waitHook = {
            hitWait = true
            delay(5_000)
        }
        val job = async {
            coordinator.run()
        }
        while (!hitWait) delay(10)
        coordinator.requestStop("user clicked Stop Run")
        job.cancel()
        runCatching { job.await() }

        assertFalse("wall transaction must be released on stop", authority.isOwned())
        assertTrue(device.rowTaps.isEmpty())
    }
}
