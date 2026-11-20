package com.clahbot.diag

import com.clahbot.game.ScreenObservation

/**
 * Records WHY a frame was classified the way it was.
 *
 * The production classifier returns a state and a confidence but not the
 * anchors that produced them, which is why Round 3 could only guess at the
 * "menu visibly open but reported POPUP" case. This lists the anchors that
 * were actually visible in the frame.
 *
 * It is NOT a second classifier: it never changes the recorded state, it only
 * describes the frame that the production classifier saw.
 */
object DiagScreenStateEvidence {

    /** The text anchors the production classifier looks for. */
    private val DIALOG_KEYWORDS = listOf(
        "reload", "connectionlost", "disconnected", "wanttosurrender",
        "wanttoquit", "exitgame", "wanttoleave", "gem", "rateus",
        "season", "specialoffer", "leagueoffer", "offer", "deal"
    )

    private val UPGRADE_PANEL_KEYWORDS = listOf(
        "buildingsheroes", "upgrademore", "selectrow", "walllevel", "wallx", "filtered"
    )

    private val OTHER_KEYWORDS = listOf(
        "surrender", "battleendsin", "availableloot", "searching", "findamatch",
        "multiplayer", "singleplayer", "practice", "shop", "battle", "build", "loading"
    )

    /**
     * The evidence for one classified frame.
     *
     * @param observation what the production classifier decided.
     * @param lines the OCR lines the classifier saw.
     */
    fun describe(observation: ScreenObservation, lines: List<DiagOcrLine>): DiagScreenState {
        val contributing = ArrayList<String>()
        observation.popupKind?.let { contributing += "dialogPopupKind:${it.name}" }
        observation.closeButton?.let {
            contributing += "closeButton:${DiagBox(it.left, it.top, it.right, it.bottom).format()}"
        }
        observation.confirmButton?.let {
            contributing += "confirmButton:${DiagBox(it.left, it.top, it.right, it.bottom).format()}"
        }
        contributing += keywordEvidence(lines, DIALOG_KEYWORDS, "dialog")
        contributing += keywordEvidence(lines, UPGRADE_PANEL_KEYWORDS, "upgradePanel")
        contributing += keywordEvidence(lines, OTHER_KEYWORDS, "keyword")
        if (observation.meanValue < 0.08f) contributing += "meanValue:dark"
        if (observation.meanValue > 0.82f && observation.meanSaturation < 0.10f) {
            contributing += "meanValue:bright"
        }
        contributing += "state:${observation.state}"
        return DiagScreenState(
            state = observation.state.name,
            confidence = observation.confidence,
            popupKind = observation.popupKind?.name,
            closeButton = observation.closeButton?.let { DiagBox(it.left, it.top, it.right, it.bottom) },
            confirmButton = observation.confirmButton?.let {
                DiagBox(it.left, it.top, it.right, it.bottom)
            },
            meanValue = observation.meanValue,
            meanSaturation = observation.meanSaturation,
            contributing = contributing
        )
    }

    /** The keywords that were actually present, with how often. */
    private fun keywordEvidence(
        lines: List<DiagOcrLine>,
        keywords: List<String>,
        prefix: String
    ): List<String> {
        val hits = LinkedHashMap<String, Int>()
        for (line in lines) {
            val normalized = line.normalized
            for (keyword in keywords) {
                if (normalized.contains(keyword)) {
                    hits[keyword] = (hits[keyword] ?: 0) + 1
                }
            }
        }
        return hits.map { (keyword, count) -> "$prefix:$keyword x$count" }
    }
}
