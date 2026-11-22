package com.clahbot.walls.village

import com.clahbot.data.AppEventLog
import com.clahbot.walls.AutoWallsScan
import com.clahbot.ocr.MlKitOcrEngine
import com.clahbot.service.ClahAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Read-only device adapter for profile-screen player-tag verification.
 *
 * It captures the current Clash window and runs full-page OCR. It never taps,
 * scrolls, navigates or infers a tag. A capture/OCR failure is distinct from an
 * unreadable tag so the UI does not offer manual confirmation for a failed
 * device read.
 */
class PlayerTagOcrReader {

    sealed interface Result {
        data class Success(
            val read: PlayerTagRead,
            val lineCount: Int,
            val foregroundPackage: String?,
        ) : Result

        data class Failure(val reason: String) : Result
    }

    suspend fun read(): Result = withContext(Dispatchers.IO) {
        val foreground = ClahAccessibilityService.currentForegroundPackage()
        if (foreground != AutoWallsScan.GAME_PACKAGE) {
            return@withContext Result.Failure(
                "Clash of Clans is not on screen; open the in-game profile screen and try again"
            )
        }

        val shot = ClahAccessibilityService.captureShot()
            ?: return@withContext Result.Failure(
                "could not capture the Clash screen; enable the AutoClash accessibility service"
            )
        val bitmap = shot.bitmap
        val engine = MlKitOcrEngine()
        try {
            val page = engine.recognize(bitmap)
            val read = PlayerTagOcr.extract(page.lines.map { it.text })
            AppEventLog.log(
                "village-profile ocr foreground=${shot.windowPackage ?: foreground} " +
                    "lines=${page.lines.size} tagOutcome=${read.outcome.name.lowercase()}"
            )
            Result.Success(
                read = read,
                lineCount = page.lines.size,
                foregroundPackage = shot.windowPackage ?: foreground,
            )
        } catch (error: Exception) {
            Result.Failure(
                "player-tag OCR failed: ${error.message ?: error.javaClass.simpleName}"
            )
        } finally {
            runCatching { engine.close() }
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }
}
