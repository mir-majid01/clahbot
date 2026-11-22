package com.clahbot.walls.village

import java.util.regex.Pattern

/**
 * Extracts a Clash player tag from OCR lines without guessing.
 *
 * A real player tag is a hash followed by nine alphanumeric characters. OCR
 * may insert spaces or hyphens between characters, so the pattern accepts
 * separators but requires exactly nine tag characters. Text without a
 * hash-shaped tag is unreadable and must never authorize a session.
 */
object PlayerTagOcr {

    private val TAG_PATTERN: Pattern = Pattern.compile(
        "(?i)#\\s*((?:[A-Z0-9][\\s-]*){9})(?![A-Z0-9])"
    )

    /**
     * Returns one readable tag when the OCR lines contain exactly one distinct
     * nine-character tag. Multiple distinct tags are reported as ambiguous so
     * the user must resolve the screen; they are never treated as an ordinary
     * unreadable tag that could be manually confirmed.
     */
    fun extract(lines: List<String>): PlayerTagRead {
        val candidates = linkedSetOf<String>()
        for (line in lines) {
            val matcher = TAG_PATTERN.matcher(line)
            while (matcher.find()) {
                val canonical = PlayerTags.normalize(matcher.group(1))
                if (canonical != null) candidates += canonical
            }
        }
        return when (candidates.size) {
            1 -> PlayerTagRead(
                rawText = candidates.single(),
                tagShaped = true,
                outcome = PlayerTagRead.Outcome.READABLE,
            )
            0 -> PlayerTagRead(
                rawText = "",
                tagShaped = false,
                outcome = PlayerTagRead.Outcome.UNREADABLE,
            )
            else -> PlayerTagRead(
                rawText = candidates.joinToString(" "),
                tagShaped = false,
                outcome = PlayerTagRead.Outcome.AMBIGUOUS,
            )
        }
    }
}
