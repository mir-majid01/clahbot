package com.clahbot.walls.village

import com.clahbot.walls.AutoWallsScanReport
import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallRowState
import com.clahbot.walls.WallSelectionConfig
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

/** Stage D repository, planner-state and profile-OCR behavior. */
class VillagePlannerStageDTest {

    private lateinit var dir: File
    private lateinit var repo: VillageProfileRepository

    private val th13: String by lazy { fixture("th13-QP2YG0JRJ.json") }
    private val th17: String by lazy { fixture("th17-LGU09RPC9.json") }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("villagestaged").toFile()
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

    @Test
    fun `selecting another profile clears scan evidence from the previous profile`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.import(th17, nowMillis = 2_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val session = repo.beginLiveScanSession(nowMillis = 1_000L)
        repo.publishScan(
            session = session,
            report = report(listOf(candidate(level = 13, count = 298, id = "row-13"))),
            selection = WallSelectionConfig(),
            nowMillis = 2_000L,
        )
        assertNotNull(repo.state.value.runtime.scan)

        repo.setActiveTag("#LGU09RPC9")

        assertNull(repo.state.value.runtime.scan)
        assertNull(repo.state.value.runtime.reconciliation)
        assertEquals(0L, repo.state.value.runtime.plan?.scanId)
        assertNull(repo.state.value.runtime.plan?.head)
    }

    @Test
    fun `two verified upgrades from the same level increment progress twice`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")

        repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 1, currency = "gold", atMillis = 2_000L, verification = "verified: first", executed = true, eventId = "verified-event-1"),
        )
        repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(13, cost = 1, currency = "gold", atMillis = 3_000L, verification = "verified: second", executed = true, eventId = "verified-event-2"),
        )

        assertEquals(2, repo.activeProfile()!!.progress.verifiedUpgrades[13])
        assertEquals(3_000L, repo.activeProfile()!!.progress.lastVerifiedAtMillis)
    }

    @Test
    fun `a verified upgrade does not silently clear profile uncertainty`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.markProgressUncertain("#QP2YG0JRJ", true)

        repo.recordUpgrade(
            "#QP2YG0JRJ",
            WallUpgradeRecord(
                fromLevel = 13,
                cost = 1,
                currency = "gold",
                atMillis = 2_000L,
                verification = "verified: device",
                executed = true,
                eventId = "verified-event-uncertainty",
            ),
        )

        assertTrue(repo.activeProfile()!!.progress.uncertain)
        assertEquals(1, repo.activeProfile()!!.progress.verifiedUpgrades[13])
    }

    @Test
    fun `an import never selects a profile without an explicit choice`() = runBlocking {
        val imported = repo.import(th13, nowMillis = 1_000L)

        assertTrue(imported is VillageProfileRepository.ImportResult.Success)
        assertEquals(1, repo.state.value.profiles.size)
        assertNull(repo.state.value.activeTag)
        assertNull(repo.activeProfile())

        val selected = repo.setActiveTag("#QP2YG0JRJ")
        assertTrue(selected is VillageProfileRepository.SelectionResult.Selected)
        assertEquals("#QP2YG0JRJ", repo.state.value.activeTag)
    }

    @Test
    fun `an unknown active tag is refused without changing the selection`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")

        val result = repo.setActiveTag("#NOPE0000")

        assertTrue(result is VillageProfileRepository.SelectionResult.Failure)
        assertEquals("#QP2YG0JRJ", repo.state.value.activeTag)
    }

    @Test
    fun `selecting a profile resets verification and a restart restores the persisted record`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.applyPlayerTagRead(PlayerTagRead("#QP2YG0JRJ", tagShaped = true))

        assertEquals(ProfileVerification.State.VERIFIED_OCR, repo.state.value.verification.state)
        assertTrue(repo.state.value.verification.authorizesSession)

        // Switching profiles still invalidates the session label.
        repo.setActiveTag("#QP2YG0JRJ")
        assertEquals(ProfileVerification.State.NONE, repo.state.value.verification.state)

        // A recorded verdict is persisted on the profile, so an app restart
        // restores it (schema v2). Authorization still needs evidence from the
        // current live-scan session, so a restored label cannot authorize an
        // older scan.
        repo.applyPlayerTagRead(PlayerTagRead("#QP2YG0JRJ", tagShaped = true))
        val restarted = VillageProfileRepository(dir)
        assertEquals(ProfileVerification.State.VERIFIED_OCR, restarted.state.value.verification.state)
        assertTrue(restarted.state.value.verification.authorizesSession)
    }

    @Test
    fun `an unreadable tag can be manually confirmed but a mismatch cannot`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")

        val unreadable = repo.applyPlayerTagRead(
            PlayerTagRead(rawText = "", tagShaped = false),
            nowDetail = "no tag-shaped OCR line",
        )
        assertEquals(ProfileVerification.State.NONE, unreadable.state)
        assertTrue(unreadable.readAttempted)

        val confirmed = repo.manuallyConfirm()
        assertEquals(ProfileVerification.State.VERIFIED_MANUAL, confirmed.state)

        repo.setActiveTag("#QP2YG0JRJ")
        repo.applyPlayerTagRead(PlayerTagRead("#LGU09RPC9", tagShaped = true))
        var refused = false
        try {
            repo.manuallyConfirm()
        } catch (error: IllegalStateException) {
            refused = true
            assertTrue(error.message!!.contains("mismatch"))
        }
        assertTrue(refused)
    }

    @Test
    fun `deleting the active profile clears the active selection`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.import(th17, nowMillis = 2_000L)
        repo.setActiveTag("#QP2YG0JRJ")

        assertTrue(repo.deleteProfile("#qp2yg0jrj"))

        assertEquals(1, repo.state.value.profiles.size)
        assertEquals("#LGU09RPC9", repo.state.value.profiles.single().tag)
        assertNull(repo.state.value.activeTag)
        assertNull(repo.state.value.verification.activeTag)
    }

    @Test
    fun `an oversized import is rejected before parsing`() = runBlocking {
        val oversized = "x".repeat(VillageProfileRepository.MAX_IMPORT_BYTES + 1)

        val result = repo.import(oversized)

        assertTrue(result is VillageProfileRepository.ImportResult.Failure)
        assertTrue((result as VillageProfileRepository.ImportResult.Failure).errors.single().contains("too large"))
        assertTrue(repo.state.value.profiles.isEmpty())
    }

    @Test
    fun `import warnings survive at the repository boundary`() = runBlocking {
        val json = """{"tag":"#QP2YG0JRJ","timestamp":1794980038,"futureSection":[]}"""

        val result = repo.import(json)

        assertTrue(result is VillageProfileRepository.ImportResult.Success)
        val profile = (result as VillageProfileRepository.ImportResult.Success).profile
        assertTrue(profile.warnings.any { it.contains("futureSection") })
    }

    @Test
    fun `publishing a scan computes reconciliation priority and refusal from shared state`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val profile = repo.activeProfile()!!
        val now = profile.village.timestamp * 1_000L + 5_000L
        val rows = listOf(
            candidate(level = 13, count = 298, id = "row-13"),
            candidate(level = 14, count = 2, id = "row-14"),
        )

        val session = repo.beginLiveScanSession(nowMillis = now - 1_000L)
        repo.publishScan(
            session = session,
            report = report(rows, at = now),
            selection = WallSelectionConfig(),
            nowMillis = now,
        )

        val runtime = repo.state.value.runtime
        assertNotNull(runtime.reconciliation)
        assertEquals(300, runtime.reconciliation!!.expectedTotal)
        assertEquals(300, runtime.reconciliation!!.liveDetectedTotal)
        assertEquals(13, runtime.plan?.head?.level)
        assertEquals("row-13", runtime.plan?.head?.sourceCandidateId)
        // Round 4.2: the refusal is the real authorization gate (tapping is
        // off in this fixture), never the optional player-tag OCR.
        assertNotNull(runtime.authorization)
        assertFalse(runtime.authorization!!.allowed)
        assertTrue(
            "unexpected refusal: ${runtime.lastRefusal}",
            runtime.lastRefusal!!.contains("wall tapping allowed")
        )
        assertFalse(
            "OCR must not be the refusal any more: ${runtime.lastRefusal}",
            runtime.lastRefusal!!.contains("player tag") ||
                runtime.lastRefusal!!.contains("verify the account")
        )
    }

    @Test
    fun `a live scan with no eligible target reports a refusal`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.applyPlayerTagRead(PlayerTagRead("#QP2YG0JRJ", tagShaped = true))
        val profile = repo.activeProfile()!!
        val now = profile.village.timestamp * 1_000L + 5_000L
        val rows = listOf(
            candidate(level = 13, count = 298, id = "row-13").copy(price = 0L),
            candidate(level = 14, count = 2, id = "row-14").copy(price = 0L),
        )

        val session = repo.beginLiveScanSession(nowMillis = now - 1_000L)
        repo.publishScan(
            session = session,
            report = report(rows, at = now),
            selection = WallSelectionConfig(),
            nowMillis = now,
        )

        val runtime = repo.state.value.runtime
        assertNull(runtime.plan?.head)
        assertFalse(runtime.reconciliation!!.uncertain)
        assertNotNull(runtime.lastRefusal)
        assertTrue(runtime.lastRefusal!!.contains("no eligible"))
    }

    @Test
    fun `controller status exposes an uncertain persisted progress state`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.applyPlayerTagRead(PlayerTagRead("#QP2YG0JRJ", tagShaped = true))
        repo.markProgressUncertain("#QP2YG0JRJ", true)

        val status = VillagePlannerPresenter.status(repo.state.value)

        assertTrue(status.priority.contains("uncertain"))
        assertTrue(status.refusal.contains("uncertain"))
    }

    @Test
    fun `the shared priority order uses the saved custom order before a scan`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.setPriorityOrder("#QP2YG0JRJ", listOf(14, 13))

        val order = VillagePlannerPresenter.priorityOrder(repo.state.value)

        assertEquals(listOf(14, 13), order)
    }

    @Test
    fun `the shared priority order matches the runtime queue after a scan`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.setPriorityOrder("#QP2YG0JRJ", listOf(14, 13))
        val rows = listOf(
            candidate(level = 13, count = 298, id = "row-13"),
            candidate(level = 14, count = 2, id = "row-14"),
        )

        val session = repo.beginLiveScanSession(nowMillis = 1_000L)
        repo.publishScan(
            session = session,
            report = report(rows, at = 2_000L),
            selection = WallSelectionConfig(),
            nowMillis = 2_000L,
        )

        val order = VillagePlannerPresenter.priorityOrder(repo.state.value)
        assertEquals(listOf(14, 13), order)
        assertEquals(14, repo.state.value.runtime.plan?.head?.level)
    }

    @Test
    fun `the controller-facing status is derived from the same repository state`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")

        val status = VillagePlannerPresenter.status(repo.state.value)

        assertEquals("#QP2YG0JRJ", status.profile)
        assertEquals("not checked (optional)", status.verification)
        assertTrue(status.scan.contains("no live scan"))
        // Round 4.2: the selected profile alone is enough to plan; the
        // remaining refusal is the missing live scan, never the tag check.
        assertTrue(
            "unexpected refusal: ${status.refusal}",
            status.refusal.contains("no live scan")
        )
        assertFalse(
            "the optional tag check must not refuse: ${status.refusal}",
            status.refusal.contains("verify the account")
        )
    }

    @Test
    fun `OCR accepts a readable nine-character tag and rejects untagged text`() {
        val matched = PlayerTagOcr.extract(listOf("Player Tag", "#QP2YG0JRJ"))
        assertTrue(matched.tagShaped)
        assertEquals("#QP2YG0JRJ", PlayerTags.normalize(matched.rawText))

        val spaced = PlayerTagOcr.extract(listOf("# Q P 2 Y G 0 J R J"))
        assertTrue(spaced.tagShaped)
        assertEquals("#QP2YG0JRJ", PlayerTags.normalize(spaced.rawText))

        val missing = PlayerTagOcr.extract(listOf("Profile", "Gold 123"))
        assertFalse(missing.tagShaped)
        assertNull(PlayerTags.normalize(missing.rawText))
    }

    @Test
    fun `a parser tag is canonicalized while the original JSON remains verbatim`() {
        val json = """{"tag":"#qp2yg0jrj","timestamp":1794980038}"""

        val parsed = VillageExportParser.parse(json) as VillageExportParser.Result.Success

        assertEquals("#QP2YG0JRJ", parsed.village.normalized.tag)
        assertEquals(json, parsed.village.originalJson)
    }

    private fun candidate(level: Int, count: Int, id: String) = WallCandidate(
        id = id,
        level = level,
        price = 4_000_000,
        currency = "gold",
        listIndex = level,
        confidence = 0.9f,
        count = count,
        title = "Wall x $count",
        state = WallRowState.IDENTIFIED,
    )

    private fun report(rows: List<WallCandidate>, at: Long = 2_000L) = AutoWallsScanReport(
        at = at,
        foregroundPackage = "com.supercell.clashofclans",
        gameForeground = true,
        captured = true,
        frameWidth = 2_720,
        frameHeight = 1_224,
        screenState = "UPGRADE_PANEL",
        screenConfidence = 0.9f,
        candidates = rows,
        eligible = rows,
        selected = rows.first(),
        viewports = 1,
        bottomReached = true,
        goldBalance = 20_000_000,
        elixirBalance = 20_000_000,
        scanId = 77L,
        profileTag = "#QP2YG0JRJ",
    )
}
