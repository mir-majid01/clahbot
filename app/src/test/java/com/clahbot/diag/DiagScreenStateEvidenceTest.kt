package com.clahbot.diag

import com.clahbot.game.GameState
import com.clahbot.game.PopupKind
import com.clahbot.game.ScreenBox
import com.clahbot.game.ScreenObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The screen-state evidence.
 *
 * Round 3 found frames with the Buildings & Heroes list plainly visible that
 * were still classified POPUP, and the production classifier does not say why.
 * This recorder lists the anchors that were present so the next device run can
 * settle it — but it must never change the recorded state.
 */
class DiagScreenStateEvidenceTest {

    private fun line(text: String, normalized: String = text.lowercase().filter { it.isLetterOrDigit() }) =
        DiagOcrLine(text = text, normalized = normalized, box = DiagBox(0, 0, 10, 10))

    @Test
    fun `the recorded state is exactly the production state`() {
        val observation = ScreenObservation(
            state = GameState.POPUP,
            confidence = 0.9f,
            popupKind = PopupKind.GENERIC
        )

        val state = DiagScreenStateEvidence.describe(observation, emptyList())

        assertEquals("POPUP", state.state)
        assertEquals(0.9f, state.confidence, 0.0001f)
        assertEquals("GENERIC", state.popupKind)
    }

    @Test
    fun `a frame that looks like the upgrade panel is still recorded as POPUP`() {
        // This is the exact contradiction Round 3 could not explain: the menu
        // is visible, but the state is POPUP. The recorder must keep POPUP and
        // show the panel anchors beside it, never "correct" the state.
        val observation = ScreenObservation(state = GameState.POPUP, confidence = 0.7f)
        val lines = listOf(
            line("Buildings & Heroes"),
            line("Wall x 254")
        )

        val state = DiagScreenStateEvidence.describe(observation, lines)

        assertEquals("POPUP", state.state)
        assertTrue(state.contributing.contains("upgradePanel:buildingsheroes x1"))
        assertTrue(state.contributing.contains("upgradePanel:wallx x1"))
    }

    @Test
    fun `the popup kind and its buttons are recorded with their boxes`() {
        val observation = ScreenObservation(
            state = GameState.POPUP,
            confidence = 0.8f,
            popupKind = PopupKind.CONNECTION_LOST,
            closeButton = ScreenBox(10, 20, 60, 70),
            confirmButton = ScreenBox(100, 200, 300, 260)
        )

        val state = DiagScreenStateEvidence.describe(observation, emptyList())

        assertEquals("CONNECTION_LOST", state.popupKind)
        assertEquals(DiagBox(10, 20, 60, 70), state.closeButton)
        assertEquals(DiagBox(100, 200, 300, 260), state.confirmButton)
        assertTrue(state.contributing.contains("dialogPopupKind:CONNECTION_LOST"))
        assertTrue(state.contributing.contains("closeButton:(10,20)-(60,70)"))
        assertTrue(state.contributing.contains("confirmButton:(100,200)-(300,260)"))
    }

    @Test
    fun `no popup means no popup anchors`() {
        val observation = ScreenObservation(state = GameState.HOME, confidence = 0.95f)

        val state = DiagScreenStateEvidence.describe(observation, listOf(line("Build")))

        assertNull(state.popupKind)
        assertNull(state.closeButton)
        assertNull(state.confirmButton)
        assertFalse(state.contributing.any { it.startsWith("dialogPopupKind:") })
        assertTrue(state.contributing.any { it.startsWith("keyword:build") })
    }

    @Test
    fun `dialog keywords are counted per occurrence`() {
        val observation = ScreenObservation(state = GameState.POPUP, confidence = 0.6f)
        val lines = listOf(
            line("Connection lost"),
            line("Reload"),
            line("Reload"),
            line("Want to surrender?")
        )

        val state = DiagScreenStateEvidence.describe(observation, lines)

        assertTrue(state.contributing.contains("dialog:connectionlost x1"))
        assertTrue(state.contributing.contains("dialog:reload x2"))
        assertTrue(state.contributing.contains("dialog:wanttosurrender x1"))
    }

    @Test
    fun `a dark frame is recorded as dark`() {
        val observation = ScreenObservation(
            state = GameState.LOADING,
            confidence = 0.5f,
            meanValue = 0.02f,
            meanSaturation = 0.1f
        )

        val state = DiagScreenStateEvidence.describe(observation, emptyList())

        assertTrue(state.contributing.contains("meanValue:dark"))
        assertTrue(!state.contributing.contains("meanValue:bright"))
    }

    @Test
    fun `a bright flat frame is recorded as bright`() {
        val observation = ScreenObservation(
            state = GameState.UNKNOWN,
            confidence = 0.3f,
            meanValue = 0.9f,
            meanSaturation = 0.05f
        )

        val state = DiagScreenStateEvidence.describe(observation, emptyList())

        assertTrue(state.contributing.contains("meanValue:bright"))
        assertTrue(!state.contributing.contains("meanValue:dark"))
    }

    @Test
    fun `the mean values are preserved exactly`() {
        val observation = ScreenObservation(
            state = GameState.HOME,
            confidence = 0.5f,
            meanValue = 0.4321f,
            meanSaturation = 0.1234f
        )

        val state = DiagScreenStateEvidence.describe(observation, emptyList())

        assertEquals(0.4321f, state.meanValue, 0.00001f)
        assertEquals(0.1234f, state.meanSaturation, 0.00001f)
    }

    @Test
    fun `the final contributing entry names the production state`() {
        val observation = ScreenObservation(state = GameState.UPGRADE_PANEL, confidence = 0.85f)

        val state = DiagScreenStateEvidence.describe(observation, emptyList())

        assertEquals("state:UPGRADE_PANEL", state.contributing.last())
    }
}
