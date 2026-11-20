package com.clahbot.walls

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Boundary tests for builder authority: the imported village JSON is the only
 * source that may authorise a regular wall upgrade. OCR readings are diagnostic
 * and must never satisfy the contract on their own.
 */
class WallBuilderAuthorityTest {

    private fun known(
        total: Int = 5,
        free: Int = 2,
        busy: Int = 3,
        goblin: Boolean = false,
        apprentice: String = "unknown",
        bob: String = "unknown",
    ) = BuilderAvailability.Known(
        totalRegular = total,
        freeRegular = free,
        busyRegular = busy,
        source = "#QP2YG0JRJ imported 2026-11-18",
        goblinAvailable = goblin,
        apprentice = apprentice,
        bob = bob
    )

    @Test
    fun `unknown availability never authorises an upgrade`() {
        val unknown = WallBuilderAuthority.unknownNoImportedProfile
        assertFalse(WallBuilderAuthority.canAuthoriseUpgrade(unknown))
        val line = WallBuilderAuthority.panelLine(unknown)
        assertTrue("the reason must be shown: $line", line.contains("unknown"))
        assertTrue("the block must be explicit: $line", line.contains("upgrades blocked"))
    }

    @Test
    fun `a missing or stale profile is named instead of guessed`() {
        val stale = BuilderAvailability.Unknown("profile is stale (imported 9 days ago)")
        assertFalse(WallBuilderAuthority.canAuthoriseUpgrade(stale))
        val line = WallBuilderAuthority.panelLine(stale)
        assertTrue(
            "the actual cause must reach the user: $line",
            line.contains("profile is stale")
        )
    }

    @Test
    fun `a validated free regular builder authorises an upgrade`() {
        val availability = known(free = 2, busy = 3)
        assertTrue(WallBuilderAuthority.canAuthoriseUpgrade(availability))
        val line = WallBuilderAuthority.panelLine(availability)
        assertTrue("the count must be shown: $line", line.contains("2/5 free"))
        assertTrue("the source must be named: $line", line.contains("source: #QP2YG0JRJ"))
    }

    @Test
    fun `zero free regular builders refuse even when the total is valid`() {
        assertFalse(WallBuilderAuthority.canAuthoriseUpgrade(known(free = 0, busy = 5)))
    }

    @Test
    fun `inconsistent planner numbers are refused rather than trusted`() {
        // free + busy must equal the validated total. A partial reservation or a
        // counting mistake shows up here instead of authorising a tap.
        assertFalse(
            WallBuilderAuthority.canAuthoriseUpgrade(known(total = 5, free = 2, busy = 1))
        )
        assertFalse(
            WallBuilderAuthority.canAuthoriseUpgrade(known(total = 5, free = 9, busy = 0))
        )
        assertFalse(
            WallBuilderAuthority.canAuthoriseUpgrade(known(total = 5, free = 2, busy = -1))
        )
    }

    @Test
    fun `a Goblin offer never becomes a free regular builder`() {
        val goblinOnly = known(total = 5, free = 0, busy = 5, goblin = true)
        assertFalse(
            "the Goblin offer must not fill a regular builder slot",
            WallBuilderAuthority.canAuthoriseUpgrade(goblinOnly)
        )
        val line = WallBuilderAuthority.panelLine(goblinOnly)
        assertTrue("the Goblin offer must still be reported: $line", line.contains("Goblin offer: yes"))
        assertTrue("the regular count must stay zero: $line", line.contains("0/5 free"))
    }

    @Test
    fun `the Apprentice and BOB stay separate from the regular pool`() {
        val availability = known(
            free = 1,
            busy = 4,
            apprentice = "busy",
            bob = "ready"
        )
        val line = WallBuilderAuthority.panelLine(availability)
        assertTrue(line.contains("1/5 free"))
        assertTrue("the Apprentice is not a regular builder: $line", line.contains("Apprentice: busy"))
        assertTrue("B.O.B is not a regular builder: $line", line.contains("BOB: ready"))
        // The regular count is untouched by either extra.
        assertFalse(line.contains("3/5"))
    }

    @Test
    fun `an OCR reading is labelled as diagnostic and cannot satisfy the contract`() {
        val ocr = "Builders: 5/5 free · 0 busy · Goblin offer: no"
        val line = WallBuilderAuthority.panelLine(
            availability = WallBuilderAuthority.unknownNoImportedProfile,
            ocrDiagnostic = ocr
        )
        assertTrue("the OCR text may be kept for evidence: $line", line.contains(ocr))
        assertTrue(
            "it must never read as authority: $line",
            line.contains("screen reading (not authority)")
        )
        assertTrue("upgrades stay blocked: $line", line.contains("upgrades blocked"))
        assertFalse(
            "an OCR-only panel may not claim availability",
            WallBuilderAuthority.canAuthoriseUpgrade(WallBuilderAuthority.unknownNoImportedProfile)
        )
    }

    @Test
    fun `a blank OCR diagnostic adds no noise`() {
        val line = WallBuilderAuthority.panelLine(
            availability = WallBuilderAuthority.unknownNoImportedProfile,
            ocrDiagnostic = "  "
        )
        assertFalse(line.contains("screen reading"))
    }
}
