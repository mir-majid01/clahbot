package com.clahbot.walls.village

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure state-machine tests for the account verification model. */
class ProfileVerificationTest {

    private val tag = "#QP2YG0JRJ"

    @Test
    fun `fresh verification for a profile is unauthorized`() {
        val v = ProfileVerification.forProfile("qp2yg0jrj")
        assertEquals("#QP2YG0JRJ", v.activeTag)
        assertEquals(ProfileVerification.State.NONE, v.state)
        assertFalse(v.authorizesSession)
        assertEquals("not verified", v.label)
        assertEquals("verify the account on the profile screen before starting Auto Walls", sessionRefusalReason(v))
    }

    @Test
    fun `matching OCR read verifies the session`() {
        val after = applyTagRead(
            ProfileVerification.forProfile(tag),
            PlayerTagRead(rawText = " #qp2yg0jrj ", tagShaped = true),
        )
        assertEquals(ProfileVerification.State.VERIFIED_OCR, after.state)
        assertEquals("#QP2YG0JRJ", after.observedTag)
        assertTrue(after.authorizesSession)
        assertNull(sessionRefusalReason(after))
    }

    @Test
    fun `unreadable tag keeps state none with a readable detail`() {
        val after = applyTagRead(
            ProfileVerification.forProfile(tag),
            PlayerTagRead(rawText = "  ", tagShaped = false),
            nowDetail = "OCR saw 0 tag-shaped lines",
        )
        assertEquals(ProfileVerification.State.NONE, after.state)
        assertNull(after.observedTag)
        assertFalse(after.authorizesSession)
        assertTrue(after.detail.contains("not readable"))
        assertTrue(after.detail.contains("OCR saw 0 tag-shaped lines"))
    }

    @Test
    fun `mismatched tag blocks and cannot be manually confirmed`() {
        val mismatched = applyTagRead(
            ProfileVerification.forProfile(tag),
            PlayerTagRead(rawText = "#LGU09RPC9", tagShaped = true),
        )
        assertEquals(ProfileVerification.State.MISMATCH, mismatched.state)
        assertFalse(mismatched.authorizesSession)
        assertEquals(
            "player tag mismatch (#LGU09RPC9 ≠ #QP2YG0JRJ); re-select the profile on the correct device",
            sessionRefusalReason(mismatched),
        )

        var threw = false
        try {
            applyManualConfirm(mismatched)
        } catch (e: IllegalStateException) {
            threw = true
            assertTrue(e.message!!.contains("re-select"))
        }
        assertTrue(threw)
    }

    @Test
    fun `unreadable tag can be manually confirmed into an unverified label`() {
        val unreadable = applyTagRead(
            ProfileVerification.forProfile(tag),
            PlayerTagRead(rawText = "", tagShaped = false),
        )
        val confirmed = applyManualConfirm(unreadable)
        assertEquals(ProfileVerification.State.VERIFIED_MANUAL, confirmed.state)
        assertTrue(confirmed.authorizesSession)
        assertEquals("unverified (manually confirmed)", confirmed.label)
        assertNull(sessionRefusalReason(confirmed))
    }

    @Test
    fun `verification requires an active profile`() {
        val orphan = ProfileVerification(activeTag = null)
        val after = applyTagRead(orphan, PlayerTagRead(rawText = "#QP2YG0JRJ", tagShaped = true))
        assertEquals(ProfileVerification.State.NONE, after.state)
        assertFalse(after.authorizesSession)
        assertEquals("no active profile selected", after.detail)
    }

    @Test
    fun `state is independent from the wall scanner`() {
        // The model carries no scanner/screen state — only identity evidence.
        val fields = ProfileVerification::class.java.declaredFields.map { it.name }
        assertTrue(fields.none { it.contains("scan", ignoreCase = true) || it.contains("wall", ignoreCase = true) })
    }
}
