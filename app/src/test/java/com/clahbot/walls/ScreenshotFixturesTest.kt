package com.clahbot.walls

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.clahbot.game.GameState
import com.clahbot.game.ScreenObservation
import com.clahbot.ocr.BitmapBuilderFaceSampler
import com.clahbot.ocr.BitmapIconColorSampler
import com.clahbot.ocr.BuilderFaceKind
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.ocr.ResourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Round 4.5 Part H — screenshot-backed regression tests decoded directly from the
 * unmodified 1024x460 physical-device test fixtures.
 *
 * Every bitmap crop, currency icon classification, builder face match, card
 * divider scan, and per-region fingerprint runs against the real JPEG pixels
 * from the physical device screenshots rather than synthetic rectangles.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenshotFixturesTest {

    private val allFixtureNames = listOf(
        "fixture_a_wall290.jpg",
        "fixture_a_approval.jpg",
        "fixture_a_report.jpg",
        "fixture_a_l23_timer.jpg",
        "fixture_b_top_traps.jpg",
        "fixture_b_scan_failed.jpg",
        "fixture_b_wall30.jpg",
        "fixture_b_traps_mid.jpg",
        "fixture_c_open_menu_empty.jpg",
    )

    private fun decodeFixture(name: String): Bitmap {
        val stream = javaClass.classLoader?.getResourceAsStream("screenshots/$name")
        assertNotNull("missing screenshot resource screenshots/$name", stream)
        return BitmapFactory.decodeStream(stream).also {
            stream?.close()
            assertNotNull("failed to decode screenshots/$name", it)
            assertEquals(1024, it!!.width)
            assertEquals(460, it.height)
        }
    }

    private fun ocrLine(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrLine(text = text, box = OcrBox(left, top, right, bottom), elements = emptyList())

    private fun wallFrameFromFixture(
        bitmap: Bitmap,
        lines: List<OcrLine>,
        wallLevelResolver: ((Int) -> Int?)? = null,
    ): WallFrame {
        val colorSampler = BitmapIconColorSampler(bitmap)
        val faceSampler = BitmapBuilderFaceSampler(bitmap)
        val panelLeft = WallDiscovery.panelLeftBound(lines, bitmap.width, bitmap.height)
        val dividers = AutoWallsDevice.detectCardDividerYs(bitmap, panelLeft)
        return WallFrame(
            observation = ScreenObservation(
                state = GameState.UPGRADE_PANEL,
                confidence = 0.95f,
                hash = "fixture",
            ),
            lines = lines,
            width = bitmap.width,
            height = bitmap.height,
            capturedAtMillis = 10_000L,
            classify = { box -> colorSampler.classify(box) },
        ).apply {
            builderFaceAt = { box -> faceSampler.classify(box) }
            builderFaceDetail = { faceSampler.diagnostic() }
            cardDividerYs = dividers
            this.wallLevelResolver = wallLevelResolver
        }
    }

    @Test
    fun `all 9 distinct device screenshot fixtures decode cleanly at 1024x460`() {
        for (name in allFixtureNames) {
            val bmp = decodeFixture(name)
            try {
                assertEquals(1024, bmp.width)
                assertEquals(460, bmp.height)
            } finally {
                bmp.recycle()
            }
        }
    }

    @Test
    fun `Fixture A — Wall x 290 reads L14 gold 2M, HUD 5105597 & 1029197, builders 2 of 5, rejects timer 23`() {
        val bmp = decodeFixture("fixture_a_wall290.jpg")
        try {
            val lines = listOf(
                ocrLine("Buildings & Heroes", 788, 14, 910, 23),
                // Real HUD counters on the left of the panel (bottom 27 and 59 > header bottom 23)
                ocrLine("5 105 597", 607, 19, 660, 27),
                ocrLine("1 029 197", 610, 51, 660, 59),
                ocrLine("189 718", 615, 84, 660, 92),
                // Crafting station right above Wall x 290
                ocrLine("Crafting Station", 760, 233, 858, 241),
                ocrLine("3 000 000", 887, 248, 960, 256),
                // Target card: Wall x 290 with badge 14 & 2 000 000 Gold
                ocrLine("14", 721, 304, 732, 313),
                ocrLine("Wall x 290", 760, 286, 825, 293),
                ocrLine("2 000 000", 896, 300, 960, 307),
                // Adjacent Town Hall card below
                ocrLine("14", 721, 351, 732, 360),
                ocrLine("Town Hall", 760, 326, 823, 334),
                ocrLine("11 500 000", 887, 340, 960, 348),
                // Bottom builder strip (regular 2/5 + helper 0/1)
                ocrLine("2/5", 736, 432, 754, 439),
                ocrLine("0/1", 806, 433, 823, 439),
            )
            val frame = wallFrameFromFixture(bmp, lines)
            assertTrue("card dividers must be detected on Fixture A", frame.cardDividerYs.isNotEmpty())

            // Pixel-level sampler checks on unmodified screenshot pixels
            val colorSampler = BitmapIconColorSampler(bmp)
            assertEquals(ResourceKind.GOLD, colorSampler.classify(OcrBox(896, 300, 960, 307)))
            assertEquals(ResourceKind.GOLD, colorSampler.classify(OcrBox(607, 19, 660, 27)))
            assertEquals(ResourceKind.ELIXIR, colorSampler.classify(OcrBox(610, 51, 660, 59)))

            val faceSampler = BitmapBuilderFaceSampler(bmp)
            assertEquals(BuilderFaceKind.REGULAR, faceSampler.classify(OcrBox(736, 432, 754, 439)))
            assertNull("helper slot 0/1 must not classify as REGULAR", faceSampler.classify(OcrBox(806, 433, 823, 439)))

            val candidates = frame.candidates()
            assertEquals(1, candidates.size)
            val wall = candidates.single()
            assertEquals(14, wall.level)
            assertEquals(290, wall.count)
            assertEquals(2_000_000L, wall.price)
            assertEquals("gold", wall.currency)
            assertEquals(WallRowState.IDENTIFIED, wall.state)
            assertNull(wall.levelConflict)

            val counters = frame.counters()
            assertEquals(5_105_597L, counters.gold)
            assertEquals(1_029_197L, counters.elixir)

            // Single-sample balance is preserved numerically but marked unverified until a second fresh frame agrees
            val singleSampleReport = AutoWallsScan.analyze(frame, AutoWallsConfig(enabled = true))
                .copy(profileTag = "#P1", bottomReached = true)
            assertNull(singleSampleReport.selectedAffordable)
            assertEquals(BalanceState.READABLE_BUT_UNVERIFIED, singleSampleReport.goldState)

            // Two independent frame readings agree -> verified and affordable
            val secondFrame = wallFrameFromFixture(bmp, lines)
            val verifiedCounters = WallCounters.agree(listOf(counters, secondFrame.counters()))
            val report = AutoWallsScan.analyzeScan(
                rows = candidates,
                frame = frame,
                config = AutoWallsConfig(enabled = true),
                counters = verifiedCounters,
                builder = BuilderDetection.detect(frame.lines, frame.width, frame.height, frame.builderFaceAt),
                viewports = 1,
                bottomReached = true,
                scanNote = null,
            ).copy(profileTag = "#P1")
            assertEquals(BalanceState.READABLE_AND_VERIFIED, report.goldState)
            assertEquals(2, report.builderFree)
            assertEquals(5, report.builderTotal)
            assertEquals(true, report.selectedAffordable)
            val readiness = WallApprovalGate.evaluate(
                scan = report,
                nowMillis = report.at + 100L,
                activeProfileTag = "#P1",
                autoWallsEnabled = true,
                running = false,
            )
            assertTrue(readiness.reason, readiness.allowed)

            // Contradictory profile (290 -> 13 while live badge is 14) must refuse identity, not silently emit L13
            val conflictFrame = wallFrameFromFixture(bmp, lines) { count ->
                if (count == 290) 13 else null
            }
            val conflicted = conflictFrame.candidates().single()
            assertEquals(0, conflicted.level)
            assertEquals(WallRowState.UNCERTAIN, conflicted.state)
            assertNotNull(conflicted.levelConflict)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun `Fixture A timer variant — stray village timer 23 never becomes L23 and 0 of 5 builders blocks approval`() {
        val bmp = decodeFixture("fixture_a_l23_timer.jpg")
        try {
            val lines = listOf(
                ocrLine("Buildings & Heroes", 788, 14, 910, 23),
                ocrLine("7 816 491", 609, 19, 660, 27),
                ocrLine("1 092 188", 608, 51, 659, 59),
                // Stray village upgrade timer outside panel in exact horizontal band of Wall x 290
                ocrLine("23", 495, 287, 510, 296),
                ocrLine("14", 721, 304, 732, 313),
                ocrLine("Wall x 290", 760, 286, 825, 293),
                ocrLine("2 000 000", 896, 300, 960, 307),
                ocrLine("Town Hall", 760, 326, 823, 334),
                ocrLine("0/5", 736, 432, 755, 439),
                ocrLine("0/1", 806, 432, 823, 439),
            )
            val frame = wallFrameFromFixture(bmp, lines)
            val wall = frame.candidates().single()
            assertEquals(14, wall.level)
            assertFalse(wall.level == 23)
            assertEquals(290, wall.count)
            assertEquals(2_000_000L, wall.price)
            assertEquals("gold", wall.currency)

            val counters = frame.counters()
            assertEquals(7_816_491L, counters.gold)
            assertEquals(1_092_188L, counters.elixir)

            val verifiedCounters = WallCounters.agree(listOf(counters, wallFrameFromFixture(bmp, lines).counters()))
            val report = AutoWallsScan.analyzeScan(
                rows = frame.candidates(),
                frame = frame,
                config = AutoWallsConfig(enabled = true),
                counters = verifiedCounters,
                builder = BuilderDetection.detect(frame.lines, frame.width, frame.height, frame.builderFaceAt),
                viewports = 1,
                bottomReached = true,
                scanNote = null,
            ).copy(profileTag = "#P1")
            assertEquals(0, report.builderFree)
            assertEquals(5, report.builderTotal)
            assertEquals(true, report.selectedAffordable)

            val flow = WallApprovalFlow().apply { startScan(1L) }
            val readiness = WallPanelPresentation.syncApprovalFlowAfterScan(
                flow = flow,
                session = 1L,
                report = report,
                nowMillis = report.at + 100L,
                activeProfileTag = "#P1",
                autoWallsEnabled = true,
            )
            assertFalse(readiness.allowed)
            assertEquals(WallApprovalPhase.BLOCKED, flow.phase)
            val status = WallPanelPresentation.approvalStatusLine(flow.phase, "", readiness)
            assertFalse(status.contains("Ready for approval"))
            assertTrue(readiness.reason!!.contains("0/5"))
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun `Fixture B — Wall x 30 reads L17 elixir 5M, HUD 7931438 & 15291009, 0 of 5 builders blocks without contradiction`() {
        val bmp = decodeFixture("fixture_b_wall30.jpg")
        try {
            val lines = listOf(
                ocrLine("Buildings & Heroes", 788, 14, 910, 23),
                ocrLine("7 931 438", 607, 19, 659, 27),
                ocrLine("15 291 009", 600, 51, 659, 59),
                ocrLine("Crafting Station", 760, 134, 856, 142),
                ocrLine("3 000 000", 887, 150, 960, 158),
                // Target card: Wall x 30 with badge 17 & 5 000 000 Elixir
                ocrLine("17", 721, 198, 732, 206),
                ocrLine("Wall x 30", 760, 179, 817, 187),
                ocrLine("5 000 000", 896, 193, 960, 201),
                // Adjacent Grand Warden card below
                ocrLine("66", 721, 245, 732, 253),
                ocrLine("Grand Warden", 760, 225, 856, 233),
                ocrLine("18 000 000", 887, 240, 960, 248),
                ocrLine("0/5", 736, 432, 755, 439),
                ocrLine("0/1", 806, 433, 823, 439),
            )
            val frame = wallFrameFromFixture(bmp, lines)
            assertTrue("card dividers must separate Crafting Station, Wall x 30, and Grand Warden", frame.cardDividerYs.isNotEmpty())

            val colorSampler = BitmapIconColorSampler(bmp)
            assertEquals(ResourceKind.ELIXIR, colorSampler.classify(OcrBox(896, 193, 960, 201)))
            assertEquals(ResourceKind.GOLD, colorSampler.classify(OcrBox(607, 19, 659, 27)))
            assertEquals(ResourceKind.ELIXIR, colorSampler.classify(OcrBox(600, 51, 659, 59)))

            val faceSampler = BitmapBuilderFaceSampler(bmp)
            val faceKind = faceSampler.classify(OcrBox(736, 432, 755, 439))
            assertEquals("diag=${faceSampler.diagnostic()}", BuilderFaceKind.REGULAR, faceKind)
            assertNull("helper 0/1 must not classify as REGULAR", faceSampler.classify(OcrBox(806, 433, 823, 439)))

            val wall = frame.candidates().single()
            assertEquals(17, wall.level)
            assertEquals(30, wall.count)
            assertEquals(5_000_000L, wall.price)
            assertEquals("elixir", wall.currency)
            assertEquals(WallRowState.IDENTIFIED, wall.state)

            val counters = frame.counters()
            assertEquals(7_931_438L, counters.gold)
            assertEquals(15_291_009L, counters.elixir)

            val verifiedCounters = WallCounters.agree(listOf(counters, wallFrameFromFixture(bmp, lines).counters()))
            val report = AutoWallsScan.analyzeScan(
                rows = frame.candidates(),
                frame = frame,
                config = AutoWallsConfig(enabled = true),
                counters = verifiedCounters,
                builder = BuilderDetection.detect(frame.lines, frame.width, frame.height, frame.builderFaceAt),
                viewports = 1,
                bottomReached = true,
                scanNote = null,
            ).copy(profileTag = "#P2")
            assertEquals(0, report.builderFree)
            assertEquals(5, report.builderTotal)
            assertEquals(true, report.selectedAffordable)

            val readiness = WallApprovalGate.evaluate(
                scan = report,
                nowMillis = report.at + 100L,
                activeProfileTag = "#P2",
                autoWallsEnabled = true,
                running = false,
            )
            assertFalse(readiness.allowed)
            val inventory = WallInventoryBuilder.build(
                report = report,
                selectedBlocker = readiness.reason,
            )
            val invRow = inventory.rows.single()
            assertTrue(invRow.label().contains("target identified — blocked"))
            assertFalse(invRow.label().contains("eligible ·"))

            // When 0/5 is omitted and only 0/1 helper badges appear, detector must remain
            // UNCERTAIN (never claim 0/1 builders or Goblin offer from 0/1).
            val onlyHelperReading = BuilderDetection.detect(
                lines.filterNot { it.text == "0/5" },
                frame.width,
                frame.height,
                frame.builderFaceAt
            )
            assertEquals(BuilderDetection.Status.UNCERTAIN, onlyHelperReading.status)
            assertNull(onlyHelperReading.freeBuilders)
            assertFalse(onlyHelperReading.goblinBuilderOffer)
            assertFalse(BuilderDetection.hasRegularStripFraction(lines.filterNot { it.text == "0/5" }, frame.width, frame.height))
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun `Fixture C — non-wall trap viewports stay distinct from wall-list missing and preserve accumulated wall rows`() {
        val topTrapsBmp = decodeFixture("fixture_b_top_traps.jpg")
        val wall30Bmp = decodeFixture("fixture_b_wall30.jpg")
        val trapsMidBmp = decodeFixture("fixture_b_traps_mid.jpg")
        val emptyMenuBmp = decodeFixture("fixture_c_open_menu_empty.jpg")
        val scanFailedBmp = decodeFixture("fixture_b_scan_failed.jpg")
        val wall290Bmp = decodeFixture("fixture_a_wall290.jpg")
        val timer290Bmp = decodeFixture("fixture_a_l23_timer.jpg")
        try {
            // Trap-only viewport frame has empty candidates while Buildings & Heroes is visibly open
            val trapLines = listOf(
                ocrLine("Buildings & Heroes", 788, 14, 910, 23),
                ocrLine("Spring Trap x 5", 760, 48, 865, 57),
                ocrLine("Air Bomb", 760, 89, 825, 98),
                ocrLine("Town Hall", 760, 326, 823, 334),
            )
            val emptyFrame = wallFrameFromFixture(emptyMenuBmp, trapLines)
            assertTrue(emptyFrame.candidates().isEmpty())

            val openEmptyReport = AutoWallsScan.analyzeScan(
                rows = emptyList(),
                frame = emptyFrame,
                config = AutoWallsConfig(enabled = true),
                counters = emptyFrame.counters(),
                builder = BuilderDetection.detect(emptyFrame.lines, emptyFrame.width, emptyFrame.height, emptyFrame.builderFaceAt),
                viewports = 2,
                bottomReached = false,
                scanNote = "stopped after trap viewports",
            )
            val headline = WallPanelPresentation.compactScanHeadline(openEmptyReport)
            assertTrue("expected open-menu headline, got: $headline", headline.contains("Open menu visible"))
            assertFalse(headline.contains("wall list not detected"))

            // Accumulated rows from Wall x 30 viewport are NOT erased when subsequent viewport shows Spring Traps
            val wallFrame = wallFrameFromFixture(
                wall30Bmp,
                listOf(
                    ocrLine("Buildings & Heroes", 788, 14, 910, 23),
                    ocrLine("17", 721, 198, 732, 206),
                    ocrLine("Wall x 30", 760, 179, 817, 187),
                    ocrLine("5 000 000", 896, 193, 960, 201),
                )
            )
            val midTrapFrame = wallFrameFromFixture(
                trapsMidBmp,
                listOf(
                    ocrLine("Buildings & Heroes", 788, 14, 910, 23),
                    ocrLine("Spring Trap x 2", 760, 48, 865, 57),
                    ocrLine("Giant Bomb x 5", 760, 89, 865, 98),
                )
            )
            val merged = WallMenu.merge(wallFrame.candidates(), midTrapFrame.candidates()).rows
            assertEquals(1, merged.size)
            assertEquals(17, merged.single().level)
            assertEquals(30, merged.single().count)

            // Per-region fingerprint isolation checks on real screenshots:
            val listSpec = WallFrameFingerprint.REGIONS.getValue(WallFrameFingerprint.RegionId.WALL_LIST)
            val resSpec = WallFrameFingerprint.REGIONS.getValue(WallFrameFingerprint.RegionId.RESOURCE_BAR)
            val bldSpec = WallFrameFingerprint.REGIONS.getValue(WallFrameFingerprint.RegionId.BUILDER_STRIP)

            // 1. Scrolling from top traps to Wall x 30 invalidates WALL_LIST
            val fpListTop = AutoWallsDevice.sampleRegionFingerprint(topTrapsBmp, listSpec)
            val fpListWall30 = AutoWallsDevice.sampleRegionFingerprint(wall30Bmp, listSpec)
            assertFalse(
                "WALL_LIST fingerprint must detect scroll from traps to Wall x 30",
                WallFrameFingerprint.sameRegion(WallFrameFingerprint.RegionId.WALL_LIST, fpListTop, fpListWall30)
            )

            // 2. When HUD balance & builder count change between fixture_a_wall290 (5.1M gold, 2/5 builders)
            // and fixture_a_l23_timer (7.8M gold, 0/5 builders), both RESOURCE_BAR and BUILDER_STRIP invalidate
            val fpResA1 = AutoWallsDevice.sampleRegionFingerprint(wall290Bmp, resSpec)
            val fpResA10 = AutoWallsDevice.sampleRegionFingerprint(timer290Bmp, resSpec)
            assertFalse(
                "RESOURCE_BAR fingerprint must invalidate when HUD balances change",
                WallFrameFingerprint.sameRegion(WallFrameFingerprint.RegionId.RESOURCE_BAR, fpResA1, fpResA10)
            )
            val fpBldA1 = AutoWallsDevice.sampleRegionFingerprint(wall290Bmp, bldSpec)
            val fpBldA10 = AutoWallsDevice.sampleRegionFingerprint(timer290Bmp, bldSpec)
            assertFalse(
                "BUILDER_STRIP fingerprint must invalidate when builders go from 2/5 to 0/5",
                WallFrameFingerprint.sameRegion(WallFrameFingerprint.RegionId.BUILDER_STRIP, fpBldA1, fpBldA10)
            )
            // Keep unused decoded fixtures exercised against divider detector
            assertTrue(AutoWallsDevice.detectCardDividerYs(scanFailedBmp, 734).isNotEmpty())
        } finally {
            topTrapsBmp.recycle()
            wall30Bmp.recycle()
            trapsMidBmp.recycle()
            emptyMenuBmp.recycle()
            scanFailedBmp.recycle()
            wall290Bmp.recycle()
            timer290Bmp.recycle()
        }
    }
}
