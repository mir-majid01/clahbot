package com.clahbot.walls.village

/**
 * Player-tag normalization shared by imports, OCR reads and profile lookups.
 *
 * Clash tags are case-insensitive for lookup purposes and start with '#'.
 * The OCR reader produces noisy text, so [normalize] is deliberately
 * forgiving on separators while still refusing empty results.
 */
object PlayerTags {

    /**
     * Normalizes a tag for storage and comparison: trims, uppercases the
     * alphanumeric body, ensures exactly one leading '#'. Returns null when
     * the input carries no usable tag characters.
     */
    fun normalize(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
            .removePrefix("#")
            .filter { it.isLetterOrDigit() }
            .uppercase()
        if (cleaned.isEmpty()) return null
        return "#$cleaned"
    }

    /**
     * True when two raw tag strings refer to the same account (both must
     * normalize; a non-normalizable input never matches).
     */
    fun sameTag(a: String?, b: String?): Boolean {
        val na = normalize(a) ?: return false
        val nb = normalize(b) ?: return false
        return na == nb
    }
}
