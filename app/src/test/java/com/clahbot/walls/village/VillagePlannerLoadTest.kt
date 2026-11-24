package com.clahbot.walls.village

import com.google.gson.Gson
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Round 4.1: the planner file must never be read or Gson-parsed on the main
 * thread.
 *
 * `DashboardScreen` builds the repository inside `remember { … }` during
 * composition, and the floating controller touches it from service code. The
 * constructor used to read `village_profiles.json` (up to 2 MB of verbatim
 * export per profile, plus 200 history records) synchronously, which is a
 * plausible cause of the "AutoClash has stopped responding" ANR when the
 * Planner was opened. Production now defers the read to Dispatchers.IO and
 * publishes `State.loading` until it lands.
 */
class VillagePlannerLoadTest {

    private lateinit var dir: File

    private val th13: String by lazy { fixture("th13-QP2YG0JRJ.json") }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("village-load").toFile()
        VillageProfileRepository.replaceSharedForTests(null)
    }

    @After
    fun tearDown() {
        VillageProfileRepository.replaceSharedForTests(null)
        dir.deleteRecursively()
    }

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("village/$name")!!
            .readBytes().toString(Charsets.UTF_8)

    private fun parsedVillage(): VillageExportParser.Result.Success {
        val parsed = VillageExportParser.parse(th13)
        assertTrue("fixture must parse", parsed is VillageExportParser.Result.Success)
        return parsed as VillageExportParser.Result.Success
    }

    /**
     * Writes a schema-2 profile file whose stored export is [exportBytes] of
     * padding, modelling a real profile whose verbatim JSON is large and whose
     * parse is expensive.
     */
    private fun writeLargeProfile(exportBytes: Int = 1_500_000): String {
        val village = parsedVillage().village
        val stored = VillageProfileRepository.StoredFile(
            schemaVersion = VillageProfileRepository.SCHEMA_VERSION,
            activeTag = village.normalized.tag,
            profiles = listOf(
                VillageProfileRepository.StoredProfile(
                    tag = village.normalized.tag,
                    importedAtMillis = 1_000L,
                    parserVersion = village.parserVersion,
                    originalJson = "x".repeat(exportBytes),
                    village = village.normalized,
                )
            ),
        )
        File(dir, VillageProfileRepository.FILE_NAME)
            .writeText(Gson().toJson(stored), Charsets.UTF_8)
        return village.normalized.tag
    }

    @Test
    fun `a deferred repository publishes loading before it reads anything`() {
        val tag = writeLargeProfile()

        val repo = VillageProfileRepository(dir, deferInitialLoad = true)

        assertTrue("the caller must not wait for the file", repo.state.value.loading)
        assertTrue(repo.state.value.profiles.isEmpty())
        assertNull(repo.lastLoadError)

        runBlocking { repo.awaitInitialLoad() }

        assertEquals(1, repo.state.value.profiles.size)
        assertEquals(tag, repo.state.value.profiles.single().tag)
        assertEquals(1_500_000, repo.state.value.profiles.single().originalJson.length)
        assertFalse("loading ends when the load lands", repo.state.value.loading)
        assertNull(repo.lastLoadError)
    }

    @Test
    fun `awaiting an already completed load is safe and idempotent`() = runBlocking {
        writeLargeProfile(50_000)
        val repo = VillageProfileRepository(dir, deferInitialLoad = true)

        repo.awaitInitialLoad()
        repo.awaitInitialLoad()

        assertEquals(1, repo.state.value.profiles.size)
        assertFalse(repo.state.value.loading)
    }

    @Test
    fun `a missing file finishes loading with no profiles, not an error`() = runBlocking {
        val repo = VillageProfileRepository(dir, deferInitialLoad = true)

        repo.awaitInitialLoad()

        assertFalse(repo.state.value.loading)
        assertTrue(repo.state.value.profiles.isEmpty())
        assertNull(repo.lastLoadError)
    }

    @Test
    fun `the synchronous constructor still loads immediately for tests and callers`() {
        writeLargeProfile(10_000)

        val repo = VillageProfileRepository(dir)

        assertFalse(repo.state.value.loading)
        assertEquals(1, repo.state.value.profiles.size)
    }

    @Test
    fun `state changes after a deferred load persist across a restart`() = runBlocking {
        val tag = writeLargeProfile(10_000)
        val repo = VillageProfileRepository(dir, deferInitialLoad = true)
        repo.awaitInitialLoad()

        val selected = repo.setActiveTag(tag)
        assertTrue(selected is VillageProfileRepository.SelectionResult.Selected)
        assertEquals(tag, repo.state.value.activeTag)

        // Reopened synchronously: the selection survives, and the profile data
        // (priority, history, original JSON) is untouched.
        val reopened = VillageProfileRepository(dir)
        assertEquals(tag, reopened.state.value.activeTag)
        assertEquals(1, reopened.state.value.profiles.size)
        assertEquals(10_000, reopened.state.value.profiles.single().originalJson.length)
    }
}
