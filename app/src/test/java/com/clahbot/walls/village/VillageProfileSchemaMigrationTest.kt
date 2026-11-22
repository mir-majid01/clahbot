package com.clahbot.walls.village

import com.google.gson.JsonArray
import com.google.gson.JsonObject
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
 * Cross-lineage persistence tests for [VillageProfileRepository].
 *
 * Two schema-v1 writers ran in parallel: one stored per-profile verification
 * (`verificationState` / `verificationDetail` / `verifiedAtMillis`), the other
 * stored `warnings` plus `consumedEventIds`. Both declared version 1, so every
 * v1 file must be readable, migrated to version 2 without losing either field
 * set, and written back with a preserved copy of the original bytes.
 */
class VillageProfileSchemaMigrationTest {

    private lateinit var dir: File

    private val th13: String by lazy { fixture("th13-QP2YG0JRJ.json") }
    private val tag = "#QP2YG0JRJ"

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("villagemigrate").toFile()
        VillageProfileRepository.replaceSharedForTests(null)
    }

    @After
    fun tearDown() {
        VillageProfileRepository.replaceSharedForTests(null)
        dir.deleteRecursively()
    }

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("village/$name")!!.readBytes()
            .toString(Charsets.UTF_8)

    private fun profileFile(dir: File): File = File(dir, VillageProfileRepository.FILE_NAME)

    private fun json(file: File): JsonObject =
        JsonParser.parseString(file.readText()).asJsonObject

    /** Produces a real persisted file with one verified profile. */
    private suspend fun seededFile(): File {
        val seeded = VillageProfileRepository(dir)
        assertTrue(seeded.import(th13, nowMillis = 1_000L) is VillageProfileRepository.ImportResult.Success)
        assertTrue(seeded.setActiveTag(tag) is VillageProfileRepository.SelectionResult.Selected)
        seeded.applyPlayerTagRead(PlayerTagRead(rawText = tag, tagShaped = true))
        val file = profileFile(dir)
        assertTrue(file.exists())
        return file
    }

    private fun copyInto(target: File, source: File) {
        target.mkdirs()
        profileFile(target).writeText(source.readText())
    }

    // --- scanner lineage: verification fields only ------------------------------------

    @Test
    fun `v1 file from the verification lineage keeps its record and migrates to v2`() = runBlocking {
        val seeded = seededFile()
        val record = json(seeded)

        // Re-create the scanner lineage: no warnings, no consumedEventIds,
        // schemaVersion 1, verification fields present.
        val scannerShaped = JsonObject()
        scannerShaped.addProperty("schemaVersion", 1)
        scannerShaped.add("profiles", record.getAsJsonArray("profiles").also { profiles ->
            profiles.forEach { element ->
                val profile = element.asJsonObject
                profile.remove("warnings")
                assertNotNull(profile.get("verificationState"))
            }
        })
        scannerShaped.addProperty("activeTag", tag)

        val migratedDir = Files.createTempDirectory("village-scanner-v1").toFile()
        try {
            migratedDir.mkdirs()
            profileFile(migratedDir).writeText(scannerShaped.toString())

            val repo = VillageProfileRepository(migratedDir)
            val state = repo.state.value

            assertEquals(1, state.profiles.size)
            val profile = state.profiles.single()
            assertEquals(tag, profile.tag)
            assertEquals(th13, profile.originalJson)
            // The persisted verification record survives the migration.
            assertEquals(ProfileVerification.State.VERIFIED_OCR, profile.verificationState)
            assertTrue(profile.verificationDetail.isNotBlank())
            assertTrue(profile.verifiedAtMillis > 0L)
            // And the session label is restored on construction.
            assertEquals(ProfileVerification.State.VERIFIED_OCR, state.verification.state)
            assertEquals(tag, state.verification.activeTag)

            // The pre-migration bytes were preserved once.
            val backup = File(migratedDir, "${VillageProfileRepository.FILE_NAME}.${VillageProfileRepository.BACKUP_SUFFIX}")
            assertTrue(backup.exists())
            assertEquals(1, JsonParser.parseString(backup.readText()).asJsonObject.get("schemaVersion").asInt)

            // The live file is version 2 and still carries the verification record.
            val rewritten = json(profileFile(migratedDir))
            assertEquals(VillageProfileRepository.SCHEMA_VERSION, rewritten.get("schemaVersion").asInt)
            val stored = rewritten.getAsJsonArray("profiles").single().asJsonObject
            assertEquals("VERIFIED_OCR", stored.get("verificationState").asString)
            assertEquals(profile.verifiedAtMillis, stored.get("verifiedAtMillis").asLong)
        } finally {
            migratedDir.deleteRecursively()
        }
    }

    // --- planner lineage: warnings + consumed event ids only ---------------------------

    @Test
    fun `v1 file from the planner lineage keeps warnings and consumed event ids`() = runBlocking {
        val seeded = seededFile()
        val record = json(seeded)

        val plannerShaped = JsonObject()
        plannerShaped.addProperty("schemaVersion", 1)
        plannerShaped.add("profiles", record.getAsJsonArray("profiles").also { profiles ->
            profiles.forEach { element ->
                val profile = element.asJsonObject
                profile.remove("verificationState")
                profile.remove("verificationDetail")
                profile.remove("verifiedAtMillis")
                profile.add("warnings", JsonArray())
            }
        })
        plannerShaped.addProperty("activeTag", tag)
        plannerShaped.add("consumedEventIds", JsonArray().apply { add("event-from-planner-lineage") })

        val migratedDir = Files.createTempDirectory("village-planner-v1").toFile()
        try {
            migratedDir.mkdirs()
            profileFile(migratedDir).writeText(plannerShaped.toString())

            val repo = VillageProfileRepository(migratedDir)
            val profile = repo.state.value.profiles.single()
            assertEquals(tag, profile.tag)
            assertEquals(emptyList<String>(), profile.warnings)
            // No verification was ever stored on this lineage.
            assertEquals(ProfileVerification.State.NONE, profile.verificationState)
            assertEquals(ProfileVerification.State.NONE, repo.state.value.verification.state)

            val rewritten = json(profileFile(migratedDir))
            assertEquals(VillageProfileRepository.SCHEMA_VERSION, rewritten.get("schemaVersion").asInt)
            val ids = rewritten.getAsJsonArray("consumedEventIds").map { it.asString }
            assertTrue(ids.contains("event-from-planner-lineage"))
        } finally {
            migratedDir.deleteRecursively()
        }
    }

    // --- round trip across restarts ---------------------------------------------------

    @Test
    fun `verification survives a restart and a fresh import clears it`() = runBlocking {
        seededFile()

        val reopened = VillageProfileRepository(dir)
        val restored = reopened.state.value
        assertEquals(ProfileVerification.State.VERIFIED_OCR, restored.verification.state)
        assertTrue(restored.verification.authorizesSession)
        assertEquals(
            ProfileVerification.State.VERIFIED_OCR,
            restored.profiles.single().verificationState,
        )

        // A re-import is a fresh snapshot and must not inherit an old verdict.
        assertTrue(reopened.import(th13, nowMillis = 5_000L) is VillageProfileRepository.ImportResult.Success)
        val afterImport = VillageProfileRepository(dir).state.value.profiles.single()
        assertEquals(ProfileVerification.State.NONE, afterImport.verificationState)
        assertEquals(0L, afterImport.verifiedAtMillis)
    }

    @Test
    fun `unknown persisted verification name degrades to none instead of failing the load`() = runBlocking {
        val seeded = seededFile()
        val record = json(seeded)
        record.getAsJsonArray("profiles").forEach { element ->
            element.asJsonObject.addProperty("verificationState", "SOMETHING_NEWER")
        }
        val brokenDir = Files.createTempDirectory("village-unknown-state").toFile()
        try {
            brokenDir.mkdirs()
            profileFile(brokenDir).writeText(record.toString())

            val repo = VillageProfileRepository(brokenDir)
            val profile = repo.state.value.profiles.single()
            assertEquals(tag, profile.tag)
            assertEquals(ProfileVerification.State.NONE, profile.verificationState)
            assertEquals(ProfileVerification.State.NONE, repo.state.value.verification.state)
        } finally {
            brokenDir.deleteRecursively()
        }
    }

    @Test
    fun `a newer schema version is quarantined and never overwritten`() = runBlocking {
        val seeded = seededFile()
        val record = json(seeded)
        record.addProperty("schemaVersion", VillageProfileRepository.SCHEMA_VERSION + 1)
        val newerDir = Files.createTempDirectory("village-newer").toFile()
        try {
            newerDir.mkdirs()
            val file = profileFile(newerDir)
            file.writeText(record.toString())

            val repo = VillageProfileRepository(newerDir)
            assertEquals(0, repo.state.value.profiles.size)
            // The original bytes are moved aside, never deleted or rewritten.
            assertFalse(file.exists())
            val quarantined = newerDir.listFiles().orEmpty()
                .filter { it.name.startsWith("${VillageProfileRepository.FILE_NAME}.corrupt-") }
            assertEquals(1, quarantined.size)
            assertEquals(
                VillageProfileRepository.SCHEMA_VERSION + 1,
                JsonParser.parseString(quarantined.single().readText()).asJsonObject.get("schemaVersion").asInt,
            )
        } finally {
            newerDir.deleteRecursively()
        }
    }

    @Test
    fun `migration keeps display name, priority order and history`() = runBlocking {
        val seeded = VillageProfileRepository(dir)
        seeded.import(th13, nowMillis = 1_000L)
        seeded.setActiveTag(tag)
        seeded.renameProfile(tag, "Main account")
        seeded.setPriorityOrder(tag, listOf(13, 12))
        assertEquals(
            true,
            seeded.recordUpgrade(
                tag,
                WallUpgradeRecord(
                    fromLevel = 13,
                    cost = 4_000_000,
                    currency = "gold",
                    atMillis = 2_000L,
                    verification = "verified: count dropped",
                    executed = true,
                    eventId = "migration-round-trip-event",
                ),
            ),
        )

        // Assess this as a scanner-lineage v1 file (no warnings/consumed ids).
        val record = json(profileFile(dir))
        record.addProperty("schemaVersion", 1)
        record.remove("consumedEventIds")
        record.getAsJsonArray("profiles").forEach { it.asJsonObject.remove("warnings") }

        val migratedDir = Files.createTempDirectory("village-settings-v1").toFile()
        try {
            migratedDir.mkdirs()
            profileFile(migratedDir).writeText(record.toString())

            val repo = VillageProfileRepository(migratedDir)
            val profile = repo.state.value.profiles.single()
            assertEquals("Main account", profile.displayName)
            // Level 12 is not present in this snapshot, so the repository
            // filters it out; the level that exists survives the migration.
            assertEquals(listOf(13), profile.priorityOrder)
            assertEquals(1, profile.history.size)
            assertEquals("migration-round-trip-event", profile.history.single().eventId)
            assertEquals(1, profile.progress.verifiedUpgrades[13])
            assertEquals(tag, repo.state.value.activeTag)
        } finally {
            migratedDir.deleteRecursively()
        }
    }

    /** A v1 copy of a real persisted file, as the scanner lineage would have written it. */
    private suspend fun v1Text(): String {
        val record = json(seededFile())
        record.addProperty("schemaVersion", 1)
        return record.toString()
    }

    @Test
    fun `an interrupted migration keeps the v1 original and its backup, then retries`() = runBlocking {
        val originalText = v1Text()
        val target = Files.createTempDirectory("village-interrupted").toFile()
        try {
            target.mkdirs()
            val live = profileFile(target)
            live.writeText(originalText)
            // Failure injection: the temp file the atomic write needs cannot be
            // created, so the migration write fails exactly as it would on a
            // full or read-only filesystem.
            val blocker = File(target, "${VillageProfileRepository.FILE_NAME}.tmp")
            assertTrue(blocker.mkdirs())

            val repo = VillageProfileRepository(target)
            // This launch still reads the data...
            assertEquals(tag, repo.state.value.profiles.single().tag)
            // ...and neither the original nor the backup was truncated.
            assertEquals(originalText, live.readText())
            val backup = File(target, "${VillageProfileRepository.FILE_NAME}.${VillageProfileRepository.BACKUP_SUFFIX}")
            assertEquals(originalText, backup.readText())

            // The next launch with a usable write path completes the migration.
            assertTrue(blocker.delete())
            val retried = VillageProfileRepository(target)
            assertEquals(tag, retried.state.value.profiles.single().tag)
            assertEquals(
                VillageProfileRepository.SCHEMA_VERSION,
                json(live).get("schemaVersion").asInt,
            )
            assertEquals(originalText, backup.readText())
        } finally {
            target.deleteRecursively()
        }
    }

    @Test
    fun `the v1 backup is written once and never overwritten`() = runBlocking {
        val originalText = v1Text()
        val target = Files.createTempDirectory("village-backup").toFile()
        try {
            target.mkdirs()
            profileFile(target).writeText(originalText)
            val backup = File(target, "${VillageProfileRepository.FILE_NAME}.${VillageProfileRepository.BACKUP_SUFFIX}")

            VillageProfileRepository(target)
            assertEquals(originalText, backup.readText())

            // Later writes and launches keep the pre-migration bytes intact.
            val repo = VillageProfileRepository(target)
            repo.renameProfile(tag, "Renamed after migration")
            val reopened = VillageProfileRepository(target)
            assertEquals("Renamed after migration", reopened.state.value.profiles.single().displayName)
            assertEquals(originalText, backup.readText())
            assertEquals(
                1,
                target.listFiles().orEmpty().count {
                    it.name == "${VillageProfileRepository.FILE_NAME}.${VillageProfileRepository.BACKUP_SUFFIX}"
                },
            )
        } finally {
            target.deleteRecursively()
        }
    }

    @Test
    fun `a v1 record the schema cannot represent is preserved instead of rewritten away`() = runBlocking {
        val record = json(seededFile())
        record.addProperty("schemaVersion", 1)
        val profiles = record.getAsJsonArray("profiles")
        val orphan = JsonParser.parseString(profiles[0].asJsonObject.toString()).asJsonObject
        orphan.addProperty("tag", "#ZZZZZZZZZ")
        orphan.remove("village")
        profiles.add(orphan)
        val originalText = record.toString()

        val target = Files.createTempDirectory("village-orphan").toFile()
        try {
            target.mkdirs()
            val live = profileFile(target)
            live.writeText(originalText)

            val repo = VillageProfileRepository(target)
            // Only the representable profile is loaded...
            assertEquals(listOf(tag), repo.state.value.profiles.map { it.tag })
            // ...but the v1 file still holds both records: it was not rewritten.
            assertEquals(originalText, live.readText())
            val onDisk = json(live)
            assertEquals(1, onDisk.get("schemaVersion").asInt)
            assertTrue(
                onDisk.getAsJsonArray("profiles").any {
                    it.asJsonObject.get("tag").asString == "#ZZZZZZZZZ"
                },
            )
            // A dedicated copy survives even the next legitimate write.
            val preserved = File(
                target,
                "${VillageProfileRepository.FILE_NAME}.${VillageProfileRepository.UNREPRESENTABLE_SUFFIX}",
            )
            assertTrue(preserved.exists())
            assertEquals(originalText, preserved.readText())
        } finally {
            target.deleteRecursively()
        }
    }

    @Test
    fun `a truncated file is quarantined with its bytes intact`() = runBlocking {
        val truncated = """{"schemaVersion":1,"profiles":[{"tag":"#QP2YG0JRJ","village":"""
        val target = Files.createTempDirectory("village-truncated").toFile()
        try {
            target.mkdirs()
            val live = profileFile(target)
            live.writeText(truncated)

            val repo = VillageProfileRepository(target)
            assertTrue(repo.state.value.profiles.isEmpty())
            assertFalse(live.exists())
            val quarantined = target.listFiles().orEmpty()
                .filter { it.name.startsWith("${VillageProfileRepository.FILE_NAME}.corrupt-") }
            assertEquals(1, quarantined.size)
            assertEquals(truncated, quarantined.single().readText())
        } finally {
            target.deleteRecursively()
        }
    }

    @Test
    fun `already migrated files are not backed up again`() = runBlocking {
        seededFile()
        val backup = File(dir, "${VillageProfileRepository.FILE_NAME}.${VillageProfileRepository.BACKUP_SUFFIX}")
        assertFalse("v2 writes must not create a v1 backup", backup.exists())

        val reopened = VillageProfileRepository(dir)
        assertNotNull(reopened.state.value.profiles.singleOrNull())
        assertFalse(backup.exists())
        assertNull(dir.listFiles()?.firstOrNull { it.name.contains(".corrupt-") })
    }
}
