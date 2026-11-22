package com.clahbot.walls.village

import com.google.gson.GsonBuilder
import java.util.Locale

/**
 * A generated CURRENT-inventory snapshot (design + implementation proposal).
 *
 * This is deliberately NOT a game export and NOT a replacement for the imported
 * source. The imported JSON remains the immutable snapshot; this document is
 * derived from it plus the persisted progress ledger, so it can be archived,
 * reviewed or fed to an external tool without ever touching the source.
 *
 * It is not re-importable: [VillageImportReader]/[VillageExportParser] accept
 * the game's own export format only, so an accidental re-import of this file is
 * refused instead of silently replacing the source snapshot or the ledger.
 *
 * Layout (schema `clahbot-inventory-snapshot/1`):
 * ```
 * schema, tag, generatedAtMillis,
 * source: { importedAtMillis, exportTimestampMillis, originalJsonBytes, originalJsonShaIsNotIncluded }
 * expected: { levels: [{level, pieces, verifiedUpgradesAway}], total, maxWallLevel, atMaxLevel, remaining }
 * ledger: { verifiedUpgrades: {"13": 1}, verifiedTotal, history: [{eventId, fromLevel, count, source, atMillis, verification}] }
 * note
 * ```
 * No credentials, no device identifiers and no raw original JSON are copied.
 */
object VillageInventorySnapshot {

    const val SCHEMA = "clahbot-inventory-snapshot/1"

    data class LevelEntry(
        val level: Int,
        val pieces: Int,
        val verifiedUpgradesAway: Int,
    )

    data class SourceRef(
        val importedAtMillis: Long,
        val exportTimestampMillis: Long,
        val originalJsonBytes: Int,
    )

    data class Expected(
        val levels: List<LevelEntry>,
        val total: Int,
        val maxWallLevel: Int?,
        val atMaxLevel: Int,
        val remaining: Int,
    )

    data class LedgerEvent(
        val eventId: String?,
        val fromLevel: Int,
        val count: Int,
        val source: String,
        val atMillis: Long,
        val verification: String,
    )

    data class Ledger(
        val verifiedUpgrades: Map<Int, Int>,
        val verifiedTotal: Int,
        val history: List<LedgerEvent>,
    )

    data class Snapshot(
        val schema: String = SCHEMA,
        val tag: String,
        val generatedAtMillis: Long,
        val source: SourceRef,
        val expected: Expected,
        val ledger: Ledger,
        val note: String = "Derived view: the imported JSON is the immutable source snapshot.",
    )

    /** Builds the snapshot document for one profile. Pure: no files, no device. */
    fun build(
        tag: String,
        originalJson: String,
        importedAtMillis: Long,
        village: NormalizedVillage,
        progress: WallProgress,
        history: List<WallUpgradeRecord>,
        generatedAtMillis: Long,
        maxWallLevel: Int? = village.townHallLevel?.let { WallInventoryMath.maxWallLevelForTownHall(it) },
    ): Snapshot {
        val expected = WallInventoryMath.expectedAfterVerified(village, progress)
        val remaining = WallInventoryMath.remainingBelowMax(village, progress, maxWallLevel)
        return Snapshot(
            tag = tag,
            generatedAtMillis = generatedAtMillis,
            source = SourceRef(
                importedAtMillis = importedAtMillis,
                exportTimestampMillis = village.exportTimestampMillis,
                originalJsonBytes = originalJson.toByteArray(Charsets.UTF_8).size,
            ),
            expected = Expected(
                levels = remaining.counts.entries.sortedBy { it.key }.map { (level, pieces) ->
                    LevelEntry(
                        level = level,
                        pieces = pieces,
                        verifiedUpgradesAway = progress.verifiedUpgrades[level] ?: 0,
                    )
                },
                total = remaining.total,
                maxWallLevel = remaining.maxWallLevel,
                atMaxLevel = remaining.atMaxLevel,
                remaining = remaining.remaining,
            ),
            ledger = Ledger(
                verifiedUpgrades = progress.verifiedUpgrades.toSortedMap(),
                verifiedTotal = progress.totalVerifiedUpgrades,
                history = history.map { record ->
                    LedgerEvent(
                        eventId = record.eventId,
                        fromLevel = record.fromLevel,
                        count = record.count,
                        source = record.source.name.lowercase(Locale.US),
                        atMillis = record.atMillis,
                        verification = record.verification,
                    )
                },
            ),
        )
    }

    /** The document as pretty JSON, ready to hand to a file picker. */
    fun toJson(snapshot: Snapshot): String =
        GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
            .toJson(snapshot)
}