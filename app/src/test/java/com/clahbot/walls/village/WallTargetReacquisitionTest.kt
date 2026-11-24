package com.clahbot.walls.village

import com.clahbot.walls.TargetMode
import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallRowState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dry-run re-acquisition of a planned wall row. No device, no gesture: these
 * tests prove that a fresh frame is required and that a missing, ambiguous,
 * re-ordered or changed row is refused rather than tapped.
 */
class WallTargetReacquisitionTest {

    private val candidateId = "wall:wallx298:L13:C298:P2000000:gold"

    private val plan = WallQueuePlan(
        villageTag = "#QP2YG0JRJ",
        scanId = 10L,
        sessionId = "session-1",
        items = listOf(
            WallQueueItem(
                level = 13,
                targetLevel = 14,
                remaining = 298,
                price = 2_000_000,
                currency = "gold",
                confidence = 0.9f,
                rowState = WallRowState.IDENTIFIED,
                sourceCandidateId = candidateId,
                sourceListIndex = 0,
                sourceCount = 298,
                eligible = true,
                reasons = emptyList(),
            )
        ),
        head = null,
        unexpectedLevels = emptyList(),
        notes = emptyList(),
    ).let { it.copy(head = it.items.single()) }

    private fun row(
        level: Int = 13,
        price: Long = 2_000_000,
        currency: String = "gold",
        count: Int = 298,
        index: Int = 0,
        state: WallRowState = WallRowState.IDENTIFIED,
        id: String = candidateId,
    ) = WallCandidate(
        id = id,
        level = level,
        price = price,
        currency = currency,
        listIndex = index,
        confidence = 0.9f,
        count = count,
        title = "Wall x $count",
        state = state,
    )

    private fun frame(
        rows: List<WallCandidate> = listOf(row()),
        captured: Boolean = true,
        scanId: Long = 11L,
        gold: Long? = 9_000_000,
        elixir: Long? = 9_000_000,
        goldStale: Boolean = false,
        elixirStale: Boolean = false,
        plannedBand: Int? = 20,
        freshBand: Int? = 20,
        freeBuilders: Int? = 1,
        buildersConfirmed: Boolean = true,
        tappingEnabled: Boolean = false,
    ) = ReacquisitionFrame(
        rows = rows,
        captured = captured,
        scanId = scanId,
        villageTag = "#QP2YG0JRJ",
        gold = gold,
        elixir = elixir,
        goldStale = goldStale,
        elixirStale = elixirStale,
        plannedAnchorBand = plannedBand,
        freshAnchorBand = freshBand,
        freeBuilders = freeBuilders,
        buildersConfirmed = buildersConfirmed,
        tappingEnabled = tappingEnabled,
    )

    @Test
    fun `a matching fresh row is re-acquired in dry run only`() {
        val result = WallTargetReacquisition.reacquire(plan, frame())

        assertTrue(result is ReacquisitionResult.Acquired)
        val acquired = result as ReacquisitionResult.Acquired
        assertEquals(13, acquired.candidate.level)
        assertTrue(acquired.dryRun)
        assertFalse(acquired.tappingEnabled)
        assertTrue(acquired.ready)
        assertTrue(acquired.blockers.isEmpty())
        assertTrue(acquired.checks.all { it.passed })
    }

    @Test
    fun `a changed price aborts instead of tapping a different wall`() {
        val result = WallTargetReacquisition.reacquire(plan, frame(rows = listOf(row(price = 3_000_000))))

        assertTrue(result is ReacquisitionResult.Aborted)
        assertTrue((result as ReacquisitionResult.Aborted).reason.contains("no longer on screen"))
    }

    @Test
    fun `two identical rows are ambiguous and refused`() {
        val result = WallTargetReacquisition.reacquire(
            plan,
            frame(rows = listOf(row(index = 0), row(index = 1, id = "$candidateId:2"))),
        )

        assertTrue(result is ReacquisitionResult.Aborted)
        assertTrue((result as ReacquisitionResult.Aborted).reason.contains("ambiguous"))
    }

    @Test
    fun `a re-ordered list is refused even when the row identity matches`() {
        val result = WallTargetReacquisition.reacquire(plan, frame(rows = listOf(row(index = 1))))

        assertTrue(result is ReacquisitionResult.Aborted)
        assertTrue((result as ReacquisitionResult.Aborted).reason.contains("re-ordered"))
    }

    @Test
    fun `a moved anchor is refused`() {
        val result = WallTargetReacquisition.reacquire(plan, frame(plannedBand = 20, freshBand = 30))

        assertTrue(result is ReacquisitionResult.Aborted)
        assertTrue((result as ReacquisitionResult.Aborted).reason.contains("anchor moved"))
    }

    @Test
    fun `an unreadable balance is unknown, never affordable`() {
        val result = WallTargetReacquisition.reacquire(plan, frame(gold = null))

        // The row is still re-acquired (its identity is proven), but it must
        // never be shown as ready for an upgrade.
        assertTrue(result is ReacquisitionResult.Acquired)
        val acquired = result as ReacquisitionResult.Acquired
        assertFalse(acquired.ready)
        assertTrue(acquired.blockers.any { it.contains("unknown") })
    }

    @Test
    fun `a stale balance is refused`() {
        val result = WallTargetReacquisition.reacquire(plan, frame(goldStale = true))

        assertTrue(result is ReacquisitionResult.Acquired)
        assertFalse((result as ReacquisitionResult.Acquired).ready)
    }

    @Test
    fun `an unknown resource is refused`() {
        val result = WallTargetReacquisition.reacquire(
            plan,
            frame(rows = listOf(row(currency = "unknown"))),
        )

        assertTrue(result is ReacquisitionResult.Aborted)
    }

    @Test
    fun `an unconfirmed builder refuses the target`() {
        val result = WallTargetReacquisition.reacquire(plan, frame(buildersConfirmed = false))

        assertTrue(result is ReacquisitionResult.Acquired)
        val acquired = result as ReacquisitionResult.Acquired
        assertFalse(acquired.ready)
        assertTrue(acquired.blockers.any { it.contains("builder") })
    }

    @Test
    fun `a missing fresh frame never trusts a stale anchor`() {
        val result = WallTargetReacquisition.reacquire(plan, frame(captured = false))

        assertTrue(result is ReacquisitionResult.Aborted)
        assertTrue((result as ReacquisitionResult.Aborted).reason.contains("fresh frame"))
    }

    @Test
    fun `a frame from another profile is refused`() {
        val result = WallTargetReacquisition.reacquire(
            plan,
            frame().copy(villageTag = "#LGU09RPC9"),
        )

        assertTrue(result is ReacquisitionResult.Aborted)
    }

    // --- explicit targets and positional evidence ---------------------------

    private fun descriptor(
        count: Int? = 298,
        price: Long? = 2_000_000,
        currency: String? = "gold",
        listIndex: Int? = 0,
        rowKeys: List<String> = listOf(candidateId),
        sessionId: String = "session-1",
    ) = TargetDescriptor(
        mode = TargetMode.EXPLICIT,
        level = 13,
        count = count,
        price = price,
        currency = currency,
        listIndex = listIndex,
        rowKeys = rowKeys,
        anchorBand = 20,
        scanId = 10L,
        sessionId = sessionId,
        villageTag = "#QP2YG0JRJ",
        sourceRowId = candidateId,
    )

    @Test
    fun `an explicit descriptor re-acquires the followed row`() {
        val result = WallTargetReacquisition.reacquire(descriptor(), frame())

        val acquired = result as ReacquisitionResult.Acquired
        assertEquals(13, acquired.candidate.level)
        assertTrue(acquired.dryRun)
        assertFalse(acquired.tappingEnabled)
        assertTrue(acquired.ready)
    }

    @Test
    fun `a changed viewport signature refuses a re-ordered list`() {
        val result = WallTargetReacquisition.reacquire(
            descriptor(),
            frame(
                rows = listOf(
                    row(index = 0),
                    row(level = 12, count = 40, price = 1_000_000, index = 1, id = "other"),
                )
            ),
        )

        val aborted = result as ReacquisitionResult.Aborted
        assertTrue(aborted.reason.contains("re-ordered"))
    }

    @Test
    fun `a fresh frame from a superseded session is refused`() {
        val result = WallTargetReacquisition.reacquire(
            descriptor(sessionId = "session-1"),
            frame().copy(sessionId = "session-2"),
        )

        val aborted = result as ReacquisitionResult.Aborted
        assertTrue(aborted.reason.contains("session"))
    }

    @Test
    fun `a target that was never seen has no positional evidence to trust`() {
        val result = WallTargetReacquisition.reacquire(
            descriptor(listIndex = null, rowKeys = emptyList()),
            frame(),
        )

        assertTrue(result is ReacquisitionResult.Acquired)
    }
}