package com.clahbot.walls.village

import com.clahbot.walls.WallAffordability
import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallRowState
import com.clahbot.walls.WallSelectionConfig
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
 * The three inventory states (immutable imported JSON, derived expected
 * inventory, live detected inventory) and the ledger that separates them.
 *
 * The regression example is the supplied TH16 recording: 30 pieces at level 16
 * and 295 at level 17 (325 total, maximum level 17, 30 remaining). One
 * confirmed 16→17 upgrade must leave the imported JSON untouched, move the
 * expected counts to 29/296, keep the total at 325 and lower "remaining" to 29.
 */
class VillageInventorySynchronizationTest {

    private lateinit var dir: File
    private lateinit var repo: VillageProfileRepository

    private val th13: String by lazy { fixture("th13-QP2YG0JRJ.json") }
    private val th17: String by lazy { fixture("th17-LGU09RPC9.json") }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("villageinventory").toFile()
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

    /** The supplied TH16 regression village, built without any device data. */
    private fun th16(): NormalizedVillage = NormalizedVillage(
        tag = "#TH16RECORD",
        timestamp = (System.currentTimeMillis() / 1_000L) - 60L,
        townHallLevel = 16,
        townHallWeaponLevel = null,
        walls = listOf(WallGroup(16, 30), WallGroup(17, 295)),
        sections = emptyMap(),
        summary = VillageSummary(sectionCounts = emptyMap(), sectionIds = emptyMap()),
    )

    private fun verifiedEvent(
        level: Int,
        eventId: String,
        source: UpgradeSource = UpgradeSource.AUTOMATED,
        count: Int = 1,
        executed: Boolean = true,
        verdict: String = "verified: count dropped",
    ) = WallUpgradeRecord(
        fromLevel = level,
        cost = 5_000_000,
        currency = "elixir",
        atMillis = 10_000L,
        verification = verdict,
        executed = executed,
        eventId = eventId,
        source = source,
        count = count,
    )

    private fun row(
        level: Int,
        count: Int,
        price: Long = 5_000_000,
        currency: String = "elixir",
        index: Int = 0,
        state: WallRowState = WallRowState.IDENTIFIED,
    ) = WallCandidate(
        id = "wall:x$count:L$level:C$count:P$price:$currency",
        level = level,
        price = price,
        currency = currency,
        listIndex = index,
        confidence = 0.9f,
        count = count,
        title = "Wall x $count",
        state = state,
    )

    // --- Stage 2: the regression example -----------------------------------------

    @Test
    fun `one confirmed 16 to 17 upgrade moves expected counts and leaves the source untouched`() {
        val village = th16()
        val before = WallInventoryMath.remainingBelowMax(village, WallProgress())
        assertEquals(325, before.total)
        assertEquals(30, before.remaining)
        assertEquals(17, before.maxWallLevel)

        val after = WallInventoryMath.expectedAfterVerified(
            village,
            WallProgress(verifiedUpgrades = mapOf(16 to 1), lastVerifiedAtMillis = 10_000L),
        )
        assertEquals(29, after.counts[16])
        assertEquals(296, after.counts[17])
        assertEquals(325, after.counts.values.sum())

        val remaining = WallInventoryMath.remainingBelowMax(
            village,
            WallProgress(verifiedUpgrades = mapOf(16 to 1)),
        )
        assertEquals(29, remaining.remaining)
        assertEquals(296, remaining.atMaxLevel)
        // The source snapshot still says 30 / 295.
        assertEquals(listOf(WallGroup(16, 30), WallGroup(17, 295)), village.walls)
        assertEquals(325, village.totalWallCount)
    }

    @Test
    fun `verified progress survives a restart and still derives 29 and 296`() = runBlocking {
        assertTrue(repo.import(th13, nowMillis = 1_000L) is VillageProfileRepository.ImportResult.Success)
        assertTrue(repo.recordUpgrade("#QP2YG0JRJ", verifiedEvent(13, "restart-event")))

        val reopened = VillageProfileRepository(dir)
        val profile = reopened.state.value.profiles.single { it.tag == "#QP2YG0JRJ" }
        assertEquals(1, profile.progress.totalVerifiedUpgrades)
        val expected = WallInventoryMath.expectedAfterVerified(profile.village, profile.progress)
        assertEquals(297, expected.counts[13])
        assertEquals(3, expected.counts[14])
        assertEquals(1, profile.history.single().count)
    }

    @Test
    fun `duplicate event delivery advances the ledger exactly once`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        val event = verifiedEvent(13, "duplicate-event")
        assertTrue(repo.recordUpgrade("#QP2YG0JRJ", event))
        assertFalse(repo.recordUpgrade("#QP2YG0JRJ", event))

        val profile = repo.state.value.profiles.single()
        assertEquals(1, profile.progress.totalVerifiedUpgrades)
        assertEquals(1, profile.history.size)
    }

    @Test
    fun `a failed upgrade attempt is history only and never moves inventory`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        val failed = verifiedEvent(
            13,
            "failed-attempt",
            executed = true,
            verdict = "unverified: wall count unchanged at level 13",
        )
        assertTrue(repo.recordUpgrade("#QP2YG0JRJ", failed))

        val profile = repo.state.value.profiles.single()
        assertEquals(0, profile.progress.totalVerifiedUpgrades)
        assertEquals(1, profile.history.size)
        assertEquals(298, WallInventoryMath.expectedAfterVerified(profile.village, profile.progress).counts[13])
    }

    @Test
    fun `automated callers cannot write a manual event`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        val manual = verifiedEvent(13, "manual-through-automated", source = UpgradeSource.MANUAL)
        assertFalse(repo.recordUpgrade("#QP2YG0JRJ", manual))
        assertEquals(0, repo.state.value.profiles.single().progress.totalVerifiedUpgrades)
    }

    // --- Stage 2: manual reconciliation ------------------------------------------

    private fun reconciliation(
        village: NormalizedVillage = th16(),
        progress: WallProgress = WallProgress(),
        rows: List<WallCandidate>,
        scanComplete: Boolean = true,
        scanId: Long = 42L,
    ): VillageReconciliation = WallReconciliation.reconcile(
        village = village,
        progress = progress,
        scanRows = rows,
        importedAtMillis = 0L,
        nowMillis = System.currentTimeMillis(),
        scanComplete = scanComplete,
        villageTag = village.tag,
        scanId = scanId,
        sessionId = "session-1",
    )

    @Test
    fun `a clean unrecorded manual upgrade produces a reviewable proposal`() {
        val live = listOf(row(16, 29, index = 0), row(17, 296, index = 1))
        val result = ManualReconciliation.propose(reconciliation(rows = live))

        assertTrue(result is ManualReconciliation.Result.Proposal)
        val proposal = (result as ManualReconciliation.Result.Proposal).proposal
        assertEquals(16, proposal.fromLevel)
        assertEquals(17, proposal.targetLevel)
        assertEquals(1, proposal.count)
        assertEquals(29, proposal.fromLive)
        assertEquals(30, proposal.fromExpected)
        assertTrue(proposal.eventId.contains("manual:#TH16RECORD:42"))
    }

    @Test
    fun `an ambiguous difference never produces a proposal`() {
        // Two pieces left level 16 but only one arrived at 17.
        val live = listOf(row(16, 28, index = 0), row(17, 296, index = 1))
        val result = ManualReconciliation.propose(reconciliation(rows = live))

        assertTrue(result is ManualReconciliation.Result.Ambiguous)
    }

    @Test
    fun `an incomplete scan never proposes a manual upgrade`() {
        val live = listOf(row(16, 29, index = 0), row(17, 296, index = 1))
        val result = ManualReconciliation.propose(
            reconciliation(rows = live, scanComplete = false)
        )

        assertTrue(result is ManualReconciliation.Result.None)
        assertTrue((result as ManualReconciliation.Result.None).reason.contains("did not cover"))
    }

    @Test
    fun `a confirmed manual event is stored separately and is idempotent`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        val storedVillage = repo.state.value.profiles.single().village
        // The fixture's own export timestamp is older than the stale threshold;
        // use a fresh copy so this test is about the manual event, not staleness.
        val village = storedVillage.copy(timestamp = (System.currentTimeMillis() / 1_000L) - 60L)
        val reconciliation = WallReconciliation.reconcile(
            village = village,
            progress = WallProgress(),
            scanRows = listOf(row(13, 297, currency = "gold", index = 0), row(14, 3, currency = "gold", index = 1)),
            importedAtMillis = 0L,
            nowMillis = System.currentTimeMillis(),
            scanComplete = true,
            villageTag = village.tag,
            scanId = 7L,
            sessionId = "s",
        )
        val proposal = (ManualReconciliation.propose(reconciliation) as ManualReconciliation.Result.Proposal).proposal
        assertEquals(1, proposal.count)

        assertTrue(repo.confirmManualReconciliation("#QP2YG0JRJ", proposal, atMillis = 20_000L))
        assertFalse(repo.confirmManualReconciliation("#QP2YG0JRJ", proposal, atMillis = 21_000L))

        val profile = repo.state.value.profiles.single()
        assertEquals(1, profile.progress.totalVerifiedUpgrades)
        assertEquals(UpgradeSource.MANUAL, profile.history.single().source)
        assertEquals(297, WallInventoryMath.expectedAfterVerified(village, profile.progress).counts[13])
        assertEquals(village.tag, profile.village.tag)
        assertEquals(th13, profile.originalJson)
    }

    // --- Stage 2/3: baseline transition on re-import -------------------------------

    @Test
    fun `re-import with confirmed progress requires an auditable baseline transition`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.recordUpgrade("#QP2YG0JRJ", verifiedEvent(13, "baseline-event"))

        val first = repo.import(th13, nowMillis = 2_000L)
        assertTrue(first is VillageProfileRepository.ImportResult.NeedsBaselineConfirmation)
        val needs = first as VillageProfileRepository.ImportResult.NeedsBaselineConfirmation
        assertEquals(mapOf(13 to 1), needs.verifiedUpgrades)
        // Nothing changed yet.
        assertEquals(1, repo.state.value.profiles.single().progress.totalVerifiedUpgrades)

        val confirmed = repo.import(th13, nowMillis = 3_000L, confirmBaselineTransition = true)
        assertTrue(confirmed is VillageProfileRepository.ImportResult.Success)
        val profile = repo.state.value.profiles.single()
        assertEquals(0, profile.progress.totalVerifiedUpgrades)
        assertEquals(1, profile.history.size)
        assertTrue(profile.originalJson.isNotBlank())
    }

    @Test
    fun `an older snapshot also requires confirmation and records the baseline`() = runBlocking {
        repo.import(th13, nowMillis = 5_000L)
        val older = th13.replace(Regex("\"timestamp\":\\s*\\d+"), "\"timestamp\":1")

        val result = repo.import(older, nowMillis = 6_000L)
        assertTrue(result is VillageProfileRepository.ImportResult.NeedsBaselineConfirmation)
        assertTrue(
            (result as VillageProfileRepository.ImportResult.NeedsBaselineConfirmation)
                .detail.contains("older")
        )
        assertTrue(repo.import(older, nowMillis = 7_000L, confirmBaselineTransition = true)
            is VillageProfileRepository.ImportResult.Success)
        assertEquals(1L, repo.state.value.profiles.single().village.timestamp)
    }

    @Test
    fun `switching profiles never mixes their inventories or reports`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.import(th17, nowMillis = 2_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.recordUpgrade("#QP2YG0JRJ", verifiedEvent(13, "switch-event"))

        val th13Profile = repo.state.value.profiles.single { it.tag == "#QP2YG0JRJ" }
        val th17Profile = repo.state.value.profiles.single { it.tag == "#LGU09RPC9" }
        assertEquals(1, th13Profile.progress.totalVerifiedUpgrades)
        assertEquals(0, th17Profile.progress.totalVerifiedUpgrades)

        val selected = repo.setActiveTag("#LGU09RPC9")
        assertTrue(selected is VillageProfileRepository.SelectionResult.Selected)
        assertNull(repo.state.value.runtime.scanEvidence)
        assertEquals("#LGU09RPC9", repo.state.value.activeTag)
    }

    // --- Stage 3: current-inventory snapshot export --------------------------------

    // --- Stage 5: resource classification -----------------------------------------

    @Test
    fun `an unknown resource is never queued, affordable or free`() {
        val plan = WallPriorityQueue.plan(
            village = th16(),
            progress = WallProgress(),
            scanRows = listOf(
                row(16, 30, currency = "unknown", index = 0),
                row(17, 295, currency = "unknown", index = 1),
            ),
            scanId = 5L,
        )
        assertNull(plan.head)
        assertTrue(plan.items.all { !it.eligible })
        assertTrue(plan.items.any { item -> item.reasons.any { it.contains("currency") } })

        val unreadable = WallAffordability.evaluate(row(16, 30, currency = "elixir"), gold = null, elixir = null)
        assertNull(unreadable.affordable)
        assertTrue(unreadable.reason.contains("not assumed free") || unreadable.reason.contains("unreadable"))
    }

    @Test
    fun `an elixir-priced wall is affordable only from a readable elixir balance`() {
        val elixirRow = row(16, 30, price = 5_000_000, currency = "elixir")

        val fromGoldOnly = WallAffordability.evaluate(elixirRow, gold = 9_000_000, elixir = null)
        assertNull(fromGoldOnly.affordable)

        val fromElixir = WallAffordability.evaluate(elixirRow, gold = null, elixir = 5_500_000)
        assertEquals(true, fromElixir.affordable)
    }

    @Test
    fun `the generated current-inventory snapshot is derived and never replaces the source`() =
        runBlocking {
            repo.import(th13, nowMillis = 1_000L)
            repo.recordUpgrade("#QP2YG0JRJ", verifiedEvent(13, "snapshot-event"))

            val json = repo.currentInventorySnapshot("#QP2YG0JRJ", atMillis = 30_000L)
            assertNotNull(json)
            val parsed = JsonParser.parseString(json).asJsonObject
            assertEquals(VillageInventorySnapshot.SCHEMA, parsed["schema"].asString)
            assertEquals(297, parsed["expected"].asJsonObject["levels"].asJsonArray
                .first { it.asJsonObject["level"].asInt == 13 }
                .asJsonObject["pieces"].asInt)
            assertEquals(300, parsed["expected"].asJsonObject["total"].asInt)
            assertEquals(1, parsed["ledger"].asJsonObject["verifiedTotal"].asInt)
            // The stored source is still the verbatim import.
            assertEquals(th13, repo.state.value.profiles.single().originalJson)
            assertEquals(th13, repo.exportProfile("#QP2YG0JRJ"))
        }
}