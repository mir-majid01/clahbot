package com.clahbot.diag

/**
 * The storage limits for diagnostic evidence.
 *
 * A diagnostic run writes screenshots of the player's game, so retention has to
 * be bounded by construction rather than by hope: every image is scaled down,
 * capped in bytes, counted per session, and the oldest sessions are evicted
 * once the session count or the total size is exceeded.
 */
data class DiagStoragePolicy(
    /** Longest edge an image may have, in pixels. */
    val maxImageEdgePx: Int = 1280,
    /** Largest single image file, in bytes. */
    val maxImageBytes: Long = 400_000L,
    /** Largest number of images one session may store. */
    val maxImagesPerSession: Int = 12,
    /** Largest total size of one session, in bytes. */
    val maxSessionBytes: Long = 6_000_000L,
    /** How many diagnostic sessions are kept on disk. */
    val maxSessions: Int = 3,
    /** Largest total size of the whole diagnostic folder, in bytes. */
    val maxTotalBytes: Long = 12_000_000L
) {

    /**
     * The factor an image must be scaled by to fit [maxImageEdgePx].
     * Returns 1 when the image already fits.
     */
    fun scaleFor(width: Int, height: Int): Float {
        if (width <= 0 || height <= 0) return 1f
        val edge = maxOf(width, height)
        if (edge <= maxImageEdgePx) return 1f
        return maxImageEdgePx.toFloat() / edge.toFloat()
    }

    /**
     * Whether an image of [bytes] may be stored, given what the session already
     * holds. An image that is too large is refused outright rather than
     * silently truncated: a truncated screenshot is misleading evidence.
     */
    fun acceptsImage(bytes: Long, imagesSoFar: Int, bytesSoFar: Long): Boolean =
        bytes > 0L &&
            bytes <= maxImageBytes &&
            imagesSoFar < maxImagesPerSession &&
            bytesSoFar + bytes <= maxSessionBytes

    /**
     * The sessions to keep, newest first. Everything after the returned list is
     * evicted.
     */
    fun sessionsToKeep(newestFirst: List<String>): List<String> =
        if (maxSessions <= 0) emptyList() else newestFirst.take(maxSessions)
}
