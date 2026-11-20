package com.clahbot.diag

import android.content.Context
import android.graphics.Bitmap
import com.clahbot.game.GameScreenEngine
import com.clahbot.ocr.BitmapBuilderFaceSampler
import com.clahbot.ocr.BuilderFaceSearch
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.results.AppResultsReader
import com.clahbot.service.ClahAccessibilityService
import com.clahbot.walls.AutoWallsDevice
import com.clahbot.walls.AutoWallsScan
import com.clahbot.walls.BuilderDetection
import com.clahbot.walls.WallDiscovery
import com.clahbot.walls.WallListTraversal
import com.clahbot.walls.WallMenu
import java.io.File

/**
 * The real capture: one frame, one analysis, one evidence record.
 *
 * This class reads the screen and records what was seen. It has no gesture,
 * tap, scroll or upgrade method, it never touches the shared gesture
 * authority, and it is not allowed to call the wall runtime. When a capture
 * cannot be trusted it returns a failed observation with a reason — it never
 * tries to "fix" the screen by touching it.
 */
class AndroidDiagObservationSource(
    private val sessionDir: File,
    private val policy: DiagStoragePolicy,
    private val engine: GameScreenEngine,
    private val reader: AppResultsReader,
    private val context: Context,
    private val imagesEnabled: Boolean,
    private val encoder: DiagImageEncoder = DiagImageEncoder(policy),
    private val foreground: () -> String? = { ClahAccessibilityService.currentForegroundPackage() }
) : DiagObservationSource {

    private var imageCount = 0
    private var imageBytes = 0L

    override suspend fun observe(index: Int): DiagObservation {
        val pkg = foreground()
        val stamp = System.currentTimeMillis()
        if (pkg != AutoWallsScan.GAME_PACKAGE) {
            return DiagObservation(
                index = index,
                capturedAtMillis = stamp,
                success = false,
                failureReason = "game not in foreground (foreground=${pkg ?: "unknown"})",
                foregroundPackage = pkg
            )
        }

        val frame = ClahAccessibilityService.captureGameFrame()
        if (frame == null) {
            return DiagObservation(
                index = index,
                capturedAtMillis = stamp,
                success = false,
                failureReason = "captureGameFrame returned no frame",
                foregroundPackage = pkg
            )
        }

        val bitmap = frame.bitmap
        val notes = ArrayList<String>()
        val images = ArrayList<DiagImageRef>()
        val windowBox = frame.windowBounds?.let { DiagBox(it.left, it.top, it.right, it.bottom) }
        val display = DiagDisplayInfo.capture(context)
        val space = DiagCoordinateSpace(
            bitmapWidth = bitmap.width,
            bitmapHeight = bitmap.height,
            captureMethod = if (windowBox != null) "window-screenshot" else "display-masked",
            windowBounds = windowBox,
            displayWidth = display.width,
            displayHeight = display.height,
            displayRotation = display.rotation,
            physicalWidth = display.physicalWidth,
            physicalHeight = display.physicalHeight,
            orientation = display.orientation,
            densityDpi = display.densityDpi
        )

        // The full frame is saved first: if the OCR pass fails, the pixels are
        // still the evidence the user needs.
        saveImage(
            bitmap,
            DiagBox(0, 0, bitmap.width, bitmap.height),
            "frame-$index.jpg",
            "frame",
            images,
            notes
        )

        val page = try {
            reader.page(bitmap)
        } catch (e: Throwable) {
            notes += "ocr exception: ${e.javaClass.simpleName}"
            null
        }
        if (page == null) {
            return DiagObservation(
                index = index,
                capturedAtMillis = stamp,
                success = false,
                failureReason = "OCR pass failed on the captured frame",
                foregroundPackage = pkg,
                coordinateSpace = space,
                images = images,
                notes = notes
            )
        }

        val lines = page.lines.map { it.toDiagLine() }
        val strip = WallDiscovery.builderStripRegion(bitmap.width, bitmap.height)
        val stripBox = DiagBox(strip.left, strip.top, strip.right, strip.bottom)
        val fractions = withFaces(index, bitmap, page.lines, stripBox, images, notes)

        val observation = engine.inspect(bitmap, page, pkg)
        val screenState = DiagScreenStateEvidence.describe(observation, lines)

        // What the PRODUCTION detector decided on this frame. Recorded, never
        // changed: the diagnostic exists to compare the decision with the pixels.
        val productionSampler = BitmapBuilderFaceSampler(bitmap)
        val reading = BuilderDetection.detect(page.lines, bitmap.width, bitmap.height) { box ->
            productionSampler.classify(box)
        }

        val menu = WallMenu.inspect(page.lines, bitmap.height)
        val signature = WallMenu.listSignature(page.lines, bitmap.height)
        val swipeStart = DiagPoint(
            (bitmap.width * AutoWallsDevice.SCROLL_X_FRACTION).toInt(),
            (bitmap.height * AutoWallsDevice.SCROLL_FROM_FRACTION).toInt()
        )
        val panelStart = DiagCoordinateMapper.fractionToDisplay(
            AutoWallsDevice.LIST_PANEL_LEFT_FRACTION.toDouble(),
            0.0,
            bitmap.width,
            bitmap.height,
            windowBox
        )
        // Round 3.5 Stage D: record the geometry the scanner now actually uses
        // — the panel measured from this frame's header box and the arc derived
        // from it — next to the legacy fractions, so the manifest shows both
        // and the swipe can be checked against the pixels it travelled over.
        val measuredPanel = WallListTraversal.measurePanel(page.lines, bitmap.width, bitmap.height)
        val measuredArc = WallListTraversal.swipeArc(measuredPanel, bitmap.width, bitmap.height)
        val listPanel = DiagListPanel(
            headerDetected = menu.headerDetected,
            scanEnabled = menu.scanEnabled,
            reason = menu.reason,
            listTop = menu.listTop,
            listBottom = menu.listBottom,
            headerDetail = menu.headerDetail,
            stripRegion = stripBox,
            listSignature = signature,
            panelStartXFraction = AutoWallsDevice.LIST_PANEL_LEFT_FRACTION.toDouble(),
            swipeXFraction = AutoWallsDevice.SCROLL_X_FRACTION.toDouble(),
            swipeFromYFraction = AutoWallsDevice.SCROLL_FROM_FRACTION.toDouble(),
            swipeToYFraction = AutoWallsDevice.SCROLL_TO_FRACTION.toDouble(),
            swipeStartBitmap = swipeStart,
            swipeStartDisplay = DiagCoordinateMapper.bitmapToDisplay(
                swipeStart.x,
                swipeStart.y,
                bitmap.width,
                bitmap.height,
                windowBox
            ),
            panelStartDisplay = panelStart,
            panelLeftX = measuredPanel?.leftX,
            panelRightX = measuredPanel?.rightX,
            measuredSwipeFrom = DiagPoint(measuredArc.x, measuredArc.fromY),
            measuredSwipeTo = DiagPoint(measuredArc.x, measuredArc.toY),
            measuredPanel = measuredPanel?.let {
                DiagBox(it.leftX, it.listTop, it.rightX, it.listBottom)
            },
            anchors = lines.filter { WALL_TITLE.matches(it.normalized) }
        )

        saveImage(bitmap, stripBox, "strip-$index.jpg", "builder-strip", images, notes)
        saveImage(
            bitmap,
            DiagBox(
                (bitmap.width * AutoWallsDevice.LIST_PANEL_LEFT_FRACTION).toInt(),
                0,
                bitmap.width,
                bitmap.height
            ),
            "panel-$index.jpg",
            "list-panel",
            images,
            notes
        )

        return DiagObservation(
            index = index,
            capturedAtMillis = stamp,
            success = true,
            failureReason = null,
            foregroundPackage = pkg,
            coordinateSpace = space,
            ocrLines = lines,
            fractions = fractions,
            productionBuilderReading = reading.describe() +
                " | status=${reading.status} free=${reading.freeBuilders} " +
                "total=${reading.totalBuilders} busy=${reading.busyBuilders} " +
                "goblin=${reading.goblinBuilderOffer}/${reading.goblinOfferKnown} " +
                "face=${reading.face} confidence=${reading.confidence}",
            screenState = screenState,
            listPanel = listPanel,
            images = images,
            notes = notes
        )
    }

    /**
     * Runs the production face classifier over EVERY fraction candidate, not
     * only the one the detector picked, and saves the icon above each badge.
     */
    private fun withFaces(
        index: Int,
        bitmap: Bitmap,
        lines: List<OcrLine>,
        stripBox: DiagBox,
        images: ArrayList<DiagImageRef>,
        notes: ArrayList<String>
    ): List<DiagFractionCandidate> {
        val sampler = BitmapBuilderFaceSampler(bitmap)
        val candidates = DiagFractionScanner.scan(lines, bitmap.width, bitmap.height, stripBox)
        return candidates.mapIndexed { position, candidate ->
            val box = candidate.box
            if (box == null) {
                return@mapIndexed candidate.copy(
                    face = DiagFaceSample(
                        badgeLabel = candidate.rawText,
                        kind = null,
                        normalScore = 0f,
                        goblinScore = 0f,
                        labScore = 0f,
                        margin = 0f,
                        decisive = false,
                        geometry = "",
                        cropFile = null,
                        cropUnavailableReason = "no OCR box for this fraction"
                    )
                )
            }
            val kind = sampler.classify(OcrBox(box.left, box.top, box.right, box.bottom))
            val scores = sampler.lastScores
            val sample = DiagFaceSample(
                badgeLabel = candidate.rawText,
                kind = kind?.name,
                normalScore = scores?.normal ?: 0f,
                goblinScore = scores?.goblin ?: 0f,
                labScore = scores?.lab ?: 0f,
                margin = scores?.margin ?: 0f,
                decisive = scores?.isDecisive ?: false,
                geometry = sampler.lastGeometry,
                cropFile = null,
                cropUnavailableReason = null
            )
            val crop = saveImage(
                bitmap,
                faceRegion(box),
                "face-$index-$position.jpg",
                "face-$position",
                images,
                notes
            )
            candidate.copy(
                face = sample.copy(
                    cropFile = crop?.name,
                    cropUnavailableReason = if (crop != null) {
                        null
                    } else {
                        "face crop unavailable (outside the frame or over the storage budget)"
                    }
                )
            )
        }
    }

    /**
     * A generous window around the icon above a badge. It is wider than the
     * search window the matcher uses on purpose: the crop is evidence for a
     * human, not a second classifier input.
     */
    private fun faceRegion(badge: DiagBox): DiagBox {
        val side = (badge.height * BuilderFaceSearch.FACE_SIDE_FACTOR * BuilderFaceSearch.MAX_SCALE).toInt()
        val search = (badge.height * BuilderFaceSearch.FACE_SIDE_FACTOR * BuilderFaceSearch.SEARCH_FRACTION).toInt()
        return DiagBox(
            badge.centerX - side - search,
            badge.top - side - search,
            badge.centerX + side + search,
            badge.bottom + search
        )
    }

    /**
     * Writes one image if image saving is on and the session budget allows it.
     * A refused image is deleted again and recorded as a note: the evidence
     * file must never claim an image that is not on disk.
     */
    private fun saveImage(
        bitmap: Bitmap,
        region: DiagBox,
        name: String,
        label: String,
        images: ArrayList<DiagImageRef>,
        notes: ArrayList<String>
    ): DiagImageRef? {
        if (!imagesEnabled) return null
        val ref = encoder.encode(bitmap, region, name, sessionDir)
        if (ref == null) {
            notes += "$label crop unavailable"
            return null
        }
        if (!policy.acceptsImage(ref.bytes, imageCount, imageBytes)) {
            File(sessionDir, name).delete()
            notes += "$label image skipped: over the session storage budget"
            return null
        }
        imageCount++
        imageBytes += ref.bytes
        images += ref
        return ref
    }

    private fun OcrLine.toDiagLine(): DiagOcrLine = DiagOcrLine(
        text = text,
        normalized = normalize(text),
        box = box?.let { DiagBox(it.left, it.top, it.right, it.bottom) }
    )

    private fun normalize(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    companion object {
        /** The same strict wall-title shape the list detector anchors on. */
        private val WALL_TITLE = Regex("^wa[l1i]{1,3}x(\\d{1,4})$")
    }
}
