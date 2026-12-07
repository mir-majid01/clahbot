package com.clahbot.walls

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine

/**
 * Which screen a captured frame is being identified as.
 *
 * Round 4.2 separates two questions that Round 4.1 conflated:
 *
 *  - [WALL_LIST] — is this the wall upgrade screen? Only a strict `Wall x N`
 *    group row proves it. This is the rule that must stay strict.
 *  - [BUILD_MENU] — is this the Buildings & Heroes menu, and is there a Wall
 *    entry to open? The menu can show either the wall groups directly
 *    (`Wall x N`) or a single `Wall` / `Walls` navigation row that opens the
 *    wall screen. Both are valid Build-menu states; only the first is the wall
 *    list itself.
 *
 * The Round 4.1 defect was asking the [WALL_LIST] question on the entry frame
 * of the Build menu, before discovery had a chance to scroll to the Wall entry.
 */
enum class WallScreenScope {
    BUILD_MENU,
    WALL_LIST,
}

/**
 * Positive identification of the screen under the wall pipeline (Round 4.2).
 *
 * [confirmed] is true only when a strict `Wall x N` group row was read: that is
 * the wall list, in both scopes. A bare `Wall` / `Walls` row is not a wall
 * group, so it never sets [confirmed]; in [WallScreenScope.BUILD_MENU] it sets
 * [navigationRow] instead, which tells Run now to open the wall screen.
 *
 * [confirmed] false is not an empty list: it is either a refusal
 * ([WallListVerifier.WRONG_SCREEN]) or, when [navigationRow] is true, the
 * expected Build-menu state before navigation.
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
    /**
     * True when a plain `Wall` / `Walls` navigation row was read on a
     * [WallScreenScope.BUILD_MENU] frame. It means "the wall screen can be
     * opened from here", never "the wall list is open".
     */
    val navigationRow: Boolean = false,
    /** The box of that navigation row, so Run now can tap it. */
    val navigationBox: OcrBox? = null,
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

    /**
     * Refusal code used when discovery reached the bottom of the Build menu
     * without ever finding a Wall entry. It is distinct from [WRONG_SCREEN] so
     * the note can say "the menu was traversed and holds no Wall entry" instead
     * of "this was not a menu".
     */
    const val WALL_ENTRY_NOT_FOUND = "WALL_ENTRY_NOT_FOUND"

    /** How many foreign list entries the refusal message may quote. */
    private const val MAX_SAMPLE_TITLES = 3

    /** Longest quoted entry, so one bad OCR block cannot flood the log. */
    private const val MAX_TITLE_CHARS = 24

    /**
     * A bare wall navigation entry, tolerant of OCR confusions in "Wall"
     * (`Wail`, `Wal1`) and of the plural form. It deliberately does NOT match
     * `Wall x N`, `Wall Ring`, `Wall Wrecker` or `Wallbreaker`.
     */
    private val WALL_NAVIGATION = Regex("^wa[l1i]{1,3}s?$")

    fun verify(
        lines: List<OcrLine>,
        @Suppress("UNUSED_PARAMETER") frameWidth: Int = 0,
        @Suppress("UNUSED_PARAMETER") frameHeight: Int = 0,
        scope: WallScreenScope = WallScreenScope.WALL_LIST,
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

        val navigation = if (scope == WallScreenScope.BUILD_MENU) {
            navigationRow(lines, frameWidth)
        } else {
            null
        }
        val sample = otherTitles(lines, frameWidth, frameHeight)
        val detail = buildString {
            if (navigation != null) {
                append("wall navigation row readable: ")
                append(navigation.text.trim().take(MAX_TITLE_CHARS))
                append(" (no Wall x N group on this frame)")
            } else {
                append("no wall row was readable")
            }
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
            navigationRow = navigation != null,
            navigationBox = navigation?.box,
        )
    }

    /**
     * The first `Wall` / `Walls` row inside the right-hand list panel, if any.
     *
     * The right-panel restriction keeps a stray "Wall" label elsewhere on the
     * screen (a chat message, a troop name) from becoming a navigation target.
     * When the frame width is unknown the whole frame is considered, because
     * the exact panel fraction is not available to the caller.
     */
    private fun navigationRow(lines: List<OcrLine>, frameWidth: Int): OcrLine? =
        lines.firstOrNull { line ->
            val box = line.box ?: return@firstOrNull false
            if (frameWidth > 0 && box.centerX < frameWidth * RIGHT_PANEL_LEFT_FRACTION) {
                return@firstOrNull false
            }
            WALL_NAVIGATION.matches(normalize(line.text))
        }

    /**
     * Non-wall entries inside the right-hand menu panel, for diagnostics only.
     * Left-side village map overlays/timers (`19H 57M`, `Pet Upgrades`), right-panel
     * card durations (`8d 12H`), prices, level badges, and panel/section captions
     * (`Buildings & Heroes`, `Suggested upgrades`, `Other upgrades`) are excluded.
     */
    private fun otherTitles(
        lines: List<OcrLine>,
        frameWidth: Int = 0,
        frameHeight: Int = 0,
    ): List<String> {
        val panelLeft = if (frameWidth > 0) {
            maxOf(
                (frameWidth * RIGHT_PANEL_LEFT_FRACTION).toInt(),
                WallDiscovery.panelLeftBound(lines, frameWidth, frameHeight)
            )
        } else {
            0
        }
        val stripTop = if (frameHeight > 0) {
            (frameHeight * BUILDER_BAR_TOP_FRACTION).toInt()
        } else {
            Int.MAX_VALUE
        }
        return lines
            .filter { line ->
                val box = line.box ?: return@filter false
                if (line.text.isBlank()) return@filter false
                if (frameWidth > 0 && box.centerX < panelLeft) return@filter false
                if (frameHeight > 0 && box.centerY >= stripTop) return@filter false
                true
            }
            .filter { line ->
                val raw = line.text.trim()
                val norm = normalize(raw)
                raw.count { it.isLetter() } >= 2 &&
                    !WallDiscovery.isWallTitleLine(raw) &&
                    !DURATION_TEXT.matches(raw) &&
                    norm !in EXCLUDED_MENU_CAPTIONS &&
                    !isMenuHeader(norm)
            }
            .map { it.text.trim().take(MAX_TITLE_CHARS) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_SAMPLE_TITLES)
    }

    private fun isMenuHeader(norm: String): Boolean =
        (norm.startsWith("build") || norm.startsWith("buld")) && norm.contains("hero")

    private fun normalize(text: String): String =
        text.lowercase().replace('×', 'x').filter { it.isLetterOrDigit() }

    /** The list panel starts at roughly 55 % of the landscape frame. */
    private const val RIGHT_PANEL_LEFT_FRACTION = 0.50f
    private const val BUILDER_BAR_TOP_FRACTION = 0.855f
    private val DURATION_TEXT = Regex("""^\d+\s*[dhms](?:\s+\d+\s*[dhms])*$""", RegexOption.IGNORE_CASE)
    private val EXCLUDED_MENU_CAPTIONS = setOf(
        "suggestedupgrades",
        "otherupgrades",
        "buildingsheroes",
        "buildingsandheroes",
        "filtered",
        "petupgrades",
        "available",
    )
}
