package com.clahbot.walls.village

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
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 1500L, verification = "verified: count dropped", executed = true),
        )

        // A fresh export of the same account (walls now 297×13 + 2×14).
        val fresh = th13.replace("\"lvl\":13,\"cnt\":298", "\"lvl\":13,\"cnt\":297")
        val result = repo.import(fresh, nowMillis = 2000L)
        assertTrue(result is VillageProfileRepository.ImportResult.Success)
        val profile = (result as VillageProfileRepository.ImportResult.Success).profile

        assertEquals(listOf(WallGroup(13, 297), WallGroup(14, 2)), profile.village.walls)
        assertEquals(listOf(13, 14), profile.priorityOrder)
        assertEquals(1, profile.history.size)
        // Progress resets: the fresh export already includes completed work.
        assertTrue(profile.progress.verifiedUpgrades.isEmpty())
    }

    @Test
    fun `importing a second account auto-activates only on first import`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        assertEquals("#QP2YG0JRJ", repo.state.value.activeTag)

        repo.import(th17, nowMillis = 2000L)
        assertEquals(2, repo.state.value.profiles.size)
        // First selection stays active — never silently switch.
        assertEquals("#QP2YG0JRJ", repo.state.value.activeTag)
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
    fun `activeProfile returns null when tag names no profile`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setActiveTag("#NOPE0000")
        assertNull(repo.activeProfile())
    }

    // --- priority order ---------------------------------------------------------------

    @Test
    fun `priority order filters invalid levels and dedupes`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.setPriorityOrder("#QP2YG0JRJ", listOf(13, 0, 14, 13, -3))
        assertEquals(listOf(13, 14), repo.activeProfile()!!.priorityOrder)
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
    fun `verified record advances progress, unverified does not`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)

        repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 1500L, verification = "unverified: re-scan unchanged", executed = true),
        )
        var progress = repo.activeProfile()!!.progress
        assertTrue(progress.verifiedUpgrades.isEmpty())
        assertEquals(1, repo.activeProfile()!!.history.size)

        repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 2500L, verification = "verified: level 14 count grew", executed = true),
        )
        progress = repo.activeProfile()!!.progress
        assertEquals(1, progress.verifiedUpgrades[13])
        assertEquals(2500L, progress.lastVerifiedAtMillis)
        assertFalse(progress.uncertain)
    }

    @Test
    fun `history is newest-first and bounded`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repeat(VillageProfileRepository.MAX_HISTORY + 10) { i ->
            repo.recordUpgrade(
                "#QP2YG0JRJ",
                WallUpgradeRecord(13, cost = 1, currency = "gold", atMillis = i.toLong(), verification = "verified: t$i", executed = false),
            )
        }
        val history = repo.activeProfile()!!.history
        assertEquals(VillageProfileRepository.MAX_HISTORY, history.size)
        assertEquals("verified: t${VillageProfileRepository.MAX_HISTORY + 9}", history[0].verification)
        // Oldest kept record: the 200 newest of t0..t209 → t10 is the floor.
        assertEquals("verified: t10", history.last().verification)
    }

    @Test
    fun `progress is per-profile`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.import(th17, nowMillis = 1000L)
        repo.recordUpgrade(
            "#LGU09RPC9",
            WallUpgradeRecord(18, cost = 4_000_000, currency = "gold", atMillis = 1500L, verification = "verified: ok", executed = true),
        )
        assertTrue(repo.state.value.profiles.first { it.tag == "#QP2YG0JRJ" }.progress.verifiedUpgrades.isEmpty())
        assertEquals(1, repo.state.value.profiles.first { it.tag == "#LGU09RPC9" }.progress.verifiedUpgrades[18])
    }

    // --- uncertainty --------------------------------------------------------------------

    @Test
    fun `markProgressUncertain flips only the flag`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 2_000_000, currency = "elixir", atMillis = 1500L, verification = "verified: ok", executed = true),
        )
        repo.markProgressUncertain("#QP2YG0JRJ", true)
        val progress = repo.activeProfile()!!.progress
        assertTrue(progress.uncertain)
        assertEquals(1, progress.verifiedUpgrades[13])
        assertEquals(th13, repo.activeProfile()!!.originalJson)

        repo.markProgressUncertain("#QP2YG0JRJ", false)
        assertFalse(repo.activeProfile()!!.progress.uncertain)
    }

    // --- naming, deletion & verification --------------------------------------------------

    @Test
    fun `rename sets a display label without changing the tag identity`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.renameProfile("#qp2yg0jrj", "  Main TH13  ")

        val profile = repo.state.value.profiles.first()
        assertEquals("#QP2YG0JRJ", profile.tag)
        assertEquals("Main TH13", profile.displayName)
        assertEquals("Main TH13", profile.label)
        assertEquals("#QP2YG0JRJ", repo.state.value.activeTag)

        val reloaded = VillageProfileRepository(dir)
        assertEquals("Main TH13", reloaded.state.value.profiles.first().displayName)
    }

    @Test
    fun `blank rename falls back to the tag`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.renameProfile("#QP2YG0JRJ", "Alt")
        repo.renameProfile("#QP2YG0JRJ", "   ")

        val profile = repo.state.value.profiles.first()
        assertNull(profile.displayName)
        assertEquals("#QP2YG0JRJ", profile.label)
    }

    @Test
    fun `deleting the active profile moves selection to the first remaining profile`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.import(th17, nowMillis = 2000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.renameProfile("#LGU09RPC9", "Second")

        repo.deleteProfile("#QP2YG0JRJ")

        val state = repo.state.value
        assertEquals(1, state.profiles.size)
        assertEquals("#LGU09RPC9", state.profiles.first().tag)
        assertEquals("#LGU09RPC9", state.activeTag)
        assertEquals("Second", state.profiles.first().displayName)

        // The deletion is durable, not just in memory.
        val reloaded = VillageProfileRepository(dir)
        assertEquals(1, reloaded.state.value.profiles.size)
        assertEquals("#LGU09RPC9", reloaded.state.value.activeTag)
    }

    @Test
    fun `deleting the last profile clears the selection`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.deleteProfile("#QP2YG0JRJ")

        assertTrue(repo.state.value.profiles.isEmpty())
        assertNull(repo.state.value.activeTag)
        assertNull(repo.activeProfile())
    }

    @Test
    fun `deleting an unknown tag changes nothing`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.deleteProfile("#NOPE0000")
        assertEquals(1, repo.state.value.profiles.size)
        assertEquals("#QP2YG0JRJ", repo.state.value.activeTag)
    }

    @Test
    fun `verification is persisted per profile and survives reload`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.import(th17, nowMillis = 1000L)
        repo.setVerification(
            "#QP2YG0JRJ",
            ProfileVerification.State.VERIFIED_MANUAL,
            "confirmed by the user on this device",
            atMillis = 5000L,
        )

        val th13Profile = repo.state.value.profiles.first { it.tag == "#QP2YG0JRJ" }
        assertEquals(ProfileVerification.State.VERIFIED_MANUAL, th13Profile.verificationState)
        assertEquals("confirmed by the user on this device", th13Profile.verificationDetail)
        assertEquals(5000L, th13Profile.verifiedAtMillis)
        // Verification never leaks to another account.
        val th17Profile = repo.state.value.profiles.first { it.tag == "#LGU09RPC9" }
        assertEquals(ProfileVerification.State.NONE, th17Profile.verificationState)

        val reloaded = VillageProfileRepository(dir)
        val persisted = reloaded.state.value.profiles.first { it.tag == "#QP2YG0JRJ" }
        assertEquals(ProfileVerification.State.VERIFIED_MANUAL, persisted.verificationState)
        assertEquals(5000L, persisted.verifiedAtMillis)

        reloaded.clearVerification("#QP2YG0JRJ")
        assertEquals(
            ProfileVerification.State.NONE,
            reloaded.state.value.profiles.first { it.tag == "#QP2YG0JRJ" }.verificationState,
        )
    }

    @Test
    fun `reimport clears verification but keeps the display name`() = runBlocking {
        repo.import(th13, nowMillis = 1000L)
        repo.renameProfile("#QP2YG0JRJ", "Main")
        repo.setVerification("#QP2YG0JRJ", ProfileVerification.State.VERIFIED_MANUAL, "ok", atMillis = 5000L)

        repo.import(th13, nowMillis = 6000L)

        val profile = repo.activeProfile()!!
        assertEquals("Main", profile.displayName)
        assertEquals(ProfileVerification.State.NONE, profile.verificationState)
        assertEquals("", profile.verificationDetail)
        assertEquals(0L, profile.verifiedAtMillis)
    }

    // --- corrupt file handling ------------------------------------------------------------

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
