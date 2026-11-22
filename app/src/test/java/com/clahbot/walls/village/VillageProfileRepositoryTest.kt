package com.clahbot.walls.village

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
 * Persistence and behavior tests for [VillageProfileRepository] using a real
 * temp directory (the repository only touches `java.io`, so no Robolectric).
 * The TH13/TH17 fixtures are the canonical imports.
 */
class VillageProfileRepositoryTest {

    private lateinit var dir: File
    private lateinit var repo: VillageProfileRepository

    private val th13: String by lazy { fixture("th13-QP2YG0JRJ.json") }
    private val th17: String by lazy { fixture("th17-LGU09RPC9.json") }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("villagerepo").toFile()
        VillageProfileRepository.replaceSharedForTests(null)
        repo = VillageProfileRepository(dir)
    }

    @After
    fun tearDown() {
        VillageProfileRepository.replaceSharedForTests(null)
        dir.deleteRecursively()
    }

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("village/$name")!!.readBytes().toString(Charsets.UTF_8)

    // --- import -------------------------------------------------------------------

    @Test
    fun `import persists profile with original json verbatim`() = runBlocking {
        val result = repo.import(th13, nowMillis = 1000L)
        assertTrue(result is VillageProfileRepository.ImportResult.Success)
        val profile = (result as VillageProfileRepository.ImportResult.Success).profile

        assertEquals("#QP2YG0JRJ", profile.tag)
        assertEquals(th13, profile.originalJson)
        assertEquals(13, profile.village.townHallLevel)
        assertEquals(300, profile.village.totalWallCount)
        assertEquals(VillageExportParser.PARSER_VERSION, profile.parserVersion)

        // Persisted across a fresh repository instance over the same directory.
        val reloaded = VillageProfileRepository(dir)
        assertEquals(1, reloaded.state.value.profiles.size)
        assertEquals(th13, reloaded.state.value.profiles[0].originalJson)
    }

    @Test
    fun `failed import never destroys an existing profile`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)

        val broken = """{"tag":123,"timestamp":0}"""
        val failure = repo.import(broken, nowMillis = 2000L)
        assertTrue(failure is VillageProfileRepository.ImportResult.Failure)
        assertEquals(2, (failure as VillageProfileRepository.ImportResult.Failure).errors.size)

        val state = repo.state.value
        assertEquals(1, state.profiles.size)
        assertEquals("#QP2YG0JRJ", state.profiles[0].tag)
        assertEquals(th13, state.profiles[0].originalJson)
        assertEquals(1000L, state.profiles[0].importedAtMillis)
    }

    @Test
    fun `reimport of same tag replaces inventory but keeps priority order and history`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setPriorityOrder("#qp2yg0jrj", listOf(13, 14))
        repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 1500L, verification = "verified: count dropped", executed = true, eventId = "reimport-history-event"),
        )

        // A fresh export of the same account (walls now 297×13 + 2×14).
        val fresh = th13.replace("\"lvl\":13,\"cnt\":298", "\"lvl\":13,\"cnt\":297")
        // Confirmed progress exists, so replacing the snapshot needs an
        // explicit baseline confirmation before anything is written.
        val pending = repo.import(fresh, nowMillis = 2000L)
        assertTrue(pending is VillageProfileRepository.ImportResult.NeedsBaselineConfirmation)
        val result = repo.import(fresh, nowMillis = 2000L, confirmBaselineTransition = true)
        assertTrue(result is VillageProfileRepository.ImportResult.Success)
        val profile = (result as VillageProfileRepository.ImportResult.Success).profile

        assertEquals(listOf(WallGroup(13, 297), WallGroup(14, 2)), profile.village.walls)
        assertEquals(listOf(13, 14), profile.priorityOrder)
        assertEquals(1, profile.history.size)
        // Progress resets: the fresh export already includes completed work.
        assertTrue(profile.progress.verifiedUpgrades.isEmpty())
    }

    @Test
    fun `importing a second account never changes an explicit active profile`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")
        assertEquals("#QP2YG0JRJ", repo.state.value.activeTag)

        repo.import(th17, nowMillis = 2000L)
        assertEquals(2, repo.state.value.profiles.size)
        // The explicit selection stays active — never silently switch.
        assertEquals("#QP2YG0JRJ", repo.state.value.activeTag)
    }

    @Test
    fun `an import persistence failure is reported and leaves state unchanged`() = runBlocking {
        dir.deleteRecursively()
        dir.writeText("this path is a file, not a writable profile directory")

        val result = repo.import(th13, nowMillis = 1_000L)

        assertTrue(result is VillageProfileRepository.ImportResult.Failure)
        assertTrue(
            (result as VillageProfileRepository.ImportResult.Failure)
                .errors
                .single()
                .contains("could not save"),
        )
        assertTrue(repo.state.value.profiles.isEmpty())
    }

    @Test
    fun `an import with a materially future export timestamp is rejected`() = runBlocking {
        val validationNow = 2_000_000_000_000L
        val futureSeconds = validationNow / 1_000L + 3_600L
        val json = """{"tag":"#QP2YG0JRJ","timestamp":$futureSeconds}"""

        val result = repo.import(json, validationNowMillis = validationNow)

        assertTrue(result is VillageProfileRepository.ImportResult.Failure)
        assertTrue(
            (result as VillageProfileRepository.ImportResult.Failure)
                .errors
                .single()
                .contains("future"),
        )
        assertTrue(repo.state.value.profiles.isEmpty())
    }

    @Test
    fun `profiles are keyed by normalized tag`() = runBlocking {
        repo.import(th17, nowMillis = 1000L)
        val profile = repo.state.value.profiles.first()
        assertEquals("#LGU09RPC9", profile.tag)
        assertEquals(17, profile.village.townHallLevel)
        assertEquals(325, profile.village.totalWallCount)
    }

    // --- selection ------------------------------------------------------------------

    @Test
    fun `setActiveTag normalizes and persists`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.import(th17, nowMillis = 1000L)
        repo.setActiveTag("lgU09rpc9")
        assertEquals("#LGU09RPC9", repo.state.value.activeTag)
        assertNotNull(repo.activeProfile())
        assertEquals(17, repo.activeProfile()!!.village.townHallLevel)

        val reloaded = VillageProfileRepository(dir)
        assertEquals("#LGU09RPC9", reloaded.state.value.activeTag)
    }

    @Test
    fun `setActiveTag null clears selection`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag(null)
        assertNull(repo.state.value.activeTag)
        assertNull(repo.activeProfile())
    }

    @Test
    fun `an unknown active tag is refused and the previous selection remains`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")

        val result = repo.setActiveTag("#NOPE0000")

        assertTrue(result is VillageProfileRepository.SelectionResult.Failure)
        assertEquals("#QP2YG0JRJ", repo.state.value.activeTag)
        assertNotNull(repo.activeProfile())
    }

    // --- priority order ---------------------------------------------------------------

    @Test
    fun `priority order filters invalid levels and dedupes`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.setPriorityOrder("#QP2YG0JRJ", listOf(13, 0, 14, 13, -3))
        assertEquals(listOf(13, 14), repo.activeProfile()!!.priorityOrder)
    }

    @Test
    fun `a priority persistence failure is reported`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")
        dir.deleteRecursively()
        dir.writeText("this path is a file, not a writable profile directory")

        val saved = repo.setPriorityOrder("#QP2YG0JRJ", listOf(14, 13))

        assertFalse(saved)
        assertEquals(emptyList<Int>(), repo.activeProfile()!!.priorityOrder)
    }

    @Test
    fun `priority order is per-profile`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.import(th17, nowMillis = 1000L)
        repo.setPriorityOrder("#QP2YG0JRJ", listOf(14, 13))
        assertEquals(listOf(14, 13), repo.state.value.profiles.first { it.tag == "#QP2YG0JRJ" }.priorityOrder)
        assertTrue(repo.state.value.profiles.first { it.tag == "#LGU09RPC9" }.priorityOrder.isEmpty())
    }

    // --- history & progress -------------------------------------------------------------

    @Test
    fun `only an executed verified record advances progress`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")

        // An executed but unverified attempt is history-only.
        repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 1200L, verification = "unverified: re-scan unchanged", executed = true, eventId = "unverified-event"),
        )
        // A dry-run is also history-only even when its outcome says "verified".
        repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 1500L, verification = "verified: simulated", executed = false, eventId = "dry-run-event"),
        )
        var progress = repo.activeProfile()!!.progress
        assertTrue(progress.verifiedUpgrades.isEmpty())
        assertEquals(2, repo.activeProfile()!!.history.size)

        repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 2500L, verification = "verified: level 14 count grew", executed = true, eventId = "verified-progress-event"),
        )
        progress = repo.activeProfile()!!.progress
        assertEquals(1, progress.verifiedUpgrades[13])
        assertEquals(2500L, progress.lastVerifiedAtMillis)
        assertFalse(progress.uncertain)
        assertEquals(3, repo.activeProfile()!!.history.size)
    }

    @Test
fun `a replayed verified upgrade event is a no-op in memory and after restart`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val event = WallUpgradeRecord(
            fromLevel = 13,
            cost = 2_000_000,
            currency = "elixir",
            atMillis = 1500L,
            verification = "verified: level 14 count grew",
            executed = true,
            eventId = "verified-replay-event",
        )

        assertTrue(repo.recordUpgrade("#QP2YG0JRJ", event))
        assertFalse(repo.recordUpgrade("#QP2YG0JRJ", event))

        var progress = repo.activeProfile()!!.progress
        assertEquals(1, progress.verifiedUpgrades[13])
        assertEquals(1500L, progress.lastVerifiedAtMillis)
        assertEquals(1, repo.activeProfile()!!.history.size)

        val restarted = VillageProfileRepository(dir)
        assertFalse(restarted.recordUpgrade("#QP2YG0JRJ", event))

        progress = restarted.activeProfile()!!.progress
        assertEquals(1, progress.verifiedUpgrades[13])
        assertEquals(1500L, progress.lastVerifiedAtMillis)
        assertEquals(1, restarted.activeProfile()!!.history.size)
    }

    @Test
    fun `the same event id cannot be replayed with changed evidence`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")

        assertTrue(
            repo.recordUpgrade(
                "#QP2YG0JRJ",
                WallUpgradeRecord(
                    fromLevel = 13,
                    cost = 2_000_000,
                    currency = "elixir",
                    atMillis = 1500L,
                    verification = "verified: first evidence",
                    executed = true,
                    eventId = "verified-stable-event",
                ),
            ),
        )

        assertFalse(
            repo.recordUpgrade(
                "#QP2YG0JRJ",
                WallUpgradeRecord(
                    fromLevel = 13,
                    cost = 2_000_000,
                    currency = "elixir",
                    atMillis = 1501L,
                    verification = "verified: changed evidence",
                    executed = true,
                    eventId = "verified-stable-event",
                ),
            ),
        )

        assertEquals(1, repo.activeProfile()!!.history.size)
        assertEquals("verified: first evidence", repo.activeProfile()!!.history.single().verification)
        assertEquals(1, repo.activeProfile()!!.progress.verifiedUpgrades[13])
    }

    @Test
    fun `a verified upgrade without a stable event id is refused`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")

        val saved = repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(
                fromLevel = 13,
                cost = 2_000_000,
                currency = "elixir",
                atMillis = 1500L,
                verification = "verified: no event id",
                executed = true,
                eventId = "   ",
            ),
        )

        assertFalse(saved)
        assertTrue(repo.activeProfile()!!.history.isEmpty())
        assertTrue(repo.activeProfile()!!.progress.verifiedUpgrades.isEmpty())
    }

    @Test
    fun `malformed persisted progress is marked uncertain and blocks planning`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")

        val file = File(dir, VillageProfileRepository.FILE_NAME)
        val root = JsonParser.parseString(file.readText()).asJsonObject
        val storedProfile = root.getAsJsonArray("profiles")[0].asJsonObject
        storedProfile.getAsJsonObject("progress")
            .getAsJsonObject("verifiedUpgrades")
            .addProperty("0", 1)
        file.writeText(root.toString())

        repo = VillageProfileRepository(dir)
        val profile = repo.activeProfile()!!
        assertTrue(profile.progress.uncertain)
        assertFalse(
            WallInventoryMath.expectedAfterVerified(profile.village, profile.progress)
                .historyConsistent,
        )

        val row = WallCandidate(
            id = "row-13",
            level = 13,
            price = 4_000_000,
            currency = "gold",
            listIndex = 13,
            confidence = 0.9f,
            count = 298,
            title = "Wall x 298",
            state = WallRowState.IDENTIFIED,
        )
        val plan = WallPriorityQueue.plan(
            village = profile.village,
            progress = profile.progress,
            scanRows = listOf(row),
            selection = WallSelectionConfig(),
            scanId = 77L,
        )
        assertNull(plan.head)
    }

    @Test
    fun `malformed persisted history is marked uncertain and blocks planning`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")

        val file = File(dir, VillageProfileRepository.FILE_NAME)
        val root = JsonParser.parseString(file.readText()).asJsonObject
        val storedProfile = root.getAsJsonArray("profiles")[0].asJsonObject
        val invalid = com.google.gson.JsonObject().apply {
            addProperty("fromLevel", 0)
            addProperty("cost", -1)
            addProperty("currency", "dark")
            addProperty("atMillis", -1)
            addProperty("verification", "garbled")
            addProperty("executed", true)
        }
        storedProfile.getAsJsonArray("history").add(invalid)
        file.writeText(root.toString())

        repo = VillageProfileRepository(dir)
        val profile = repo.activeProfile()!!
        assertTrue(profile.progress.uncertain)

        val historyBefore = profile.history.size
        val saved = repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(
                fromLevel = 13,
                cost = 2_000_000,
                currency = "gold",
                atMillis = 2_000L,
                verification = "verified: device",
                executed = true,
                eventId = "verified-after-structural-malformed-history",
            ),
        )
        assertFalse(saved)
        assertEquals(historyBefore, repo.activeProfile()!!.history.size)
        assertTrue(repo.activeProfile()!!.progress.verifiedUpgrades.isEmpty())

        val row = WallCandidate(
            id = "row-13",
            level = 13,
            price = 4_000_000,
            currency = "gold",
            listIndex = 13,
            confidence = 0.9f,
            count = 298,
            title = "Wall x 298",
            state = WallRowState.IDENTIFIED,
        )
        val plan = WallPriorityQueue.plan(
            village = profile.village,
            progress = profile.progress,
            scanRows = listOf(row),
            selection = WallSelectionConfig(),
            scanId = 77L,
        )
        assertNull(plan.head)
    }

    @Test
    fun `a malformed new history record is rejected without changing state`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val historyBefore = repo.activeProfile()!!.history.size

        val saved = repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(
                fromLevel = 0,
                cost = -1L,
                currency = "gold",
                atMillis = 2_000L,
                verification = "garbled",
                executed = false,
                eventId = "malformed-event",
            ),
        )

        assertFalse(saved)
        assertEquals(historyBefore, repo.activeProfile()!!.history.size)
        assertTrue(repo.activeProfile()!!.progress.verifiedUpgrades.isEmpty())
        assertFalse(repo.activeProfile()!!.progress.uncertain)
    }

    @Test
    fun `malformed persisted history is rejected before eviction can hide it`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")

        val file = File(dir, VillageProfileRepository.FILE_NAME)
        val root = JsonParser.parseString(file.readText()).asJsonObject
        val storedProfile = root.getAsJsonArray("profiles")[0].asJsonObject
        val history = storedProfile.getAsJsonArray("history")
        val valid = com.google.gson.JsonObject().apply {
            addProperty("fromLevel", 13)
            addProperty("cost", 1L)
            addProperty("currency", "gold")
            addProperty("atMillis", 2_000L)
            addProperty("verification", "verified: device")
            addProperty("executed", true)
        }
        repeat(200) { history.add(valid) }
        history.add(com.google.gson.JsonObject().apply {
            addProperty("fromLevel", 13)
            addProperty("cost", -1L)
            addProperty("currency", "gold")
            addProperty("atMillis", 1_000L)
            addProperty("verification", "verified: malformed oldest")
            addProperty("executed", true)
        })
        file.writeText(root.toString())

        repo = VillageProfileRepository(dir)
        assertTrue(repo.activeProfile()!!.progress.uncertain)
        val historyBefore = repo.activeProfile()!!.history.size

        val saved = repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(
                fromLevel = 13,
                cost = 2_000_000,
                currency = "gold",
                atMillis = 3_000L,
                verification = "verified: device",
                executed = true,
                eventId = "verified-after-eviction-boundary-malformed-history",
            ),
        )

        assertFalse(saved)
        assertEquals(historyBefore, repo.activeProfile()!!.history.size)
        assertTrue(repo.activeProfile()!!.progress.verifiedUpgrades.isEmpty())
        assertTrue(repo.activeProfile()!!.progress.uncertain)

        repo.markProgressUncertain("#QP2YG0JRJ", false)
        assertTrue(repo.activeProfile()!!.progress.uncertain)
    }

    @Test
    fun `re-import preserves malformed history only with explicit uncertainty`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")

        val file = File(dir, VillageProfileRepository.FILE_NAME)
        val root = JsonParser.parseString(file.readText()).asJsonObject
        val storedProfile = root.getAsJsonArray("profiles")[0].asJsonObject
        storedProfile.getAsJsonArray("history").add(com.google.gson.JsonObject().apply {
            addProperty("fromLevel", 0)
            addProperty("cost", -1L)
            addProperty("currency", "gold")
            addProperty("atMillis", -1L)
            addProperty("verification", "garbled")
            addProperty("executed", false)
        })
        file.writeText(root.toString())
        repo = VillageProfileRepository(dir)

        val imported = repo.import(th13, nowMillis = 2_000L)

        assertTrue(imported is VillageProfileRepository.ImportResult.Success)
        val profile = (imported as VillageProfileRepository.ImportResult.Success).profile
        assertTrue(profile.progress.uncertain)
        assertEquals(1, profile.history.size)
        assertTrue(repo.activeProfile()!!.progress.uncertain)

        repo.markProgressUncertain("#QP2YG0JRJ", false)
        assertTrue(repo.activeProfile()!!.progress.uncertain)

        val row = WallCandidate(
            id = "row-13",
            level = 13,
            price = 4_000_000,
            currency = "gold",
            listIndex = 13,
            confidence = 0.9f,
            count = 298,
            title = "Wall x 298",
            state = WallRowState.IDENTIFIED,
        )
        val plan = WallPriorityQueue.plan(
            village = profile.village,
            progress = profile.progress,
            scanRows = listOf(row),
            selection = WallSelectionConfig(),
            scanId = 77L,
        )
        assertNull(plan.head)
    }

    @Test
    fun `persisted impossible cumulative progress is uncertain and frozen`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")

        val file = File(dir, VillageProfileRepository.FILE_NAME)
        val root = JsonParser.parseString(file.readText()).asJsonObject
        val storedProfile = root.getAsJsonArray("profiles")[0].asJsonObject
        storedProfile.getAsJsonObject("progress")
            .getAsJsonObject("verifiedUpgrades")
            .addProperty("13", 299)
        file.writeText(root.toString())

        repo = VillageProfileRepository(dir)
        val profile = repo.activeProfile()!!
        assertTrue(profile.progress.uncertain)
        assertFalse(
            WallInventoryMath.expectedAfterVerified(profile.village, profile.progress)
                .historyConsistent,
        )

        repo.markProgressUncertain("#QP2YG0JRJ", false)
        assertTrue(repo.activeProfile()!!.progress.uncertain)

        val historyBefore = repo.activeProfile()!!.history.size
        val saved = repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(
                fromLevel = 13,
                cost = 2_000_000,
                currency = "gold",
                atMillis = 2_000L,
                verification = "verified: device",
                executed = true,
                eventId = "verified-after-impossible-persisted-progress",
            ),
        )
        assertFalse(saved)
        assertEquals(historyBefore, repo.activeProfile()!!.history.size)
        assertEquals(299, repo.activeProfile()!!.progress.verifiedUpgrades[13])
    }

    @Test
    fun `an impossible verified upgrade is rejected without changing history or progress`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")

        // Seed the impossible legacy state directly: the TH13 import contains
        // 298 level-13 walls, but the stored progress already claims 298
        // upgrades away from that level. The next verified upgrade is the
        // 299th and cannot exist.
        val file = File(dir, VillageProfileRepository.FILE_NAME)
        val root = JsonParser.parseString(file.readText()).asJsonObject
        val storedProfile = root.getAsJsonArray("profiles")[0].asJsonObject
        storedProfile.getAsJsonObject("progress")
            .getAsJsonObject("verifiedUpgrades")
            .addProperty("13", 298)
        file.writeText(root.toString())
        repo = VillageProfileRepository(dir)
        val historyBefore = repo.activeProfile()!!.history.size

        val saved = repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 1500L, verification = "verified: impossible", executed = true, eventId = "impossible-event"),
        )

        assertFalse(saved)
        assertEquals(historyBefore, repo.activeProfile()!!.history.size)
        assertEquals(298, repo.activeProfile()!!.progress.verifiedUpgrades[13])
    }

    @Test
    fun `history is newest-first and bounded`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repeat(VillageProfileRepository.MAX_HISTORY + 10) { i ->
            repo.recordUpgrade(
                "#QP2YG0JRJ",
                WallUpgradeRecord(13, cost = 1, currency = "gold", atMillis = i.toLong(), verification = "verified: t$i", executed = false, eventId = "bounded-event-$i"),
            )
        }
        val history = repo.activeProfile()!!.history
        assertEquals(VillageProfileRepository.MAX_HISTORY, history.size)
        assertEquals("verified: t${VillageProfileRepository.MAX_HISTORY + 9}", history[0].verification)
        // Oldest kept record: the 200 newest of t0..t209 → t10 is the floor.
        assertEquals("verified: t10", history.last().verification)
    }

    @Test
    fun `padded event ids are normalized before replay detection`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val saved = repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 1500L, verification = "verified: padded", executed = true, eventId = "  padded-event  "),
        )
        assertTrue(saved)

        // The trimmed value is the canonical identity; a replay with the
        // trimmed form must be refused as the same event.
        val replay = repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 1500L, verification = "verified: padded", executed = true, eventId = "padded-event"),
        )
        assertFalse(replay)
        assertEquals(1, repo.activeProfile()!!.history.size)
        assertEquals(1, repo.activeProfile()!!.progress.verifiedUpgrades[13])
    }

    @Test
    fun `a replayed event id that was evicted from history is still refused`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repeat(VillageProfileRepository.MAX_HISTORY + 10) { i ->
            assertTrue(
                repo.recordUpgrade(
                    "#QP2YG0JRJ",
                    WallUpgradeRecord(13, cost = 1, currency = "gold", atMillis = i.toLong(), verification = "unverified: t$i", executed = false, eventId = "evicted-boundary-event-$i"),
                ),
            )
        }
        // The oldest accepted event id is now outside the bounded history window.
        val resurrected = repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 1, currency = "gold", atMillis = 0, verification = "verified: resurrected", executed = true, eventId = "evicted-boundary-event-0"),
        )
        assertFalse(resurrected)
        assertEquals(0, repo.activeProfile()!!.progress.verifiedUpgrades[13] ?: 0)
        assertEquals(VillageProfileRepository.MAX_HISTORY, repo.activeProfile()!!.history.size)
    }

    @Test
    fun `progress is per-profile`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.import(th17, nowMillis = 1000L)
        repo.recordUpgrade(
            "#LGU09RPC9",
            WallUpgradeRecord(18, cost = 4_000_000, currency = "gold", atMillis = 1500L, verification = "verified: ok", executed = true, eventId = "th17-per-profile-event"),
        )
        assertTrue(repo.state.value.profiles.first { it.tag == "#QP2YG0JRJ" }.progress.verifiedUpgrades.isEmpty())
        assertEquals(1, repo.state.value.profiles.first { it.tag == "#LGU09RPC9" }.progress.verifiedUpgrades[18])
    }

    // --- uncertainty --------------------------------------------------------------------

    @Test
    fun `markProgressUncertain flips only the flag`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 1500L, verification = "verified: ok", executed = true, eventId = "uncertainty-flip-event"),
        )
        repo.markProgressUncertain("#QP2YG0JRJ", true)
        val progress = repo.activeProfile()!!.progress
        assertTrue(progress.uncertain)
        assertEquals(1, progress.verifiedUpgrades[13])
        assertEquals(th13, repo.activeProfile()!!.originalJson)

        repo.markProgressUncertain("#QP2YG0JRJ", false)
        assertFalse(repo.activeProfile()!!.progress.uncertain)
    }

    // --- corrupt file handling ------------------------------------------------------------

    @Test
    fun `a legacy profile is canonicalized and missing warnings load safely`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        val file = File(dir, VillageProfileRepository.FILE_NAME)
        val root = JsonParser.parseString(file.readText()).asJsonObject
        val storedProfile = root.getAsJsonArray("profiles")[0].asJsonObject
        storedProfile.addProperty("tag", "#qp2yg0jrj")
        storedProfile.getAsJsonObject("village").addProperty("tag", "#qp2yg0jrj")
        storedProfile.remove("warnings")
        root.addProperty("activeTag", "#qp2yg0jrj")
        file.writeText(root.toString())

        val fresh = VillageProfileRepository(dir)

        val profile = fresh.state.value.profiles.single()
        assertEquals("#QP2YG0JRJ", profile.tag)
        assertEquals("#QP2YG0JRJ", profile.village.tag)
        assertTrue(profile.warnings.isEmpty())
        assertEquals(th13, profile.originalJson)
        assertEquals("#QP2YG0JRJ", fresh.state.value.activeTag)
    }

    @Test
    fun `corrupt file is quarantined and repository starts clean`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        val file = File(dir, VillageProfileRepository.FILE_NAME)
        file.writeText("{ not valid json")

        val fresh = VillageProfileRepository(dir)
        assertEquals(0, fresh.state.value.profiles.size)
        assertTrue(dir.listFiles()!!.any { it.name.startsWith("village_profiles.json.corrupt-") })
    }

    @Test
    fun `newer schema version is quarantined, not overwritten`() = runBlocking {
        val file = File(dir, VillageProfileRepository.FILE_NAME)
        file.writeText("""{"schemaVersion":99,"profiles":[],"activeTag":null}""")
        val fresh = VillageProfileRepository(dir)
        assertEquals(0, fresh.state.value.profiles.size)
        // The newer file survived (renamed), it was not silently replaced.
        assertTrue(dir.listFiles()!!.any { it.name.startsWith("village_profiles.json.corrupt-") })
    }

    @Test
    fun `older schema version loads with defaults`() = runBlocking {
        val file = File(dir, VillageProfileRepository.FILE_NAME)
        file.writeText("""{"schemaVersion":0,"profiles":[],"activeTag":null}""")
        val fresh = VillageProfileRepository(dir)
        assertEquals(0, fresh.state.value.profiles.size)
        assertFalse(dir.listFiles()!!.any { it.name.startsWith("village_profiles.json.corrupt-") })
    }
}
