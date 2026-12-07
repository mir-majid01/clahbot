package com.clahbot.walls

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.clahbot.data.AppEventLog
import com.clahbot.game.GameInput
import com.clahbot.game.GameScreenEngine
import com.clahbot.game.ScreenBox
import com.clahbot.gesture.CancelToken
import com.clahbot.gesture.GestureAuthority
import com.clahbot.gesture.GestureCommand
import com.clahbot.gesture.GesturePriority
import com.clahbot.gesture.GestureResult
import com.clahbot.gesture.ScreenOwnership
import com.clahbot.ocr.BitmapBuilderFaceSampler
import com.clahbot.ocr.BitmapIconColorSampler
import com.clahbot.results.AppResultsReader
import com.clahbot.results.ScreenHash
import com.clahbot.service.ClahAccessibilityService
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * The real Android [WallDevice]: it connects the JVM-proven Auto Walls 2.0
 * pipeline to the shared capture/OCR/classify pass, the accessibility gesture
 * dispatcher (through [GestureAuthority]) and a list scroll. This is the only
 * untested glue — every stage above it is unit-tested against a fake device,
 * and this class makes no decisions of its own.
 *
 * Production keeps [AutoWallsConfig.allowTapping] false, so the machine stops at
 * SAFETY_BLOCKED before any tap. [observe] is safe to run, but [tap] and [scroll]
 * are only reached once the user enables tapping in the controller and the
 * OCR quality has been device-verified; the [AutoWallsRuntime.run] loop is
 * wired only to the trigger boundary with the gate held around it.
 */
class AutoWallsDevice(
    private val engine: GameScreenEngine,
    private val reader: AppResultsReader,
    /**
     * Mandatory since Round 3.5 (conflict C4a): every gesture this device
     * dispatches goes through the ONE GestureAuthority. Callers pass
     * `GestureAuthority.shared()`. The old nullable form silently fell back
     * to a direct accessibility dispatch for scan swipes when no authority
     * was wired — that bypass no longer exists.
     */
    private val gestureAuthority: GestureAuthority,
    private val sessionId: Long = 0L,
    /**
     * Round 4.4 Stage 1: the active imported village's quantity→level map. The
     * live wall list has no level badge, so a level may only come from the
     * row's `x N` quantity. Null means no profile is active and the legacy
     * badge heuristic applies (tests / profile-less callers).
     */
    private val wallLevelResolver: ((Int) -> Int?)? = null
) : WallDevice {

    /** The frame the last [observe] produced; taps map through its window bounds. */
    private var lastFrame: ClahAccessibilityService.GameFrame? = null

    /**
     * Session id every wall-transaction gesture is dispatched under.
     *
     * Callers may pass 0 when they do not care (the controller does), but the
     * one-shot selection/confirmation grants are keyed by a NON-ZERO session, so
     * the device substitutes a stable per-instance id. It is constant for the
     * life of this device, which is exactly one upgrade attempt.
     *
     * It is public so the owner of an approved run can release THIS session's
     * transaction and grants without touching another surface's gestures.
     */
    val gestureSessionId: Long =
        sessionId.takeIf { it != 0L } ?: DEFAULT_WALL_SESSION_ID

    /** Stable transaction id shared by every wall-upgrade gesture in this upgrade. */
    private val wallTxnId: Long = sessionId

    /** True once startWallTxn has been called for this upgrade. */
    private var txnStarted = false

    /** Monotonic transaction id for the read-only scan swipes. */
    private var swipeTransactionId = 0L

    /** Id of the scan that owns the screen right now (0 when idle). */
    override var scanOwnerId: Long = 0L

    /** Monotonic capture counter for the timing and provenance log. */
    private var captureIndex = 0L

    /** Digest and timestamp of the most recent raw frame capture, to ensure distinct samples. */
    private var lastRawDigest: Long = 0L
    private var lastRawCapturedAt: Long = 0L

    /**
     * Region-aware OCR cache (Part D). Stores independent fingerprints, OCR lines
     * and validation metadata for wall list, resource bar, builder strip and
     * screen identity so an unchanged list never keeps stale balances or
     * builder counts alive across frames.
     */
    private var regionOcrCache: RegionOcrCache? = null

    private data class RegionOcrCache(
        val regions: Map<WallFrameFingerprint.RegionId, CachedRegion>,
        val fullLines: List<com.clahbot.ocr.OcrLine>,
        val observation: com.clahbot.game.ScreenObservation,
        val hadReadableResources: Boolean,
        val hadReadableBuilder: Boolean,
        val capturedAtMillis: Long,
        val screenshotId: Long,
        val screenshotDigest: Long
    )

    private data class CachedRegion(
        val fingerprint: IntArray,
        val lines: List<com.clahbot.ocr.OcrLine>,
        val meta: WallFrameFingerprint.RegionCacheMeta
    )

    private val gameInput = GameInput(gestureAuthority, gestureSessionId)

    override suspend fun observe(): WallFrame? = observeInternal(freshVerification = false)

    override suspend fun observeAgain(): WallFrame? = observeInternal(freshVerification = true)

    private suspend fun observeInternal(freshVerification: Boolean): WallFrame? {
        captureIndex++
        val capId = captureIndex
        val requestedAt = System.currentTimeMillis()
        AppEventLog.log(
            "auto-walls-timing capture-requested index=$capId fresh=$freshVerification at=$requestedAt"
        )
        var frame = ClahAccessibilityService.captureGameFrame() ?: return null
        var digest = computeBitmapDigest(frame.bitmap)
        if (freshVerification && digest == lastRawDigest && frame.capturedAtMillis == lastRawCapturedAt) {
            delay(FRESH_RECAPTURE_WAIT_MS)
            ClahAccessibilityService.captureGameFrame()?.let { refreshed ->
                frame = refreshed
                digest = computeBitmapDigest(refreshed.bitmap)
            }
        }
        lastRawDigest = digest
        lastRawCapturedAt = frame.capturedAtMillis
        lastFrame = frame

        val w = frame.bitmap.width
        val h = frame.bitmap.height
        val nowMs = frame.capturedAtMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
        val regionFps = WallFrameFingerprint.REGIONS.mapValues { (_, spec) ->
            sampleRegionFingerprint(frame.bitmap, spec)
        }

        val cached = if (!freshVerification) regionOcrCache else null
        if (cached != null) {
            val wallHit = isRegionCacheValid(
                cached, WallFrameFingerprint.RegionId.WALL_LIST,
                regionFps[WallFrameFingerprint.RegionId.WALL_LIST], nowMs,
                allowReuse = cached.fullLines.isNotEmpty()
            )
            val idHit = isRegionCacheValid(
                cached, WallFrameFingerprint.RegionId.SCREEN_IDENTITY,
                regionFps[WallFrameFingerprint.RegionId.SCREEN_IDENTITY], nowMs,
                allowReuse = cached.fullLines.isNotEmpty()
            )
            val resHit = isRegionCacheValid(
                cached, WallFrameFingerprint.RegionId.RESOURCE_BAR,
                regionFps[WallFrameFingerprint.RegionId.RESOURCE_BAR], nowMs,
                allowReuse = cached.hadReadableResources
            )
            val builderHit = isRegionCacheValid(
                cached, WallFrameFingerprint.RegionId.BUILDER_STRIP,
                regionFps[WallFrameFingerprint.RegionId.BUILDER_STRIP], nowMs,
                allowReuse = cached.hadReadableBuilder
            )

            val sampler = BitmapIconColorSampler(frame.bitmap)
            val faceSampler = BitmapBuilderFaceSampler(frame.bitmap)

            if (wallHit && idHit && resHit && builderHit) {
                val reused = buildWallFrame(
                    observation = cached.observation,
                    lines = cached.fullLines,
                    bitmap = frame.bitmap,
                    capturedAtMillis = nowMs,
                    captureId = capId,
                    fromCache = true,
                    cachedRegions = setOf("WALL_LIST", "SCREEN_IDENTITY", "RESOURCE_BAR", "BUILDER_STRIP"),
                    screenshotDigest = digest,
                    sampler = sampler,
                    faceSampler = faceSampler
                )
                AppEventLog.log(
                    "auto-walls-timing capture-reused index=$capId regions=[ALL] " +
                        "ageMs=${nowMs - cached.capturedAtMillis} lines=${reused.lines.size} ocrMs=0"
                )
                return reused
            }

            // Partial region cache hit: list and identity stayed static while HUD
            // counters and/or builder strip changed; only re-OCR changed regions.
            if (wallHit && idHit) {
                val startedAt = System.currentTimeMillis()
                val panelLeft = WallDiscovery.panelLeftBound(cached.fullLines, w, h)
                val dividerYs = detectCardDividerYs(frame.bitmap, panelLeft)
                val cachedListOnly = cached.fullLines.filter { line ->
                    val box = line.box ?: return@filter false
                    val inRes = boxInRegion(box, w, h, WallFrameFingerprint.REGIONS.getValue(WallFrameFingerprint.RegionId.RESOURCE_BAR))
                    val inBld = boxInRegion(box, w, h, WallFrameFingerprint.REGIONS.getValue(WallFrameFingerprint.RegionId.BUILDER_STRIP))
                    (!inRes || resHit) && (!inBld || builderHit)
                }.toMutableList()
                if (!resHit) {
                    val resSpec = WallFrameFingerprint.REGIONS.getValue(WallFrameFingerprint.RegionId.RESOURCE_BAR)
                    cachedListOnly += readRegionLines(frame.bitmap, regionBox(w, h, resSpec), scale = 2)
                }
                if (!builderHit) {
                    val bldSpec = WallFrameFingerprint.REGIONS.getValue(WallFrameFingerprint.RegionId.BUILDER_STRIP)
                    cachedListOnly += readRegionLines(frame.bitmap, regionBox(w, h, bldSpec), scale = REREAD_SCALE)
                }
                val ocrElapsed = System.currentTimeMillis() - startedAt
                val observation = engine.inspect(
                    frame.bitmap,
                    com.clahbot.ocr.OcrPage(w, h, cachedListOnly),
                    ClahAccessibilityService.currentForegroundPackage()
                )
                val wallFrame = buildWallFrame(
                    observation = observation,
                    lines = cachedListOnly,
                    bitmap = frame.bitmap,
                    capturedAtMillis = nowMs,
                    captureId = capId,
                    fromCache = true,
                    cachedRegions = buildSet {
                        add("WALL_LIST")
                        add("SCREEN_IDENTITY")
                        if (resHit) add("RESOURCE_BAR")
                        if (builderHit) add("BUILDER_STRIP")
                    },
                    screenshotDigest = digest,
                    sampler = sampler,
                    faceSampler = faceSampler,
                    dividerYs = dividerYs
                )
                val counters = wallFrame.counters()
                val builder = BuilderDetection.detect(cachedListOnly, w, h, wallFrame.builderFaceAt)
                regionOcrCache = storeRegionCache(
                    regionFps, cachedListOnly, observation, nowMs, capId, digest, w, h,
                    hadResources = counters.gold != null && counters.elixir != null,
                    hadBuilder = builder.status != BuilderDetection.Status.UNCERTAIN
                )
                AppEventLog.log(
                    "auto-walls-timing partial-cache index=$capId resHit=$resHit builderHit=$builderHit " +
                        "lines=${cachedListOnly.size} ocrMs=$ocrElapsed"
                )
                return wallFrame
            }
        }

        val startedAt = System.currentTimeMillis()
        val page = runCatching { reader.page(frame.bitmap) }.getOrNull() ?: return null
        val observation = engine.inspect(
            frame.bitmap,
            page,
            ClahAccessibilityService.currentForegroundPackage()
        )
        val sampler = BitmapIconColorSampler(frame.bitmap)
        val faceSampler = BitmapBuilderFaceSampler(frame.bitmap)
        val reusableStripLines = if (cached != null && isRegionCacheValid(
                cached, WallFrameFingerprint.RegionId.BUILDER_STRIP,
                regionFps[WallFrameFingerprint.RegionId.BUILDER_STRIP], nowMs,
                allowReuse = cached.hadReadableBuilder
            )
        ) {
            cached.regions[WallFrameFingerprint.RegionId.BUILDER_STRIP]?.lines.orEmpty()
        } else {
            emptyList()
        }
        val lines = enrichLines(
            frame.bitmap, page.lines, sampler, wallLevelResolver, reusableStripLines
        )
        val panelLeft = WallDiscovery.panelLeftBound(lines, w, h)
        val dividerYs = detectCardDividerYs(frame.bitmap, panelLeft)
        val wallFrame = buildWallFrame(
            observation = observation,
            lines = lines,
            bitmap = frame.bitmap,
            capturedAtMillis = nowMs,
            captureId = capId,
            fromCache = false,
            cachedRegions = emptySet(),
            screenshotDigest = digest,
            sampler = sampler,
            faceSampler = faceSampler,
            dividerYs = dividerYs
        )
        val ocrElapsed = System.currentTimeMillis() - startedAt
        if (!freshVerification) {
            val counters = wallFrame.counters()
            val builder = BuilderDetection.detect(lines, w, h, wallFrame.builderFaceAt)
            regionOcrCache = storeRegionCache(
                regionFps, lines, observation, nowMs, capId, digest, w, h,
                hadResources = counters.gold != null && counters.elixir != null,
                hadBuilder = builder.status != BuilderDetection.Status.UNCERTAIN
            )
        }
        AppEventLog.log(
            "auto-walls-2.0 observe frame=${w}x${h} fresh=$freshVerification " +
                "lines=${page.lines.size}->${lines.size} ocrMs=$ocrElapsed"
        )
        AppEventLog.log(
            "auto-walls-timing capture-completed index=$capId fresh=$freshVerification " +
                "at=${System.currentTimeMillis()} captureToOcrMs=${startedAt - requestedAt} " +
                "ocrMs=$ocrElapsed"
        )
        return wallFrame
    }

    private fun currencyClassifier(sampler: BitmapIconColorSampler): (com.clahbot.ocr.OcrBox) -> String? = { box ->
        when (sampler.classify(box)) {
            com.clahbot.ocr.ResourceKind.GOLD -> "gold"
            com.clahbot.ocr.ResourceKind.ELIXIR -> "elixir"
            com.clahbot.ocr.ResourceKind.DARK -> "dark"
            null -> null
        }
    }

    private fun buildWallFrame(
        observation: com.clahbot.game.ScreenObservation,
        lines: List<com.clahbot.ocr.OcrLine>,
        bitmap: Bitmap,
        capturedAtMillis: Long,
        captureId: Long,
        fromCache: Boolean,
        cachedRegions: Set<String>,
        screenshotDigest: Long,
        sampler: BitmapIconColorSampler,
        faceSampler: BitmapBuilderFaceSampler,
        dividerYs: List<Int>? = null
    ): WallFrame {
        val w = bitmap.width
        val h = bitmap.height
        val wf = WallFrame(
            observation = observation,
            lines = lines,
            width = w,
            height = h,
            capturedAtMillis = capturedAtMillis,
            classify = { box -> sampler.classify(box) },
        )
        wf.captureId = captureId
        wf.fromCache = fromCache
        wf.cachedRegions = cachedRegions
        wf.screenshotDigest = screenshotDigest
        wf.builderFaceAt = { box -> faceSampler.classify(box) }
        wf.builderFaceDetail = { faceSampler.diagnostic() }
        wf.wallLevelResolver = wallLevelResolver
        wf.cardDividerYs = dividerYs ?: detectCardDividerYs(bitmap, WallDiscovery.panelLeftBound(lines, w, h))
        wf.visualProfile = { panelProfile(bitmap) }
        return wf
    }

    private fun isRegionCacheValid(
        cache: RegionOcrCache,
        regionId: WallFrameFingerprint.RegionId,
        currentFp: IntArray?,
        nowMs: Long,
        allowReuse: Boolean
    ): Boolean {
        if (!allowReuse || currentFp == null) return false
        val cachedRegion = cache.regions[regionId] ?: return false
        if (!cachedRegion.meta.authorizationEligible || !cachedRegion.meta.isFresh(nowMs)) return false
        return WallFrameFingerprint.sameRegion(regionId, cachedRegion.fingerprint, currentFp)
    }

    private fun storeRegionCache(
        regionFps: Map<WallFrameFingerprint.RegionId, IntArray>,
        lines: List<com.clahbot.ocr.OcrLine>,
        observation: com.clahbot.game.ScreenObservation,
        capturedAtMillis: Long,
        screenshotId: Long,
        screenshotDigest: Long,
        frameWidth: Int,
        frameHeight: Int,
        hadResources: Boolean,
        hadBuilder: Boolean
    ): RegionOcrCache {
        val cachedRegions = regionFps.mapValues { (id, fp) ->
            val spec = WallFrameFingerprint.REGIONS.getValue(id)
            val regionLines = lines.filter { line ->
                val box = line.box ?: return@filter false
                boxInRegion(box, frameWidth, frameHeight, spec)
            }
            val eligible = when (id) {
                WallFrameFingerprint.RegionId.RESOURCE_BAR -> hadResources
                WallFrameFingerprint.RegionId.BUILDER_STRIP -> hadBuilder
                else -> lines.isNotEmpty()
            }
            CachedRegion(
                fingerprint = fp,
                lines = regionLines,
                meta = WallFrameFingerprint.RegionCacheMeta(
                    capturedAtMillis = capturedAtMillis,
                    region = id,
                    screenshotId = screenshotId,
                    confidence = observation.confidence,
                    maxAgeMs = spec.maxCacheAgeMs,
                    authorizationEligible = eligible
                )
            )
        }
        return RegionOcrCache(
            regions = cachedRegions,
            fullLines = lines,
            observation = observation,
            hadReadableResources = hadResources,
            hadReadableBuilder = hadBuilder,
            capturedAtMillis = capturedAtMillis,
            screenshotId = screenshotId,
            screenshotDigest = screenshotDigest
        )
    }

    private fun sampleRegionFingerprint(
        bitmap: Bitmap,
        spec: WallFrameFingerprint.RegionSpec
    ): IntArray = Companion.sampleRegionFingerprint(bitmap, spec)

    private fun computeBitmapDigest(bitmap: Bitmap): Long {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0L
        var hash = -3750763034362895579L
        val cols = 16
        val rows = 8
        for (ry in 0 until rows) {
            val y = ((ry + 0.5f) * h / rows).toInt().coerceIn(0, h - 1)
            for (rx in 0 until cols) {
                val x = ((rx + 0.5f) * w / cols).toInt().coerceIn(0, w - 1)
                val px = runCatching { bitmap.getPixel(x, y) }.getOrDefault(0)
                hash = (hash xor px.toLong()) * 1099511628211L
            }
        }
        return hash
    }

    private fun regionBox(
        w: Int,
        h: Int,
        spec: WallFrameFingerprint.RegionSpec
    ): com.clahbot.ocr.OcrBox = com.clahbot.ocr.OcrBox(
        (w * spec.leftFraction).toInt().coerceIn(0, (w - 1).coerceAtLeast(0)),
        (h * spec.topFraction).toInt().coerceIn(0, (h - 1).coerceAtLeast(0)),
        (w * spec.rightFraction).toInt().coerceIn(1, w),
        (h * spec.bottomFraction).toInt().coerceIn(1, h)
    )

    private fun boxInRegion(
        box: com.clahbot.ocr.OcrBox,
        w: Int,
        h: Int,
        spec: WallFrameFingerprint.RegionSpec
    ): Boolean {
        if (w <= 0 || h <= 0) return false
        val r = regionBox(w, h, spec)
        return box.centerX in r.left..r.right && box.centerY in r.top..r.bottom
    }

    override suspend fun fingerprint(): IntArray? {
        val frame = ClahAccessibilityService.captureGameFrame() ?: return null
        lastFrame = frame
        return sampleFingerprint(frame.bitmap)
    }

    /**
     * Round 4.3 Stage 2: downsample the frame to the fingerprint grid and keep
     * one mean-luminance value per cell. This is the only extra bitmap work the
     * reuse check adds, and it is far cheaper than a second OCR pass.
     */
    private fun sampleFingerprint(bitmap: Bitmap): IntArray {
        val width = WallFrameFingerprint.GRID_WIDTH
        val height = WallFrameFingerprint.GRID_HEIGHT
        val small = Bitmap.createScaledBitmap(bitmap, width, height, true)
        val pixels = IntArray(width * height)
        small.getPixels(pixels, 0, width, 0, 0, width, height)
        val result = IntArray(pixels.size)
        for (index in pixels.indices) {
            val pixel = pixels[index]
            val red = (pixel shr 16) and 0xFF
            val green = (pixel shr 8) and 0xFF
            val blue = pixel and 0xFF
            result[index] = (red * 299 + green * 587 + blue * 114) / 1000
        }
        if (small !== bitmap) small.recycle()
        return result
    }

    /**
     * Adds the lines of the targeted re-reads to the full-frame OCR lines.
     *
     * Two regions are re-read because ML Kit misses them on a whole-frame pass:
     *  - a wall row's level badge and price, so a visible `Wall x 12` row can
     *    actually reach IDENTIFIED instead of sitting at "level missing";
     *  - the builder strip, when fewer than two `free/total` badges were read,
     *    because a missed left-most badge made the list view report the
     *    laboratory's `1/1` as the builder count.
     *
     * Every re-read is logged with the region, the raw text and whether it
     * helped. Nothing is guessed: a region that still yields no digits adds no
     * line, so the row stays UNCERTAIN.
     */
    private suspend fun enrichLines(
        bitmap: android.graphics.Bitmap,
        lines: List<com.clahbot.ocr.OcrLine>,
        sampler: BitmapIconColorSampler,
        levelForQuantity: ((Int) -> Int?)? = null,
        reusableStripLines: List<com.clahbot.ocr.OcrLine> = emptyList()
    ): List<com.clahbot.ocr.OcrLine> {
        if (lines.isEmpty()) return lines
        val suppressedFullLines = HashSet<com.clahbot.ocr.OcrLine>()
        val extra = ArrayList<com.clahbot.ocr.OcrLine>()
        val currencyAt = currencyClassifier(sampler)
        val panelLeft = WallDiscovery.panelLeftBound(lines, bitmap.width, bitmap.height)
        val dividerYs = detectCardDividerYs(bitmap, panelLeft)
        val gaps = runCatching {
            WallDiscovery.incompleteRows(
                lines = lines,
                frameHeight = bitmap.height,
                levelForQuantity = levelForQuantity,
                frameWidth = bitmap.width,
                cardDividerYs = dividerYs,
                currencyAt = currencyAt
            )
        }.getOrElse { emptyList() }
        val verifiedLevelTitles = HashSet<String>()
        for (gap in gaps.take(MAX_FIELD_REREADS)) {
            if (gap.needLevel) {
                val region = WallDiscovery.levelBadgeRegion(gap.titleBox, panelLeft)
                val level = readCrispBadgeLevel(bitmap, region) ?: firstSmallNumber(readRegionText(bitmap, region))
                AppEventLog.log(
                    "auto-walls-2.0 reread level row=\"${gap.title}\" region=${region.format()} " +
                        "-> ${level ?: "none"}"
                )
                if (level != null) {
                    extra += com.clahbot.ocr.OcrLine(level.toString(), region, emptyList())
                    verifiedLevelTitles += gap.title
                }
            }
            if (gap.needPrice) {
                val region = WallDiscovery.priceRegion(gap.titleBox, bitmap.width)
                val text = readRegionText(bitmap, region)
                AppEventLog.log(
                    "auto-walls-2.0 reread price row=\"${gap.title}\" region=${region.format()} " +
                        "raw=\"${text ?: "-"}\""
                )
                if (!text.isNullOrBlank()) {
                    extra += com.clahbot.ocr.OcrLine(text, region, emptyList())
                }
            }
        }
        // Verify full-frame badge numerals via a 4x crisp white-glyph badge crop so
        // blurry 1x `16` digits never slip through as `18` (observed in real scans).
        val badgeTargets = runCatching {
            WallDiscovery.badgeVerifyTargets(
                lines = lines,
                frameHeight = bitmap.height,
                levelForQuantity = levelForQuantity,
                frameWidth = bitmap.width,
                cardDividerYs = dividerYs,
                currencyAt = currencyAt
            )
        }.getOrElse { emptyList() }
        for (target in badgeTargets.take(MAX_FIELD_REREADS)) {
            if (target.title in verifiedLevelTitles) continue
            val fullLevel = target.fullFrameLevel ?: continue
            val region = WallDiscovery.levelBadgeRegion(target.titleBox, panelLeft)
            val cropLevel = readCrispBadgeLevel(bitmap, region)
            if (cropLevel != null && cropLevel != fullLevel) {
                AppEventLog.log(
                    "auto-walls-2.0 badge-verify row=\"${target.title}\" raw1x=$fullLevel " +
                        "crop4x=$cropLevel region=${region.format()}"
                )
                target.fullFrameLevelLine?.let { suppressedFullLines += it }
                extra += com.clahbot.ocr.OcrLine(cropLevel.toString(), region, emptyList())
            }
        }

        // Builder strip: trigger the 3x upscaled strip re-read whenever the full-frame
        // pass missed a regular builder fraction (e.g. `0/5`), even if `0/1` + `0/1`
        // lab/pet badges already gave two fractions, or when fewer than 2 fractions read.
        // If BUILDER_STRIP pixel fingerprint was verified unchanged within cache TTL,
        // reuse its cached strip lines instead of burning an extra ML Kit pass per swipe.
        val strip = WallDiscovery.builderStripRegion(bitmap.width, bitmap.height)
        val stripFractions = lines.count { line ->
            val box = line.box ?: return@count false
            box.centerX >= strip.left && box.centerY >= strip.top &&
                FRACTION.containsMatchIn(line.text)
        }
        val hasBuilderFraction = BuilderDetection.hasRegularStripFraction(
            lines, bitmap.width, bitmap.height
        )
        if (!hasBuilderFraction || stripFractions < MIN_STRIP_FRACTIONS) {
            val cachedHasBuilder = reusableStripLines.isNotEmpty() &&
                BuilderDetection.hasRegularStripFraction(
                    reusableStripLines, bitmap.width, bitmap.height
                )
            if (cachedHasBuilder) {
                extra += reusableStripLines
            } else {
                val reread = readRegionLines(bitmap, strip)
                AppEventLog.log(
                    "auto-walls-2.0 reread builder-strip region=${strip.format()} " +
                        "fullFrameFractions=$stripFractions hasBuilder=$hasBuilderFraction " +
                        "rereadLines=${reread.size} " +
                        "text=[${reread.joinToString(" | ") { it.text }}]"
                )
                extra += reread
            }
        }
        if (extra.isEmpty() && suppressedFullLines.isEmpty()) return lines
        AppEventLog.log("auto-walls-2.0 reread added=${extra.size} suppressed=${suppressedFullLines.size}")
        return lines.filter { line -> suppressedFullLines.none { it === line } } + extra
    }

    /**
     * Reads the bottom-left wall level badge with a 4x upscaled pass isolating
     * crisp bright-white badge numerals away from underlying tile artwork.
     */
    private suspend fun readCrispBadgeLevel(
        bitmap: Bitmap,
        region: com.clahbot.ocr.OcrBox,
    ): Int? {
        val left = region.left.coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
        val top = region.top.coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
        val width = (region.right.coerceAtMost(bitmap.width) - left).coerceAtLeast(1)
        val height = (region.bottom.coerceAtMost(bitmap.height) - top).coerceAtLeast(1)
        if (width < 4 || height < 4) return null
        val crop = runCatching { Bitmap.createBitmap(bitmap, left, top, width, height) }
            .getOrNull() ?: return null
        val scaled = runCatching {
            Bitmap.createScaledBitmap(crop, width * BADGE_REREAD_SCALE, height * BADGE_REREAD_SCALE, true)
        }.getOrNull()
        crop.recycle()
        if (scaled == null) return null
        val masked = runCatching { isolateWhiteBadgeText(scaled) }.getOrNull()
        val page = runCatching { reader.page(masked ?: scaled) }.getOrNull()
        if (masked !== null && masked !== scaled) masked.recycle()
        scaled.recycle()
        val text = page?.lines.orEmpty().joinToString(" ") { it.text }.trim()
        val parsed = firstSmallNumber(text) ?: return null
        return parsed.takeIf { it in 1..25 }
    }

    /** Isolates neutral near-white badge numerals against background stone textures. */
    private fun isolateWhiteBadgeText(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xff
            val g = (c shr 8) and 0xff
            val b = c and 0xff
            val lum = (r * 299 + g * 587 + b * 114) / 1000
            val maxC = maxOf(r, g, b)
            val minC = minOf(r, g, b)
            val neutral = (maxC - minC) <= 55
            pixels[i] = if (lum >= 180 && neutral) {
                android.graphics.Color.WHITE
            } else if (lum >= 145 && neutral) {
                android.graphics.Color.LTGRAY
            } else {
                android.graphics.Color.rgb(18, 18, 22)
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    /** One upscaled OCR pass over [region], returning the raw joined text. */
    private suspend fun readRegionText(
        bitmap: android.graphics.Bitmap,
        region: com.clahbot.ocr.OcrBox
    ): String? {
        val lines = readRegionLines(bitmap, region)
        val text = lines.joinToString(" ") { it.text }.trim()
        return text.ifBlank { null }
    }

    /**
     * Crops [region], upscales it [REREAD_SCALE]x with bilinear filtering and
     * runs OCR on the crop. The returned boxes are mapped back into full-frame
     * coordinates so the existing row clustering and pairing still apply.
     */
    private suspend fun readRegionLines(
        bitmap: android.graphics.Bitmap,
        region: com.clahbot.ocr.OcrBox,
        scale: Int = REREAD_SCALE
    ): List<com.clahbot.ocr.OcrLine> {
        val left = region.left.coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
        val top = region.top.coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
        val width = (region.right.coerceAtMost(bitmap.width) - left).coerceAtLeast(1)
        val height = (region.bottom.coerceAtMost(bitmap.height) - top).coerceAtLeast(1)
        if (width < 4 || height < 4) return emptyList()
        val crop = runCatching { android.graphics.Bitmap.createBitmap(bitmap, left, top, width, height) }
            .getOrNull() ?: return emptyList()
        val factor = scale.coerceAtLeast(1)
        val scaled = runCatching {
            android.graphics.Bitmap.createScaledBitmap(
                crop, width * factor, height * factor, true
            )
        }.getOrNull()
        if (scaled == null) {
            crop.recycle()
            return emptyList()
        }
        val prepared = runCatching { enhanceForOcr(scaled) }.getOrNull() ?: scaled
        val page = runCatching { reader.page(prepared) }.getOrNull()
        if (prepared !== scaled) prepared.recycle()
        if (scaled !== crop) scaled.recycle()
        crop.recycle()
        return page?.lines.orEmpty().mapNotNull { line ->
            val box = line.box ?: return@mapNotNull null
            com.clahbot.ocr.OcrLine(
                text = line.text,
                box = com.clahbot.ocr.OcrBox(
                    left + box.left / factor,
                    top + box.top / factor,
                    left + box.right / factor,
                    top + box.bottom / factor
                ),
                elements = emptyList()
            )
        }
    }

    /**
     * Grayscale + mild contrast for a small OCR crop. The game's HUD is white
     * text on a dark, semi-transparent panel; desaturating removes coloured
     * banners that bleed into the glyphs and a small contrast lift separates
     * the antialiased edges from the background. Returns a new bitmap (the
     * caller recycles it); on any failure the caller falls back to the plain
     * upscaled crop, so this can only ever change OCR input, never abort a read.
     */
    private fun enhanceForOcr(source: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val gray = ColorMatrix().apply { setSaturation(0f) }
        val contrast = ColorMatrix(
            floatArrayOf(
                CONTRAST, 0f, 0f, 0f, CONTRAST_OFFSET,
                0f, CONTRAST, 0f, 0f, CONTRAST_OFFSET,
                0f, 0f, CONTRAST, 0f, CONTRAST_OFFSET,
                0f, 0f, 0f, 1f, 0f
            )
        )
        gray.postConcat(contrast)
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(gray) }
        Canvas(out).drawBitmap(source, 0f, 0f, paint)
        return out
    }

    /** The first 1-2 digit number in [text], or null. */
    private fun firstSmallNumber(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val match = SMALL_NUMBER.find(text) ?: return null
        return match.value.toIntOrNull()
    }

    override suspend fun tap(box: ScreenBox): Boolean {
        ensureWallTxn()
        val frame = lastFrame ?: return false
        return gameInput.tapBox(
            box, frame, null, wallTxnId,
            owner = "AutoWallsDevice",
            reason = "wall-upgrade-tap"
        )
    }

    /**
     * Wall-row selection tap (Round 4.2).
     *
     * Requires its own fresh one-shot grant; the authority consumes it on
     * dispatch, so a scan, a scroll or a confirmation grant can never stand in
     * for it and it can never be replayed against another row.
     */
    override suspend fun tapRow(box: ScreenBox): Boolean =
        dispatchWallTxnTap(
            box = box,
            reason = GestureAuthority.WALL_SELECTION_REASON,
            begin = { gestureAuthority.beginWallSelection(gestureSessionId) },
            end = { gestureAuthority.endWallSelection(gestureSessionId) }
        )

    /**
     * Upgrade-confirmation tap (Round 4.2). A separate fresh one-shot grant:
     * selecting the row did not approve the spend, and the confirmation cannot
     * reuse the selection token.
     */
    override suspend fun tapConfirm(box: ScreenBox): Boolean =
        dispatchWallTxnTap(
            box = box,
            reason = GestureAuthority.WALL_CONFIRM_REASON,
            begin = { gestureAuthority.beginWallConfirm(gestureSessionId) },
            end = { gestureAuthority.endWallConfirm(gestureSessionId) }
        )

    /**
     * Shared body of the two scoped wall-transaction taps. Both hold EXCLUSIVE
     * ownership for the duration of the upgrade and are released from a
     * `finally` block, so a refused or failed tap never leaves a token armed.
     */
    private suspend fun dispatchWallTxnTap(
        box: ScreenBox,
        reason: String,
        begin: () -> Unit,
        end: () -> Unit,
    ): Boolean {
        ensureWallTxn()
        val frame = lastFrame ?: return false
        begin()
        try {
            return gameInput.tapBox(
                box, frame, null, wallTxnId,
                owner = GestureAuthority.WALL_TXN_OWNER,
                reason = reason
            )
        } finally {
            end()
        }
    }

    /**
     * The Build-hammer navigation tap for Run now.
     *
     * It is dispatched through the shared [GestureAuthority] like every other
     * gesture, but with its own reason and a one-shot navigation grant, SHARED
     * ownership (so it never starts or holds a wall transaction) and a frame
     * hash of empty (the tap is aimed from the freshest capture, and the menu
     * is expected to change right after it). "Allow tapping" stays off: the
     * authority recognises exactly this grant and nothing else.
     */
    override suspend fun tapBuildButton(box: ScreenBox): Boolean {
        val navSessionId = navSessionId()
        return dispatchNavigationTap(
            box = box,
            reason = GestureAuthority.SCAN_NAVIGATION_REASON,
            label = "build",
            sessionId = navSessionId,
            begin = { gestureAuthority.beginScanNavigation(navSessionId) },
            end = { gestureAuthority.endScanNavigation(navSessionId) }
        )
    }

    /**
     * The `Wall` / `Walls` navigation-row tap that opens the wall screen.
     *
     * It is dispatched through the same shared [GestureAuthority] and the same
     * SHARED ownership as the Build tap, but with its own reason and its own
     * one-shot grant. It never starts a wall transaction and is released in a
     * finally block, so it cannot outlive the navigation attempt.
     */
    override suspend fun tapWallEntry(box: ScreenBox): Boolean {
        val navSessionId = navSessionId()
        return dispatchNavigationTap(
            box = box,
            reason = GestureAuthority.WALL_ENTRY_NAVIGATION_REASON,
            label = "wall-entry",
            sessionId = navSessionId,
            begin = { gestureAuthority.beginWallEntryNavigation(navSessionId) },
            end = { gestureAuthority.endWallEntryNavigation(navSessionId) }
        )
    }

    private fun navSessionId(): Long =
        scanOwnerId.takeIf { it != 0L } ?: gestureSessionId

    /**
     * Shared body of the two one-shot navigation taps. Both are SHARED
     * ownership taps aimed from the freshest capture with an empty frame hash
     * (the screen is expected to change right after them); only the reason and
     * the grant differ.
     */
    private suspend fun dispatchNavigationTap(
        box: ScreenBox,
        reason: String,
        label: String,
        sessionId: Long,
        begin: () -> Unit,
        end: () -> Unit,
    ): Boolean {
        val frame = lastFrame ?: return false
        val bitmap = frame.bitmap
        if (bitmap.width <= 0 || bitmap.height <= 0) return false
        val centre = GameInput.toScreen(box.centerX, box.centerY, frame)
        AppEventLog.log(
            "auto-walls-2.0 run $label tap frame=${bitmap.width}x${bitmap.height} " +
                "box=(${box.left},${box.top})..(${box.right},${box.bottom}) " +
                "screen=(${centre.x},${centre.y}) " +
                "reason=$reason " +
                "allowTapping=${gestureAuthority.wallTappingAllowed()}"
        )
        AppEventLog.log(
            "auto-walls-timing $label-gesture-dispatched at=${System.currentTimeMillis()} " +
                "screen=(${centre.x},${centre.y}) reason=$reason"
        )
        // Navigation is scoped to this scan session only; it is released in
        // finally even when the authority refuses or the dispatch fails.
        begin()
        try {
            swipeTransactionId++
            val command = GestureCommand(
                kind = GestureCommand.Kind.Tap(
                    ScreenBox(
                        centre.x,
                        centre.y,
                        centre.x + 1,
                        centre.y + 1
                    )
                ),
                sessionId = sessionId,
                transactionId = swipeTransactionId,
                frameHash = "",
                captureTimestampMillis = 0L,
                expiresAtMillis = System.currentTimeMillis() + 5_000,
                priority = GesturePriority.SHARED,
                screenOwnership = ScreenOwnership.SHARED,
                cancelToken = CancelToken(),
                owner = OWNER,
                reason = reason
            )
            val result = gestureAuthority.enqueueAndAwait(command, null)
            AppEventLog.log(
                "auto-walls-2.0 run $label tap result=" +
                    (result::class.simpleName ?: result.toString())
            )
            return result == GestureResult.Completed
        } finally {
            end()
        }
    }

    /** Starts the wall transaction on the first gesture of an upgrade. */
    private fun ensureWallTxn() {
        if (!txnStarted) {
            txnStarted = gestureAuthority.startWallTxn(gestureSessionId)
        }
    }

    override fun endWallTxn() {
        if (txnStarted) {
            gestureAuthority.endWallTxn(gestureSessionId)
            txnStarted = false
        }
    }

    /**
     * Bounded reverse swipes that return the list to the position the scan
     * started from. The scanner calls this from a NonCancellable finally block,
     * so the list is restored even when the scan is cancelled mid-way. Like
     * [scroll] it only swipes — it never taps — and it goes through the shared
     * [GestureAuthority] so the dispatch gate sees it.
     */
    override suspend fun scrollBack(steps: Int, panel: WallListTraversal.WallListPanel?): Int {
        val frame = lastFrame ?: return 0
        if (steps <= 0) return 0
        // Restoring moves LIST CONTENT back up, so reverse=true drags top -> bottom.
        val (arc, start, end) = swipeEndpoints(panel, frame, reverse = true) ?: return 0
        var performed = 0
        repeat(steps) {
            val ok = dispatchScanSwipe(
                start.x, start.y, end.x, end.y, SCROLL_SWIPE_MS,
                reason = "scan-scroll-restore",
                panel = panel,
                arc = arc
            )
            if (!ok) return performed
            performed++
            delay(SCROLL_SETTLE_MS)
        }
        return performed
    }

    /**
     * One corrective upward swipe used by restore verification and upward
     * reacquisition: drags DOWNWARD on screen (arc.toY -> arc.fromY) so the
     * list content scrolls UP toward the top.
     */
    override suspend fun scrollUp(panel: WallListTraversal.WallListPanel?): Boolean {
        lastScrollRejectionReason = null
        val frame = lastFrame ?: ClahAccessibilityService.captureGameFrame()?.also { lastFrame = it }
        if (frame == null) {
            lastScrollRejectionReason = "no captured game frame available before swipe dispatch"
            return false
        }
        val (arc, start, end) = swipeEndpoints(panel, frame, reverse = true) ?: return false
        return dispatchScanSwipe(
            start.x, start.y, end.x, end.y, SCROLL_SWIPE_MS,
            reason = "scan-scroll-correct-restore",
            panel = panel,
            arc = arc
        )
    }

    /**
     * Swipe up the right-side list panel to reveal lower wall rows. A completed
     * gesture is not proof the list moved: the runtime re-scans and re-selects
     * from the fresh frame, never replaying a stale coordinate.
     */
    @Volatile
    private var lastScrollRejectionReason: String? = null

    override fun lastScrollFailureReason(): String? = lastScrollRejectionReason

    override suspend fun scroll(panel: WallListTraversal.WallListPanel?): Boolean {
        lastScrollRejectionReason = null
        val frame = lastFrame ?: ClahAccessibilityService.captureGameFrame()?.also { lastFrame = it }
        if (frame == null) {
            lastScrollRejectionReason = "no captured game frame available before swipe dispatch"
            AppEventLog.log("auto-walls-gesture state=REJECTED reason=scan-scroll detail=\"$lastScrollRejectionReason\"")
            return false
        }
        val (arc, start, end) = swipeEndpoints(panel, frame, reverse = false) ?: run {
            lastScrollRejectionReason = "captured frame has invalid dimensions (${frame.bitmap.width}x${frame.bitmap.height})"
            AppEventLog.log("auto-walls-gesture state=REJECTED reason=scan-scroll detail=\"$lastScrollRejectionReason\"")
            return false
        }
        return dispatchScanSwipe(
            start.x, start.y, end.x, end.y, SCROLL_SWIPE_MS,
            reason = "scan-scroll",
            panel = panel,
            arc = arc
        )
    }

    private suspend fun dispatchScanSwipe(
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
        durationMs: Long,
        reason: String,
        panel: WallListTraversal.WallListPanel? = null,
        arc: WallListTraversal.SwipeArc? = null,
    ): Boolean {
        val frame = lastFrame
        val bitmap = frame?.bitmap
        val w = bitmap?.width ?: 0
        val h = bitmap?.height ?: 0
        val strip = WallDiscovery.builderStripRegion(w, h)
        AppEventLog.log(
            "auto-walls-2.0 scroll reason=$reason " +
                "frame=${w}x$h " +
                "from=($fromX,$fromY) to=($toX,$toY) dur=${durationMs}ms " +
                "fromFrac=(${frac(fromX, w)},${frac(fromY, h)}) " +
                "toFrac=(${frac(toX, w)},${frac(toY, h)}) " +
                "insideListPanel=${isInsideListPanel(fromX, w)} " +
                "measuredPanel=${panel != null && (arc?.insideMeasuredPanel == true)} " +
                "panel=[${panel?.listTop ?: 0}..${panel?.listBottom ?: 0}] " +
                "x=[${panel?.leftX ?: 0}..${panel?.rightX ?: 0}] " +
                "overlapsBuilderStrip=${fromX >= strip.left && fromY >= strip.top} " +
                "panelDetail=\"${panel?.detail ?: "fallback fractions"}\""
        )
        AppEventLog.log(
            "auto-walls-gesture state=REQUESTED reason=$reason session=$scanOwnerId " +
                "from=($fromX,$fromY) to=($toX,$toY) dur=${durationMs}ms " +
                "measured=${panel != null && (arc?.insideMeasuredPanel == true)}"
        )
        val ownerSession = navSessionId()
        swipeTransactionId++
        val command = GestureCommand(
            kind = GestureCommand.Kind.Swipe(
                fromX, fromY, toX, toY, durationMs
            ),
            sessionId = ownerSession,
            transactionId = swipeTransactionId,
            frameHash = "",
            captureTimestampMillis = 0L,
            expiresAtMillis = System.currentTimeMillis() + 5_000,
            priority = GesturePriority.SHARED,
            screenOwnership = ScreenOwnership.SHARED,
            cancelToken = CancelToken(),
            owner = OWNER,
            reason = reason
        )
        val result = gestureAuthority.enqueueAndAwait(command, null)
        val ok = result == GestureResult.Completed
        lastScrollRejectionReason = when (result) {
            GestureResult.Completed -> null
            GestureResult.Cancelled -> "gesture cancelled by authority or cancel token"
            GestureResult.Expired -> "gesture expired before dispatch"
            GestureResult.Blocked -> "dispatch park timeout (watchdog gate held or playback paused)"
            is GestureResult.Failed -> result.reason
        }
        AppEventLog.log(
            "auto-walls-gesture state=${if (ok) "COMPLETED" else "REJECTED"} " +
                "reason=$reason session=$scanOwnerId detail=\"${lastScrollRejectionReason ?: "ok"}\""
        )
        return ok
    }

    /** Formats a pixel coordinate as a fraction of the frame size. */
    private fun frac(value: Int, size: Int): String =
        if (size <= 0) "-" else String.format(Locale.US, "%.3f", value.toFloat() / size)

    /**
     * True when the x coordinate is inside the right-hand list panel.
     * The Buildings & Heroes panel starts at roughly 55 % of the landscape
     * frame width; anything left of that is the village map, where a swipe
     * scrolls the CAMERA instead of the list.
     */
    private fun isInsideListPanel(x: Int, frameWidth: Int): Boolean =
        frameWidth > 0 && x >= (frameWidth * LIST_PANEL_LEFT_FRACTION).toInt()

    /**
     * Returns the horizontal pixel position for a scroll or restore swipe.
     * The Buildings & Heroes list occupies the right portion of the landscape
     * game frame; the x coordinate must fall inside the panel, not over the
     * village map. The fraction is chosen to centre the swipe in the list
     * panel area (approximately the right 45–55 % of the frame).
     */
    private fun scrollX(frameWidth: Int): Int =
        (frameWidth * SCROLL_X_FRACTION).toInt()

    override suspend fun wait(ms: Long) {
        if (ms > 0L) delay(ms)
    }

    override fun now(): Long = System.currentTimeMillis()

    /**
     * Coarse mean-luminance bands of the list-panel region, used as the
     * OCR-free half of movement detection. The region is the right-hand part of
     * the frame above the builder strip — where the Buildings & Heroes rows
     * live — so a scroll changes these numbers even when every line of text on
     * the rows is identical (repeated buildings, repeated wall groups).
     */
    private fun panelProfile(bitmap: Bitmap): WallListTraversal.WallVisualProfile? {
        if (bitmap.width <= 0 || bitmap.height <= 0) return null
        val strip = WallDiscovery.builderStripRegion(bitmap.width, bitmap.height)
        val left = (bitmap.width * PROFILE_LEFT_FRACTION).toInt()
        val top = (bitmap.height * PROFILE_TOP_FRACTION).toInt()
        val right = bitmap.width
        val bottom = minOf((bitmap.height * PROFILE_BOTTOM_FRACTION).toInt(), strip.top)
        if (right - left < 8 || bottom - top < 8) return null
        val crop = runCatching {
            Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
        }.getOrNull() ?: return null
        val scaled = runCatching {
            Bitmap.createScaledBitmap(
                crop, PROFILE_WIDTH, WallListTraversal.VISUAL_BANDS, true
            )
        }.getOrNull() ?: run { crop.recycle(); return null }
        val rows = scaled.height
        val cols = scaled.width
        if (rows != WallListTraversal.VISUAL_BANDS || cols <= 0) {
            scaled.recycle(); crop.recycle(); return null
        }
        val pixels = IntArray(rows * cols)
        runCatching { scaled.getPixels(pixels, 0, cols, 0, 0, cols, rows) }
        scaled.recycle()
        crop.recycle()
        if (pixels.isEmpty()) return null
        val means = IntArray(rows)
        for (y in 0 until rows) {
            var sum = 0
            for (x in 0 until cols) {
                val c = pixels[y * cols + x]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                sum += (r + g + b) / 3
            }
            means[y] = sum / cols
        }
        return WallListTraversal.WallVisualProfile(means.toList())
    }

    /**
     * Detects dark horizontal card divider lines inside the right-hand list panel
     * so visual row grouping never merges across adjacent Building/Wall cards.
     */
    private fun detectCardDividerYs(bitmap: Bitmap, panelLeft: Int): List<Int> =
        Companion.detectCardDividerYs(bitmap, panelLeft)

    companion object {
        internal data class SwipeVector(
            val arc: WallListTraversal.SwipeArc,
            val start: android.graphics.Point,
            val end: android.graphics.Point,
        )

        /**
         * Resolves screen swipe endpoints for scrolling down ([reverse] = false,
         * bottom -> top on screen) or restoring / scrolling up ([reverse] = true,
         * top -> bottom on screen).
         */
        internal fun swipeEndpoints(
            panel: WallListTraversal.WallListPanel?,
            frame: ClahAccessibilityService.GameFrame,
            reverse: Boolean,
        ): SwipeVector? {
            val bitmap = frame.bitmap
            if (bitmap.width <= 0 || bitmap.height <= 0) return null
            val arc = WallListTraversal.swipeArc(panel, bitmap.width, bitmap.height)
            val fromPt = GameInput.toScreen(arc.x, arc.fromY, frame)
            val toPt = GameInput.toScreen(arc.x, arc.toY, frame)
            return if (reverse) {
                SwipeVector(arc, start = toPt, end = fromPt)
            } else {
                SwipeVector(arc, start = fromPt, end = toPt)
            }
        }

        internal fun sampleRegionFingerprint(
            bitmap: Bitmap,
            spec: WallFrameFingerprint.RegionSpec
        ): IntArray {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return IntArray(0)
            val x0 = (w * spec.leftFraction).toInt().coerceIn(0, w - 1)
            val y0 = (h * spec.topFraction).toInt().coerceIn(0, h - 1)
            val x1 = (w * spec.rightFraction).toInt().coerceIn(x0 + 1, w)
            val y1 = (h * spec.bottomFraction).toInt().coerceIn(y0 + 1, h)
            val cw = x1 - x0
            val ch = y1 - y0
            val pixels = IntArray(cw * ch)
            runCatching { bitmap.getPixels(pixels, 0, cw, x0, y0, cw, ch) }.getOrElse {
                return IntArray(0)
            }
            val gw = spec.gridWidth.coerceAtLeast(1)
            val gh = spec.gridHeight.coerceAtLeast(1)
            val strideX = maxOf(1, cw / (gw * 12))
            val strideY = maxOf(1, ch / (gh * 8))
            val result = IntArray(gw * gh)
            for (gy in 0 until gh) {
                val ry0 = (gy * ch) / gh
                val ry1 = maxOf(ry0 + 1, ((gy + 1) * ch) / gh)
                for (gx in 0 until gw) {
                    val rx0 = (gx * cw) / gw
                    val rx1 = maxOf(rx0 + 1, ((gx + 1) * cw) / gw)
                    var sum = 0L
                    var count = 0
                    var y = ry0
                    while (y < ry1) {
                        val rowOffset = y * cw
                        var x = rx0
                        while (x < rx1) {
                            val p = pixels[rowOffset + x]
                            sum += (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                            count++
                            x += strideX
                        }
                        y += strideY
                    }
                    result[gy * gw + gx] = if (count > 0) (sum / count).toInt() else 0
                }
            }
            return result
        }

        internal fun detectCardDividerYs(bitmap: Bitmap, panelLeft: Int): List<Int> {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return emptyList()
            val x0 = (panelLeft + 8).coerceIn(0, w - 1)
            val x1 = (w - 8).coerceIn(x0 + 1, w)
            val span = x1 - x0
            if (span < 24) return emptyList()
            val step = maxOf(2, span / 64)
            val cols = (span + step - 1) / step
            val yStart = (h * 0.08f).toInt().coerceIn(0, h - 1)
            val yEnd = (h * 0.855f).toInt().coerceIn(yStart + 1, h)
            val rowPixels = IntArray(span)
            val darkRows = ArrayList<Int>()
            for (y in yStart until yEnd step 2) {
                runCatching { bitmap.getPixels(rowPixels, 0, span, x0, y, span, 1) }.getOrNull()
                    ?: return emptyList()
                var dark = 0
                var i = 0
                while (i < span) {
                    val c = rowPixels[i]
                    val r = (c shr 16) and 0xff
                    val g = (c shr 8) and 0xff
                    val b = c and 0xff
                    if (r <= 85 && g <= 65 && b <= 50) dark++
                    i += step
                }
                if (dark * 100 >= cols * 72) darkRows += y
            }
            if (darkRows.isEmpty()) return emptyList()
            val merged = ArrayList<Int>()
            var clusterStart = darkRows.first()
            var clusterEnd = clusterStart
            for (idx in 1 until darkRows.size) {
                val y = darkRows[idx]
                if (y - clusterEnd <= 8) {
                    clusterEnd = y
                } else {
                    merged += (clusterStart + clusterEnd) / 2
                    clusterStart = y
                    clusterEnd = y
                }
            }
            merged += (clusterStart + clusterEnd) / 2
            return merged
        }
        /** Owner name every scan swipe is dispatched under. */
        private const val OWNER = "AutoWallsDevice"

        /** Stable non-zero session id used when the caller passes 0. */
        const val DEFAULT_WALL_SESSION_ID = 1L

        /** Scroll x as a fraction of frame width: inside the right-side list panel.
         *  The Buildings & Heroes panel starts at ~55-60 % of the landscape frame.
         *  This puts the swipe at ~75-78 % of the width, well within the panel
         *  and away from the village map on the left.
         *
         *  Public so the read-only diagnostic can record where the swipe
         *  actually lands instead of a drifting copy of the numbers. The
         *  diagnostic measures this; it does not assert it is correct. */
        const val SCROLL_X_FRACTION = 0.78f
        /** Top of the swipe arc as a fraction of frame height. */
        const val SCROLL_FROM_FRACTION = 0.68f
        /** Bottom of the swipe arc as a fraction of frame height. */
        const val SCROLL_TO_FRACTION = 0.38f
        /** Left edge of the list panel as a fraction of frame width. */
        const val LIST_PANEL_LEFT_FRACTION = 0.55f
        /** Duration of one controlled drag swipe in milliseconds (slow enough to avoid inertial fling). */
        const val SCROLL_SWIPE_MS = 550L
        /** Pause between restore swipes so the list settles cleanly before the next reverse drag. */
        private const val SCROLL_SETTLE_MS = 250L

        /** Yield before re-capturing when a verification capture returned an identical frame digest. */
        private const val FRESH_RECAPTURE_WAIT_MS = 70L

        /**
         * How many wall rows may have a field re-read per frame. A viewport holds
         * a handful of rows; the cap keeps one bad frame from turning into an
         * unbounded number of extra OCR passes.
         */
        private const val MAX_FIELD_REREADS = 6

        /**
         * The full-frame pass must have read at least this many builder-strip
         * fractions before the strip re-read is skipped. The strip normally shows
         * the regular builders AND the laboratory, so fewer than two means the
         * pass under-read it.
         */
        private const val MIN_STRIP_FRACTIONS = 2

        /** Upscale factor for targeted price and strip re-reads. */
        private const val REREAD_SCALE = 3

        /** Higher upscale factor for tiny white-on-dark badge numerals (`14`, `16`, `17`). */
        private const val BADGE_REREAD_SCALE = 4

        /** Left edge of the region the movement profile samples, as a fraction. */
        private const val PROFILE_LEFT_FRACTION = 0.50f

        /** Top edge of the region the movement profile samples, as a fraction. */
        private const val PROFILE_TOP_FRACTION = 0.05f

        /** Bottom edge of the region, as a fraction, clamped to the strip top. */
        private const val PROFILE_BOTTOM_FRACTION = 0.68f

        /** Horizontal resolution of the movement profile. */
        private const val PROFILE_WIDTH = 24

        /** Contrast multiplier applied to the upscaled crop before OCR. */
        private const val CONTRAST = 1.15f

        /** Mid-grey pivot for the contrast matrix: 128 * (1 - CONTRAST). */
        private const val CONTRAST_OFFSET = -19.2f

        /** A level badge: one or two digits, not part of a longer number. */
        private val SMALL_NUMBER = Regex("(?<![0-9])([0-9]{1,2})(?![0-9])")

        /** A `free/total` builder fraction. */
        private val FRACTION = Regex("[0-9]\\s*/\\s*[0-9]")
    }
}