package com.clahbot.walls.village

import com.clahbot.walls.AutoWallsScanReport
import com.clahbot.walls.ScanOutcome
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

/** Session provenance for live wall-scan evidence. */
class VillageLiveScanSessionTest {

    private lateinit var dir: File
    private lateinit var repo: VillageProfileRepository

    private val th13: String by lazy {
        javaClass.classLoader!!.getResourceAsStream("village/th13-QP2YG0JRJ.json")!!
            .readBytes().toString(Charsets.UTF_8)
    }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("villagelive").toFile()
        VillageProfileRepository.replaceSharedForTests(null)
        repo = VillageProfileRepository(dir)
    }

    @After
    fun tearDown() {
        VillageProfileRepository.replaceSharedForTests(null)
        dir.deleteRecursively()
    }

    @Test
    fun `a persisted old report cannot be published as current live evidence`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val session = repo.beginLiveScanSession(nowMillis = 10_000L)

        val result = repo.publishScan(
            session = session,
            report = report(at = 1_000L),
            selection = WallSelectionConfig(),
            nowMillis = 10_000L,
        )

        assertTrue(result is VillageProfileRepository.ScanPublishResult.Rejected)
        assertTrue(
            (result as VillageProfileRepository.ScanPublishResult.Rejected)
                .reason
                .contains("session"),
        )
        assertNull(repo.state.value.runtime.scan)
    }

    @Test
    fun `a report from a superseded session is rejected`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val oldSession = repo.beginLiveScanSession(nowMillis = 1_000L)
        repo.beginLiveScanSession(nowMillis = 2_000L)

        val result = repo.publishScan(
            session = oldSession,
            report = report(at = 1_500L),
            selection = WallSelectionConfig(),
            nowMillis = 2_000L,
        )

        assertTrue(result is VillageProfileRepository.ScanPublishResult.Rejected)
        assertNull(repo.state.value.runtime.scan)
    }

    @Test
    fun `an older scan id cannot roll back newer evidence in the same session`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val session = repo.beginLiveScanSession(nowMillis = 10_000L)
        val newer = report(at = 12_000L).copy(scanId = 78L)
        val accepted = repo.publishScan(
            session = session,
            report = newer,
            selection = WallSelectionConfig(),
            nowMillis = 12_000L,
        )
        assertTrue(accepted is VillageProfileRepository.ScanPublishResult.Accepted)

        val rollback = repo.publishScan(
            session = session,
            report = report(at = 11_000L).copy(scanId = 77L),
            selection = WallSelectionConfig(),
            nowMillis = 12_000L,
        )

        assertTrue(rollback is VillageProfileRepository.ScanPublishResult.Rejected)
        assertEquals(78L, repo.state.value.runtime.scan?.scanId)
        assertEquals(78L, repo.state.value.runtime.reconciliation?.scanId)
    }

    @Test
    fun `a higher scan id cannot carry a regressing timestamp`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val session = repo.beginLiveScanSession(nowMillis = 10_000L)
        assertTrue(
            repo.publishScan(
                session = session,
                report = report(at = 12_000L).copy(scanId = 78L),
                selection = WallSelectionConfig(),
                nowMillis = 12_000L,
            ) is VillageProfileRepository.ScanPublishResult.Accepted,
        )

        val regressed = repo.publishScan(
            session = session,
            report = report(at = 11_500L).copy(scanId = 79L),
            selection = WallSelectionConfig(),
            nowMillis = 12_000L,
        )

        assertTrue(regressed is VillageProfileRepository.ScanPublishResult.Rejected)
        assertEquals(78L, repo.state.value.runtime.scan?.scanId)
    }

    @Test
    fun `a scan id cannot be reused with changed report content`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val session = repo.beginLiveScanSession(nowMillis = 10_000L)
        val original = report(at = 11_000L).copy(scanId = 77L)
        assertTrue(
            repo.publishScan(
                session = session,
                report = original,
                selection = WallSelectionConfig(),
                nowMillis = 11_000L,
            ) is VillageProfileRepository.ScanPublishResult.Accepted,
        )

        val changed = original.copy(reason = "changed after publication")
        val result = repo.publishScan(
            session = session,
            report = changed,
            selection = WallSelectionConfig(),
            nowMillis = 11_000L,
        )

        assertTrue(result is VillageProfileRepository.ScanPublishResult.Rejected)
        assertEquals(null, repo.state.value.runtime.scan?.reason)
    }

    @Test
    fun `a current scan is accepted and binds reconciliation and plan to its session`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val session = repo.beginLiveScanSession(nowMillis = 10_000L)

        val result = repo.publishScan(
            session = session,
            report = report(at = 11_000L),
            selection = WallSelectionConfig(),
            nowMillis = 11_000L,
        )

        assertTrue(result is VillageProfileRepository.ScanPublishResult.Accepted)
        assertEquals(77L, (result as VillageProfileRepository.ScanPublishResult.Accepted).scanId)
        val runtime = repo.state.value.runtime
        assertNotNull(runtime.scan)
        assertEquals(session.id, runtime.scanEvidence?.session?.id)
        assertEquals("#QP2YG0JRJ", runtime.reconciliation?.villageTag)
        assertEquals(77L, runtime.reconciliation?.scanId)
        assertEquals(session.id, runtime.reconciliation?.sessionId)
        assertEquals(session.id, runtime.plan?.sessionId)
    }

    @Test
    fun `an expired report from the current session is rejected`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val session = repo.beginLiveScanSession(nowMillis = 10_000L)
        val expiredAt = session.startedAtMillis +
            VillageProfileRepository.MAX_LIVE_SCAN_AGE_MILLIS + 1L

        val result = repo.publishScan(
            session = session,
            report = report(at = expiredAt),
            selection = WallSelectionConfig(),
            nowMillis = expiredAt,
        )

        assertTrue(result is VillageProfileRepository.ScanPublishResult.Rejected)
        assertNull(repo.state.value.runtime.scan)
    }

    @Test
    fun `a report without a positive scan id is rejected`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val session = repo.beginLiveScanSession(nowMillis = 10_000L)

        val result = repo.publishScan(
            session = session,
            report = report(at = 11_000L).copy(scanId = 0L),
            selection = WallSelectionConfig(),
            nowMillis = 11_000L,
        )

        assertTrue(result is VillageProfileRepository.ScanPublishResult.Rejected)
        assertNull(repo.state.value.runtime.scan)
    }

    @Test
    fun `a scan without a recorded account identity cannot become evidence`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val session = repo.beginLiveScanSession(nowMillis = 10_000L)

        val result = repo.publishScan(
            session = session,
            report = report(at = 11_000L, profileTag = null),
            selection = WallSelectionConfig(),
            nowMillis = 11_000L,
        )

        assertTrue(result is VillageProfileRepository.ScanPublishResult.Rejected)
        assertTrue(
            (result as VillageProfileRepository.ScanPublishResult.Rejected)
                .reason
                .contains("identity"),
        )
        assertNull(repo.state.value.runtime.scan)
    }

    @Test
    fun `a scan of another account is refused for the active profile`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val session = repo.beginLiveScanSession(nowMillis = 10_000L)

        val result = repo.publishScan(
            session = session,
            report = report(at = 11_000L, profileTag = "#LGU09RPC9"),
            selection = WallSelectionConfig(),
            nowMillis = 11_000L,
        )

        assertTrue(result is VillageProfileRepository.ScanPublishResult.Rejected)
        assertTrue(
            (result as VillageProfileRepository.ScanPublishResult.Rejected)
                .reason
                .contains("belongs to"),
        )
        assertNull(repo.state.value.runtime.scan)
    }

    @Test
    fun `an incomplete scan is shown but never authorizes an upgrade`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.applyPlayerTagRead(PlayerTagRead("#QP2YG0JRJ", tagShaped = true))
        // Work near the export timestamp so an unrelated stale-import refusal
        // cannot be confused with the incomplete-coverage refusal under test.
        val now = repo.activeProfile()!!.village.timestamp * 1_000L + 5_000L
        val session = repo.beginLiveScanSession(nowMillis = now - 1_000L)

        val accepted = repo.publishScan(
            session = session,
            report = report(at = now).copy(
                bottomReached = false,
                outcome = ScanOutcome.PARTIAL_SCAN,
            ),
            selection = WallSelectionConfig(),
            nowMillis = now,
        )

        assertTrue(accepted is VillageProfileRepository.ScanPublishResult.Accepted)
        val runtime = repo.state.value.runtime
        // Still displayed: the rows and the head of the queue are visible.
        assertNotNull(runtime.scan)
        assertNotNull(runtime.plan?.head)
        // But never authorized, and the shared refusal names the reason.
        val authorization = runtime.authorization
        assertNotNull(authorization)
        assertFalse(authorization!!.allowed)
        assertTrue(authorization.failedChecks.any { it.name == "reconciliation complete" })
        assertTrue(authorization.failedChecks.any { it.name == "scan reached bottom" })
        assertTrue(runtime.lastRefusal!!.contains("coverage is incomplete"))
    }

    @Test
    fun `restored verification cannot authorize an upgrade without current-session evidence`() = runBlocking {
        repo.import(th13, nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        repo.applyPlayerTagRead(PlayerTagRead("#QP2YG0JRJ", tagShaped = true))

        val restarted = VillageProfileRepository(dir)

        // The recorded label survives the restart...
        assertTrue(restarted.state.value.verification.authorizesSession)
        // ...but nothing from the previous process is live evidence.
        assertNull(restarted.state.value.runtime.scanEvidence)
        assertNull(restarted.state.value.runtime.authorization)
        assertNull(restarted.state.value.runtime.plan?.head)
        assertTrue(restarted.state.value.runtime.lastRefusal!!.contains("no live scan"))
    }

    private fun report(at: Long, profileTag: String? = "#QP2YG0JRJ"): AutoWallsScanReport {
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
        return AutoWallsScanReport(
            at = at,
            foregroundPackage = "com.supercell.clashofclans",
            gameForeground = true,
            captured = true,
            frameWidth = 2_720,
            frameHeight = 1_224,
            screenState = "UPGRADE_PANEL",
            screenConfidence = 0.9f,
            candidates = listOf(row),
            eligible = listOf(row),
            selected = row,
            viewports = 1,
            bottomReached = true,
            goldBalance = 20_000_000,
            elixirBalance = 20_000_000,
            scanId = 77L,
            profileTag = profileTag,
        )
    }
}
