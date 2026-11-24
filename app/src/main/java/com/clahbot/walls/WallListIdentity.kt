package com.clahbot.walls

import com.clahbot.ocr.OcrLine

/**
 * Positive identification that the OPEN panel is the Wall list (Round 4.1).
 *
 * The scan used to treat any list panel as the wall list: the `Buildings &
 * Heroes` caption plus two title/price cards was enough to start a traversal,
 * so the ordinary build menu (traps, buildings, heroes) was scrolled to its
 * bottom and reported as an eight-viewport scan with zero walls. Reaching the
 * bottom of a menu that holds no walls is not a wall scan, and zero wall rows
 * are never proof that the village has no walls.
 *
 * The one signal a buildings/traps/heroes list cannot produce is the strict
 * `Wall x N` row identity [WallDiscovery] already uses for discovery. That
 * rule alone excludes "Wall Ring", "Wall Wrecker", "Wallbreaker", a bare
 * "Walls" and every building or hero name, so it is the identity, not a hint.
 *
 * [confirmed] false is a refusal ([WallListVerifier.WRONG_SCREEN]), not an
 * empty list: nothing is traversed, scrolled, tapped, or concluded about the
 * village's walls.
 */
data class WallListIdentity(
    /** True only when at least one strict wall row was read on the frame. */
    val confirmed: Boolean,
    /** Strict `Wall x N` titles read on the frame. */
    val wallRows: Int,
    /** A few non-wall list entries, for the refusal message only. */
    val observedTitles: List<String>,
    /** One-line evidence description, safe to persist in the scan note. */
    val detail: String,
) {
    companion object {
        val NONE = WallListIdentity(
            confirmed = false,
            wallRows = 0,
            observedTitles = emptyList(),
            detail = "no wall row was readable",
        )
    }
}

/** Pure screen-identity check; no device, no gesture, no state. */
object WallListVerifier {

    /** Refusal code written into the scan reason and note. */
    const val WRONG_SCREEN = "WRONG_SCREEN"

    /** How many foreign list entries the refusal message may quote. */
    private const val MAX_SAMPLE_TITLES = 3

    /** Longest quoted entry, so one bad OCR block cannot flood the log. */
    private const val MAX_TITLE_CHARS = 24

    fun verify(
        lines: List<OcrLine>,
        @Suppress("UNUSED_PARAMETER") frameWidth: Int = 0,
        @Suppress("UNUSED_PARAMETER") frameHeight: Int = 0,
    ): WallListIdentity {
        val titles = lines.filter { line ->
            line.box != null && WallDiscovery.isWallTitleLine(line.text)
        }
        if (titles.isNotEmpty()) {
            return WallListIdentity(
                confirmed = true,
                wallRows = titles.size,
                observedTitles = emptyList(),
                detail = "wall row(s) readable: " +
                    titles.take(MAX_SAMPLE_TITLES).joinToString(", ") { it.text.trim() },
            )
        }
        val sample = otherTitles(lines)
        val detail = buildString {
            append("no wall row was readable")
            if (sample.isNotEmpty()) {
                append("; visible list entries: ")
                append(sample.joinToString(", "))
            }
        }
        return WallListIdentity(
            confirmed = false,
            wallRows = 0,
            observedTitles = sample,
            detail = detail,
        )
    }

    /**
     * Non-wall entries on the frame, for the refusal message only. Prices,
     * level badges and bare numbers are excluded so the message names what the
     * menu actually lists (traps, buildings, heroes) instead of echoing noise.
     */
    private fun otherTitles(lines: List<OcrLine>): List<String> =
        lines
            .filter { line -> line.box != null && line.text.isNotBlank() }
            .filter { line ->
                line.text.count { it.isLetter() } >= 2 &&
                    !WallDiscovery.isWallTitleLine(line.text)
            }
            .map { it.text.trim().take(MAX_TITLE_CHARS) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_SAMPLE_TITLES)
}
