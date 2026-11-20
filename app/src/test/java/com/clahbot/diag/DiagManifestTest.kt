package com.clahbot.diag

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * The diagnostic manifest.
 *
 * The manifest is the evidence file, so it has to be lossless for the facts
 * the Round 3 questions depend on: the coordinate spaces, the OCR boxes, the
 * fraction candidates, the face scores and the panel geometry. It must also
 * never smuggle an image into the JSON — screenshots stay as separate files.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagManifestTest {

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    private fun sampleSession(): DiagSession = DiagSession(
        id = "diag-20261116-120000-123",
        startedAtMillis = 1_700_000_000_000L,
        finishedAtMillis = 1_700_000_005_000L,
        imagesEnabled = true,
        observations = listOf(
            DiagObservation(
                index = 1,
                capturedAtMillis = 1_700_000_001_000L,
                success = true,
                foregroundPackage = "com.supercell.clashofclans",
                coordinateSpace = DiagCoordinateSpace(
                    bitmapWidth = 2720,
                    bitmapHeight = 1224,
                    captureMethod = "window-screenshot",
                    windowBounds = DiagBox(0, 100, 2720, 1324),
                    displayWidth = 2720,
                    displayHeight = 1224,
                    displayRotation = 1,
                    physicalWidth = 2720,
                    physicalHeight = 1224,
                    orientation = "landscape",
                    densityDpi = 320
                ),
                ocrLines = listOf(
                    DiagOcrLine(
                        text = "Wall x 254",
                        normalized = "wallx254",
                        box = DiagBox(1600, 300, 1900, 340)
                    )
                ),
                fractions = listOf(
                    DiagFractionCandidate(
                        rawText = "1/7",
                        first = 1,
                        second = 7,
                        box = DiagBox(2100, 900, 2200, 940),
                        inBuilderStrip = true,
                        inStripRegion = true,
                        face = DiagFaceSample(
                            badgeLabel = "1/7",
                            kind = "GOBLIN",
                            normalScore = 0.31f,
                            goblinScore = 0.92f,
                            labScore = 0.12f,
                            margin = 0.61f,
                            decisive = true,
                            geometry = "side=42 scale=1.0 dx=0 dy=-3",
                            cropFile = null,
                            cropUnavailableReason = "face crop unavailable (outside the frame)"
                        )
                    )
                ),
                productionBuilderReading = "builders uncertain",
                screenState = DiagScreenState(
                    state = "POPUP",
                    confidence = 0.8f,
                    popupKind = "GENERIC",
                    closeButton = DiagBox(10, 20, 60, 70),
                    confirmButton = null,
                    meanValue = 0.5f,
                    meanSaturation = 0.2f,
                    contributing = listOf("closeButton:(10,20)-(60,70)", "state:POPUP")
                ),
                listPanel = DiagListPanel(
                    headerDetected = true,
                    scanEnabled = true,
                    reason = null,
                    listTop = 200,
                    listBottom = 1224,
                    headerDetail = "Buildings & Heroes",
                    stripRegion = DiagBox(1904, 832, 2720, 1224),
                    listSignature = listOf("wallx254"),
                    panelStartXFraction = 0.55,
                    swipeXFraction = 0.78,
                    swipeFromYFraction = 0.68,
                    swipeToYFraction = 0.38,
                    swipeStartBitmap = DiagPoint(2121, 832),
                    swipeStartDisplay = DiagPoint(2121, 932),
                    panelStartDisplay = DiagPoint(1496, 100),
                    anchors = listOf(
                        DiagOcrLine("Wall x 254", "wallx254", DiagBox(1600, 300, 1900, 340))
                    )
                ),
                images = listOf(
                    DiagImageRef("frame-1.jpg", 123_456L, 1280, 576, "frame")
                )
            )
        )
    )

    @Test
    fun `a session survives a JSON round trip with every coordinate fact intact`() {
        val session = sampleSession()

        val json = gson.toJson(session)
        val restored = gson.fromJson(json, DiagSession::class.java)

        assertEquals(session.id, restored.id)
        assertEquals(1, restored.observations.size)
        val original = session.observations.first()
        val copy = restored.observations.first()

        assertEquals(original.index, copy.index)
        assertEquals(original.capturedAtMillis, copy.capturedAtMillis)
        assertEquals(original.success, copy.success)

        val space = copy.coordinateSpace!!
        assertEquals(2720, space.bitmapWidth)
        assertEquals(1224, space.bitmapHeight)
        assertEquals("window-screenshot", space.captureMethod)
        assertEquals(DiagBox(0, 100, 2720, 1324), space.windowBounds)
        assertEquals(2720, space.displayWidth)
        assertEquals(1224, space.displayHeight)
        assertEquals(1, space.displayRotation)
        assertEquals(2720, space.physicalWidth)
        assertEquals(1224, space.physicalHeight)
        assertEquals("landscape", space.orientation)
        assertEquals(320, space.densityDpi)
    }

    @Test
    fun `the panel geometry and the swipe hypothesis survive the round trip`() {
        val restored = gson.fromJson(gson.toJson(sampleSession()), DiagSession::class.java)

        val panel = restored.observations.first().listPanel!!
        assertEquals(0.55, panel.panelStartXFraction, 0.0001)
        assertEquals(0.78, panel.swipeXFraction, 0.0001)
        assertEquals(0.68, panel.swipeFromYFraction, 0.0001)
        assertEquals(0.38, panel.swipeToYFraction, 0.0001)
        assertEquals(DiagPoint(2121, 832), panel.swipeStartBitmap)
        assertEquals(DiagPoint(2121, 932), panel.swipeStartDisplay)
        assertEquals(DiagPoint(1496, 100), panel.panelStartDisplay)
        assertEquals(DiagBox(1904, 832, 2720, 1224), panel.stripRegion)
        assertEquals(listOf("wallx254"), panel.listSignature)
    }

    @Test
    fun `a missing builder crop stays null and keeps its reason`() {
        val restored = gson.fromJson(gson.toJson(sampleSession()), DiagSession::class.java)

        val face = restored.observations.first().fractions.first().face!!
        assertNull("a crop that was never written must not be invented", face.cropFile)
        val reason = face.cropUnavailableReason
        assertNotNull(reason)
        assertTrue(
            "the reason must say the crop was unavailable, was: $reason",
            reason != null && reason.contains("unavailable")
        )
    }

    @Test
    fun `the manifest never contains encoded image data`() {
        val json = gson.toJson(sampleSession())

        assertTrue("JPEG base64 marker found", !json.contains("/9j/"))
        assertTrue("PNG base64 marker found", !json.contains("iVBORw0KGgo"))
        assertTrue("data URI found", !json.contains("data:image"))
        assertTrue("base64 keyword found", !json.contains("base64"))
        // The image is referenced by file name only.
        assertTrue(json.contains("frame-1.jpg"))
        assertTrue("the manifest must stay small", json.length < 100_000)
    }

    @Test
    fun `the artifact store writes the manifest and the readme into filesDir diag`() {
        val context = RuntimeEnvironment.getApplication()
        val store = DiagArtifactStore(context, DiagStoragePolicy())
        val session = sampleSession()

        val result = store.write(session)

        assertEquals(false, result.skipped)
        assertEquals(1, result.imageCount)
        val dir = File(context.filesDir, "diag/${session.id}")
        assertTrue("the session folder must exist", dir.isDirectory)
        val manifest = File(dir, "manifest.json")
        assertTrue("manifest.json must exist", manifest.isFile)
        assertTrue("README.txt must exist", File(dir, "README.txt").isFile)
        assertEquals(manifest.absolutePath, result.manifestPath)

        val text = manifest.readText()
        assertTrue(text.contains("window-screenshot"))
        assertTrue(text.contains("2720"))
        assertTrue(!text.contains("/9j/"))
    }

    @Test
    fun `the readme states that no gesture was dispatched`() {
        val context = RuntimeEnvironment.getApplication()
        val store = DiagArtifactStore(context, DiagStoragePolicy())
        val session = sampleSession()
        store.write(session)

        val readme = File(context.filesDir, "diag/${session.id}/README.txt").readText()
        assertTrue(readme.contains("No gesture was dispatched"))
        assertTrue(readme.contains("run-as"))
    }

    @Test
    fun `old sessions are evicted so the folder stays bounded`() {
        val context = RuntimeEnvironment.getApplication()
        val store = DiagArtifactStore(context, DiagStoragePolicy(maxSessions = 2))
        val ids = listOf("diag-20260101-000000-001", "diag-20260101-000001-002", "diag-20260101-000002-003")
        for (id in ids) {
            store.write(sampleSession().copy(id = id))
        }

        val remaining = store.listSessions().map { it.name }
        assertEquals(2, remaining.size)
        assertTrue("the newest session must survive", remaining.contains(ids.last()))
        assertTrue("the oldest session must be evicted", !remaining.contains(ids.first()))
    }
}
