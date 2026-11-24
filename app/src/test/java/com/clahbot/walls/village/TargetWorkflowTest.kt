package com.clahbot.walls.village

import com.clahbot.walls.AutoWallsScanReport
import com.clahbot.walls.ScanOutcome
import com.clahbot.walls.TargetFollowReport
import com.clahbot.walls.TargetFollowStatus
import com.clahbot.walls.TargetMode
import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallRowState
import com.clahbot.walls.WallSelectionConfig
import com.clahbot.walls.WallSelectionStrategy
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The boundary between target following and the two workflows:
 *
 *  - an early-stopped scan is never complete evidence, so it cannot claim a
 *    globally optimal priority target;
 *  - a priority plan still ranks the WHOLE merged list with the configured
 *    strategy;
 *  - switching profiles drops a pinned explicit target;
 *  - a re-acquisition from a superseded session cannot be published.
 */
class TargetWorkflowTest {

    private lateinit var dir: File
    private lateinit var repo: VillageProfileRepository

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("village/$name")!!.readBytes().toString(Charsets.UTF_8)

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("target-workflow").toFile()
        VillageProfileRepository.replaceSharedForTests(null)
        repo = VillageProfileRepository(dir)
    }

    @After
    fun tearDown() {
        VillageProfileRepository.replaceSharedForTests(null)
        dir.deleteRecursively()
    }

    private fun row(
        level: Int,
        price: Long,
        count: Int,
        index: Int,
        currency: String = "gold",
    ) = WallCandidate(
        id = "L$level-x$count-p$price",
        level = level,
        price = price,
        currency = currency,
        listIndex = index,
        confidence = 0.9f,
        count = count,
        title = "Wall x $count",
        state = WallRowState.IDENTIFIED,
    )

    private fun plan(rows: List<WallCandidate>, selection: WallSelectionConfig) =
        WallPriorityQueue.plan(
            village = (VillageExportParser.parse(fixture("th13-QP2YG0JRJ.json")) as
                VillageExportParser.Result.Success).village.normalized,
            progress = WallProgress(),
            scanRows = rows,
            selection = selection,
            scanId = 5L,
            sessionId = "session-1",
        )

    @Test
    fun `an early-stopped target scan cannot authorize a global priority plan`() {
        val now = System.currentTimeMillis()
        val report = AutoWallsScanReport(
            at = now,
            captured = true,
            bottomReached = false,
            scanId = 7L,
            profileTag = "#QP2YG0JRJ",
            outcome = ScanOutcome.PARTIAL_SCAN,
            candidates = listOf(row(13, 2_000_000, 298, 0)),
            target = TargetFollowReport(
                mode = TargetMode.EXPLICIT,
                status = TargetFollowStatus.FOUND,
                level = 13,
                count = 298,
                price = 2_000_000,
                currency = "gold",
                rowId = "L13-x298-p2000000",
                viewport = 2,
                stoppedEarly = true,
                detail = "found on viewport 2",
            ),
        )

        val evidence = PlannerScanEvidence.from(report)
        assertFalse(evidence.isComplete)
        assertFalse(evidence.authorizesPlan("#QP2YG0JRJ", now))
        assertEquals("Incomplete — bottom not proven", evidence.completenessLabel)
    }

    @Test
    fun `cheapest first still ranks the whole merged list`() {
        // The two rows came from different viewports and are merged; the plan
        // must not prefer the locally earlier (more expensive) row.
        val rows = listOf(
            row(13, 9_000_000, 298, 0),
            row(13, 9_000_000, 298, 9),
            row(14, 1_000_000, 2, 11),
        )

        val cheapest = plan(rows, WallSelectionConfig(WallSelectionStrategy.CHEAPEST_FIRST))
        assertEquals(14, cheapest.head?.level)
        assertEquals(1_000_000L, cheapest.head?.price)

        assertEquals(14, plan(rows, WallSelectionConfig(WallSelectionStrategy.HIGHEST_LEVEL_FIRST)).head?.level)
        assertEquals(13, plan(rows, WallSelectionConfig(WallSelectionStrategy.LOWEST_LEVEL_FIRST)).head?.level)
        assertEquals(13, plan(rows, WallSelectionConfig(WallSelectionStrategy.FIRST_IN_LIST)).head?.level)
        assertEquals(
            14,
            plan(
                rows,
                WallSelectionConfig(
                    WallSelectionStrategy.CUSTOM,
                    customOrder = listOf(com.clahbot.walls.WallCriterion.CHEAPEST),
                ),
            ).head?.level,
        )
    }

    @Test
    fun `a pinned explicit target survives the scan session and dies with the profile`() = runBlocking {
        assertTrue(repo.import(fixture("th13-QP2YG0JRJ.json"), nowMillis = 1_000L) is
            VillageProfileRepository.ImportResult.Success)
        assertTrue(repo.setActiveTag("#QP2YG0JRJ") is VillageProfileRepository.SelectionResult.Selected)
        assertTrue(repo.setExplicitTarget(13, 298))
        assertEquals(13, repo.state.value.runtime.explicitTarget?.level)

        // Starting a scan keeps the user's pinned target.
        repo.beginLiveScanSession()
        assertNotNull(repo.state.value.runtime.explicitTarget)

        // Switching accounts invalidates every target from the old profile.
        repo.import(fixture("th17-LGU09RPC9.json"), nowMillis = 2_000L)
        repo.setActiveTag("#LGU09RPC9")
        assertNull(repo.state.value.runtime.explicitTarget)
        assertNull(repo.state.value.runtime.targetFollow)
        assertNull(repo.state.value.runtime.reacquisition)
    }

    @Test
    fun `a re-acquisition from a superseded session is not published`() = runBlocking {
        repo.import(fixture("th13-QP2YG0JRJ.json"), nowMillis = 1_000L)
        repo.setActiveTag("#QP2YG0JRJ")
        val session = repo.beginLiveScanSession(nowMillis = System.currentTimeMillis())
        val scanId = 11L
        val report = AutoWallsScanReport(
            at = System.currentTimeMillis(),
            captured = true,
            bottomReached = true,
            scanId = scanId,
            profileTag = "#QP2YG0JRJ",
            outcome = ScanOutcome.ROWS_DETECTED,
            candidates = listOf(row(13, 2_000_000, 298, 0)),
            viewports = 1,
        )
        assertTrue(repo.publishScan(session, report) is VillageProfileRepository.ScanPublishResult.Accepted)

        val descriptor = TargetDescriptor(
            mode = TargetMode.EXPLICIT,
            level = 13,
            count = 298,
            price = 2_000_000,
            currency = "gold",
            scanId = scanId,
            sessionId = session.id,
            villageTag = "#QP2YG0JRJ",
        )
        val acquired = ReacquisitionResult.Acquired(
            candidate = row(13, 2_000_000, 298, 0),
            checks = emptyList(),
            tappingEnabled = false,
            ready = true,
            blockers = emptyList(),
            detail = "dry run",
        )
        assertTrue(repo.publishReacquisition(session, acquired, descriptor))

        repo.beginLiveScanSession()
        assertFalse(repo.publishReacquisition(session, acquired, descriptor))
        assertNull(repo.state.value.runtime.reacquisition)
    }

}
