package com.clahbot.walls

/**
 * Consumer-side contract for *builder availability during an Auto Walls run*.
 *
 * Authority is the imported village JSON, which the Village Planner owns
 * (`com.clahbot.walls.village`: parser, repository, profile management,
 * builder calculation, reconciliation). This file deliberately does **not**
 * parse JSON and does **not** compute a builder count: duplicating the
 * planner's arithmetic here is exactly the second-source-of-truth bug the
 * Round 3.5 audit set out to remove.
 *
 * What it does define is the boundary the scanner and the floating panel use:
 *
 *  - a caller may hand in [Known] numbers that the planner has already
 *    validated against an imported, current profile;
 *  - anything else is [Unknown] with a reason, and [canAuthoriseUpgrade]
 *    refuses it. There is no OCR fallback: an unreadable screen is *less*
 *    trustworthy than a missing import, not more;
 *  - Goblin, the Builder's Apprentice and B.O.B are separate fields and are
 *    never folded into the regular builder total;
 *  - staleness is the planner's verdict. A profile that has not been
 *    re-imported recently arrives here as [Unknown], not as a quiet reuse.
 *
 * Until the agreed planner interface exists, the runtime passes
 * [WallBuilderAuthority.unknownNoImportedProfile]; the panel therefore says
 * "unknown" and upgrades stay blocked.
 */
sealed class BuilderAvailability {

    /** False for every answer that must not authorise a tap. */
    abstract val isKnown: Boolean

    /**
     * No usable, validated builder data. [reason] is shown to the user, so it
     * must name the actual cause ("no imported profile", "profile stale", …).
     */
    data class Unknown(val reason: String) : BuilderAvailability() {
        override val isKnown: Boolean get() = false
    }

    /**
     * Planner-validated regular builder state.
     *
     * [totalRegular] and [freeRegular] are counts of REGULAR builders only.
     * [goblinAvailable] describes the optional Goblin offer and is never added
     * to the regular pool. The Apprentice and B.O.B are named separately
     * because neither is a regular builder and neither may satisfy a regular
     * upgrade slot.
     */
    data class Known(
        val totalRegular: Int,
        val freeRegular: Int,
        val busyRegular: Int,
        /** Where the numbers came from, for the log: profile tag + import time. */
        val source: String,
        val goblinAvailable: Boolean = false,
        val apprentice: String = "unknown",
        val bob: String = "unknown",
    ) : BuilderAvailability() {
        override val isKnown: Boolean get() = true
    }
}

/**
 * The only place the app decides whether an imported profile authorises a
 * regular wall upgrade to start.
 */
object WallBuilderAuthority {

    /** Cause shown when no imported profile carries builder data at all. */
    const val REASON_NO_PROFILE = "no imported profile with builder data"

    val unknownNoImportedProfile: BuilderAvailability =
        BuilderAvailability.Unknown(REASON_NO_PROFILE)

    /**
     * True only when the planner supplied validated regular-builder numbers and
     * at least one regular builder is free. A Goblin offer, an Apprentice or
     * B.O.B can never turn this true.
     */
    fun canAuthoriseUpgrade(availability: BuilderAvailability): Boolean =
        when (availability) {
            is BuilderAvailability.Unknown -> false
            is BuilderAvailability.Known ->
                availability.freeRegular > 0 &&
                    availability.freeRegular <= availability.totalRegular &&
                    availability.busyRegular >= 0 &&
                    availability.freeRegular + availability.busyRegular ==
                    availability.totalRegular
        }

    /**
     * The floating panel's builder line.
     *
     * [ocrDiagnostic] is optional screen text from [BuilderDetection]. It is
     * appended only as a diagnostic and is labelled as such, so the panel can
     * never present an OCR count as the authority again.
     */
    fun panelLine(
        availability: BuilderAvailability,
        ocrDiagnostic: String? = null,
    ): String {
        val authority = when (availability) {
            is BuilderAvailability.Unknown ->
                "Builders: unknown (${availability.reason}) · upgrades blocked"

            is BuilderAvailability.Known -> {
                val head = "Builders: ${availability.freeRegular}/${availability.totalRegular} free" +
                    " · ${availability.busyRegular} busy"
                val extras = buildList {
                    add(if (availability.goblinAvailable) "Goblin offer: yes" else "Goblin offer: no")
                    if (availability.apprentice != "unknown") add("Apprentice: ${availability.apprentice}")
                    if (availability.bob != "unknown") add("BOB: ${availability.bob}")
                    add("source: ${availability.source}")
                }
                head + " · " + extras.joinToString(" · ")
            }
        }
        val diagnostic = ocrDiagnostic
            ?.takeIf { it.isNotBlank() }
            ?.let { " · screen reading (not authority): $it" }
            .orEmpty()
        return authority + diagnostic
    }
}
