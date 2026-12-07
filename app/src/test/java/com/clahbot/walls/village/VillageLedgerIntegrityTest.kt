package com.clahbot.walls.village

import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallRowState
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Ledger integrity across baselines, progress, history and event ids.
 *
 * Every scenario re-opens the repository over the same directory, because the
 * dangerous failures are the ones that only appear after a restart (an event
 * replayed from a stale in-memory set, a baseline that was not persisted, a
 * progress counter that silently moved twice).
 */
class VillageLedgerIntegrityTest {

    private lateinit var dir: File
    private lateinit var repo: VillageProfileRepository

    private val th13: String by lazy { fixture("th13-QP2YG0JRJ.json") }
    private val th17: String by lazy { fixture("th17-LGU09RPC9.json") }
    private val tag = "#QP2YG0JRJ"

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("ledgerintegrity").toFile()
        VillageProfileRepository.replaceSharedForTests(null)
        repo = VillageProfileRepository(dir)
    }

    @After
    fun tearDown() {
        VillageProfileRepository.replaceSharedForTests(null)
        dir.deleteRecursively()
    }

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("village/$name")!!
            .readBytes().toString(Charsets.UTF_8)

    private fun verifiedEvent(level: Int, eventId: String, count: Int = 1) = WallUpgradeRecord(
        fromLevel = level,
        cost = 2_000_000,
        currency = "elixir",
        atMillis = 10_000L,
        verification = "verified: count dropped",
        executed = true,
        eventId = eventId,
        count = count,
    )

    private fun manualProposal(level: Int, scanId: Long, count: Int = 1) = ManualUpgradeProposal(
        fromLevel = level,
        targetLevel = level + 1,
        count = count,
        fromExpected = 30,
        fromLive = 30 - count,
        toExpected = 295,
        toLive = 295 + count,
        villageTag = tag,
        scanId = scanId,
        sessionId = "session",
        notes = emptyList(),
    )

    private fun reopen(): VillageProfileRepository = VillageProfileRepository(dir)

    private fun storedJson(): com.google.gson.JsonObject =
        JsonParser.parseString(File(dir, VillageProfileRepository.FILE_NAME).readText()).asJsonObject

    // --- event idempotency across restarts ---------------------------------------

    @Test
    fun `manual upgrade then restart then the same event replay is a no-op`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        val proposal = manualProposal(13, scanId = 5L)
        assertTrue(repo.confirmManualReconciliation(tag, proposal, atMillis = 2_000L))

        val restarted = reopen()
        val profile = restarted.state.value.profiles.single()
        assertEquals(1, profile.progress.totalVerifiedUpgrades)

        // Same event id after restart is refused, not double-counted.
        assertFalse(restarted.confirmManualReconciliation(tag, proposal, atMillis = 3_000L))
        assertEquals(1, reopen().state.value.profiles.single().progress.totalVerifiedUpgrades)
        assertEquals(1, reopen().state.value.profiles.single().history.size)
    }

    @Test
    fun `automated verified event then restart then duplicate delivery is a no-op`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        val event = verifiedEvent(13, "auto-restart-event")
        assertTrue(repo.recordUpgrade(tag, event))

        val restarted = reopen()
        assertFalse(restarted.recordUpgrade(tag, event))
        assertEquals(1, restarted.state.value.profiles.single().progress.totalVerifiedUpgrades)
        assertEquals(1, restarted.state.value.profiles.single().history.size)
    }

    // --- baseline transitions ----------------------------------------------------

    @Test
    fun `baseline confirmation survives a restart with its audit record`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.recordUpgrade(tag, verifiedEvent(13, "baseline-audit"))

        val pending = repo.import(th13, nowMillis = 2_000L)
        assertTrue(pending is VillageProfileRepository.ImportResult.NeedsBaselineConfirmation)
        assertTrue(repo.import(th13, nowMillis = 2_000L, confirmBaselineTransition = true)
            is VillageProfileRepository.ImportResult.Success)

        // The audit record is on disk, not only in memory.
        val stored = storedJson()
        val profile = stored.getAsJsonArray("profiles").single().asJsonObject
        val baseline = profile.getAsJsonObject("baseline")
        assertNotNull(baseline)
        assertEquals(1, baseline.getAsJsonObject("previousVerifiedUpgrades").get("13").asInt)

        val restarted = reopen()
        assertEquals(0, restarted.state.value.profiles.single().progress.totalVerifiedUpgrades)
        assertEquals(1, restarted.state.value.profiles.single().history.size)
    }

    @Test
    fun `re-importing the same baseline twice does not ask again or duplicate history`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.recordUpgrade(tag, verifiedEvent(13, "twice-baseline"))
        repo.import(th13, nowMillis = 2_000L, confirmBaselineTransition = true)

        // Progress is zero now, so the same snapshot no longer needs a baseline
        // confirmation and must not duplicate anything.
        val second = repo.import(th13, nowMillis = 3_000L)
        assertTrue(second is VillageProfileRepository.ImportResult.Success)
        val profile = repo.state.value.profiles.single()
        assertEquals(0, profile.progress.totalVerifiedUpgrades)
        assertEquals(1, profile.history.size)
    }

    @Test
    fun `an older snapshot import needs confirmation and keeps history`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.recordUpgrade(tag, verifiedEvent(13, "older-baseline"))
        val older = th13.replace(Regex("\"timestamp\":\\s*\\d+"), "\"timestamp\":1")

        val result = repo.import(older, nowMillis = 2_000L)
        assertTrue(result is VillageProfileRepository.ImportResult.NeedsBaselineConfirmation)
        assertTrue((result as VillageProfileRepository.ImportResult.NeedsBaselineConfirmation)
            .detail.contains("older"))

        assertTrue(repo.import(older, nowMillis = 2_000L, confirmBaselineTransition = true)
            is VillageProfileRepository.ImportResult.Success)
        val profile = repo.state.value.profiles.single()
        assertEquals(1L, profile.village.timestamp)
        assertEquals(1, profile.history.size)
        assertEquals(0, profile.progress.totalVerifiedUpgrades)
    }

    @Test
    fun `a newer snapshot with existing progress needs confirmation`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.recordUpgrade(tag, verifiedEvent(13, "newer-baseline"))
        val current = repo.state.value.profiles.single().village.timestamp
        val newer = th13.replace(
            Regex("\"timestamp\":\\s*\\d+"),
            "\"timestamp\":${current + 60}",
        )

        val result = repo.import(newer, nowMillis = 2_000L)
        assertTrue(result is VillageProfileRepository.ImportResult.NeedsBaselineConfirmation)
        val needs = result as VillageProfileRepository.ImportResult.NeedsBaselineConfirmation
        assertEquals(mapOf(13 to 1), needs.verifiedUpgrades)
        // Nothing was written.
        assertEquals(1, repo.state.value.profiles.single().progress.totalVerifiedUpgrades)
    }

    // --- multiple manual events --------------------------------------------------

    @Test
    fun `two manual upgrades at different levels move independent counts`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        assertTrue(repo.confirmManualReconciliation(tag, manualProposal(13, scanId = 1L), atMillis = 2_000L))
        assertTrue(repo.confirmManualReconciliation(tag, manualProposal(14, scanId = 2L), atMillis = 3_000L))

        val profile = repo.state.value.profiles.single()
        assertEquals(mapOf(13 to 1, 14 to 1), profile.progress.verifiedUpgrades)
        val expected = WallInventoryMath.expectedAfterVerified(profile.village, profile.progress)
        assertEquals(297, expected.counts[13])
        assertEquals(2, expected.counts[14])
        assertEquals(1, expected.counts[15])
        assertEquals(300, expected.counts.values.sum())
        assertEquals(2, profile.history.size)
    }

    @Test
    fun `multiple upgrades of the same level accumulate exactly`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        assertTrue(repo.confirmManualReconciliation(tag, manualProposal(13, scanId = 1L), atMillis = 2_000L))
        assertTrue(repo.confirmManualReconciliation(tag, manualProposal(13, scanId = 2L), atMillis = 3_000L))

        val profile = repo.state.value.profiles.single()
        assertEquals(2, profile.progress.verifiedUpgrades[13])
        val expected = WallInventoryMath.expectedAfterVerified(profile.village, profile.progress)
        assertEquals(296, expected.counts[13])
        assertEquals(4, expected.counts[14])
        assertEquals(300, expected.counts.values.sum())
    }

    // --- reconciliation failures -------------------------------------------------

    @Test
    fun `a failed or incomplete reconciliation writes nothing`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        val village = repo.state.value.profiles.single().village
        val fresh = village.copy(timestamp = (System.currentTimeMillis() / 1_000L) - 30L)
        val rows = listOf(candidate(13, 297, 0), candidate(14, 3, 1))
        val partial = WallReconciliation.reconcile(
            village = fresh,
            progress = WallProgress(),
            scanRows = rows,
            importedAtMillis = 0L,
            nowMillis = System.currentTimeMillis(),
            scanComplete = false,
            villageTag = tag,
            scanId = 3L,
            sessionId = "s",
        )
        assertTrue(ManualReconciliation.propose(partial) is ManualReconciliation.Result.None)
        assertEquals(0, repo.state.value.profiles.single().progress.totalVerifiedUpgrades)
        assertEquals(0, repo.state.value.profiles.single().history.size)
    }

    /** Profile switch while a proposal is pending must discard the proposal. */
    @Test
    fun `switching profile discards a pending manual proposal`() = runBlocking {
        val fresh = th13.replace(
            Regex("\"timestamp\":\\s*\\d+"),
            "\"timestamp\":${System.currentTimeMillis() / 1_000L - 60L}",
        )
        repo.import(fresh, nowMillis = 1_000L)
        repo.import(th17, nowMillis = 2_000L)
        repo.setActiveTag(tag)
        val session = repo.beginLiveScanSession(nowMillis = System.currentTimeMillis())
        val report = scanReport(
            candidates = listOf(candidate(13, 297, 0), candidate(14, 3, 1)),
            at = System.currentTimeMillis(),
            tag = tag,
        )
        assertTrue(repo.publishScan(session, report) is VillageProfileRepository.ScanPublishResult.Accepted)

        assertTrue(repo.manualReconciliationProposal(tag) is ManualReconciliation.Result.Proposal)

        repo.setActiveTag("#LGU09RPC9")
        val afterSwitch = repo.manualReconciliationProposal("#LGU09RPC9")
        assertTrue(afterSwitch is ManualReconciliation.Result.None)
        assertNotNull(repo.state.value.profiles.single { it.tag == tag })
        assertEquals(0, repo.state.value.profiles.single { it.tag == tag }.progress.totalVerifiedUpgrades)
    }

    // --- invariants --------------------------------------------------------------

    @Test
    fun `expected inventory is never negative and never exceeds the imported total`() {
        val village = NormalizedVillage(
            tag = "#INVARIANT",
            timestamp = System.currentTimeMillis() / 1_000L,
            townHallLevel = 16,
            townHallWeaponLevel = null,
            walls = listOf(WallGroup(16, 30), WallGroup(17, 295)),
            sections = emptyMap(),
            summary = VillageSummary(emptyMap(), emptyMap()),
        )
        val importedTotal = village.totalWallCount
        var seed = 7
        repeat(200) {
            seed = seed * 1103515245 + 12345
            val away16 = (seed ushr 8) % 40
            val away17 = (seed ushr 16) % 400
            val progress = WallProgress(
                verifiedUpgrades = mapOf(16 to away16, 17 to away17).filterValues { it > 0 },
            )
            val expected = WallInventoryMath.expectedAfterVerified(village, progress)
            for ((level, count) in expected.counts) {
                assertTrue("level $level count $count must not be negative", count >= 0)
            }
            val remaining = WallInventoryMath.remainingBelowMax(village, progress)
            assertTrue(remaining.remaining >= 0)
            assertTrue(remaining.total <= importedTotal)
            assertEquals(importedTotal, remaining.total)
        }
    }

    // --- helpers -----------------------------------------------------------------

    @Test
    fun `reacquisition is bound to the published session and clears with the scan`() = runBlocking {
        val fresh = th13.replace(
            Regex("\"timestamp\":\\s*\\d+"),
            "\"timestamp\":${System.currentTimeMillis() / 1_000L - 60L}",
        )
        repo.import(fresh, nowMillis = 1_000L)
        repo.setActiveTag(tag)
        val session = repo.beginLiveScanSession(nowMillis = System.currentTimeMillis())
        val rows = listOf(candidate(13, 297, 0), candidate(14, 3, 1))
        assertTrue(
            repo.publishScan(
                session,
                scanReport(rows, at = System.currentTimeMillis(), tag = tag),
            ) is VillageProfileRepository.ScanPublishResult.Accepted
        )
        val plan = repo.state.value.runtime.plan!!
        val result = WallTargetReacquisition.reacquire(
            plan = plan,
            frame = ReacquisitionFrame(
                rows = rows,
                captured = true,
                scanId = 11L,
                villageTag = tag,
                gold = 9_000_000,
                elixir = 9_000_000,
                goldStale = false,
                elixirStale = false,
                freeBuilders = 1,
                buildersConfirmed = true,
                tappingEnabled = false,
            ),
        )
        assertTrue(result is ReacquisitionResult.Acquired)
        assertTrue(repo.publishReacquisition(session, result))
        val diagnostic = repo.state.value.runtime.reacquisition
        assertNotNull(diagnostic)
        assertTrue(diagnostic!!.acquired)
        assertEquals(13, diagnostic.level)
        assertEquals(297, diagnostic.rowCount)
        assertEquals(5_000_000L, diagnostic.price)
        assertEquals("gold", diagnostic.currency)
        assertFalse(diagnostic.tapped)

        // A superseded session can no longer publish re-acquisition evidence.
        val stale = repo.beginLiveScanSession(nowMillis = System.currentTimeMillis())
        assertFalse(repo.publishReacquisition(session, result))
        assertNotNull(stale)

        repo.clearPublishedScan()
        assertNull(repo.state.value.runtime.reacquisition)
    }

    private fun candidate(level: Int, count: Int, index: Int) = WallCandidate(
        id = "wall:wallx$count:L$level:C$count:P5000000:gold",
        level = level,
        price = 5_000_000,
        currency = "gold",
        listIndex = index,
        confidence = 0.9f,
        count = count,
        title = "Wall x $count",
        state = WallRowState.IDENTIFIED,
    )

    private fun scanReport(
        candidates: List<WallCandidate>,
        at: Long,
        tag: String,
    ) = com.clahbot.walls.AutoWallsScanReport(
        at = at,
        foregroundPackage = com.clahbot.walls.AutoWallsScan.GAME_PACKAGE,
        gameForeground = true,
        captured = true,
        frameWidth = 1080,
        frameHeight = 2400,
        screenState = "UPGRADE_PANEL",
        screenConfidence = 0.9f,
        candidates = candidates,
        selected = candidates.firstOrNull(),
        goldBalance = 9_000_000L,
        elixirBalance = 9_000_000L,
        scanId = 11L,
        profileTag = tag,
        bottomReached = true,
        viewports = 2,
        outcome = com.clahbot.walls.ScanOutcome.ROWS_DETECTED,
    )
}