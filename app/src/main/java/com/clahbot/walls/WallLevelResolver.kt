package com.clahbot.walls

import com.clahbot.walls.village.WallGroup

/**
 * Round 4.4 Stage 1: the live Buildings & Heroes wall rows show only
 * `Wall x N` and a price. There is no level badge on the row, so a level may
 * only be derived from the row's own quantity matched against the active
 * imported village profile.
 *
 * The match is deliberately strict:
 *  - an empty profile returns null, meaning "no resolver" (legacy badge
 *    behaviour for profile-less callers);
 *  - a quantity that matches no profile level returns null (unknown), never a
 *    neighbouring level;
 *  - a quantity shared by two profile levels is ambiguous and returns null.
 *
 * It never guesses and never falls back to a badge: a caller that supplies a
 * resolver has opted into "unknown level means unidentified".
 */
object WallLevelResolver {

    /**
     * Builds a quantity→level resolver from the imported profile's wall
     * groups, or null when there is no profile to resolve against.
     */
    fun fromWalls(walls: List<WallGroup>): ((Int) -> Int?)? {
        if (walls.isEmpty()) return null
        return { quantity -> resolve(walls, quantity) }
    }

    /** The single level whose piece count equals [quantity], or null. */
    fun resolve(walls: List<WallGroup>, quantity: Int): Int? {
        if (quantity <= 0) return null
        val matches = walls.filter { it.count == quantity }
        return if (matches.size == 1) matches.single().level else null
    }
}
