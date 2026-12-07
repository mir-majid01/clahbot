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
        assertEquals("not checked (optional)", v.label)
        // Round 4.2: an unchecked tag is telemetry, not a session gate. Only a
        // missing profile selection refuses.
        assertNull(profileRefusalReason(v.activeTag))
        assertEquals(
            "select an imported village profile before starting Auto Walls",
            profileRefusalReason(null),
        )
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
        assertNull(profileRefusalReason(after.activeTag))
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
        // The mismatch is reported for the card, but the selected profile is
        // still usable: the internal profile id is the identity.
        assertNull(profileRefusalReason(mismatched.activeTag))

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
    fun `an unreadable read cannot clear a mismatch or unlock manual confirmation`() {
        val mismatched = applyTagRead(
            ProfileVerification.forProfile(tag),
            PlayerTagRead(rawText = "#LGU09RPC9", tagShaped = true),
        )

        val stillMismatched = applyTagRead(
            mismatched,
            PlayerTagRead(rawText = "", tagShaped = false),
        )

        assertEquals(ProfileVerification.State.MISMATCH, stillMismatched.state)
        assertEquals("#LGU09RPC9", stillMismatched.observedTag)
        assertFalse(stillMismatched.authorizesSession)
        var refused = false
        try {
            applyManualConfirm(stillMismatched)
        } catch (error: IllegalStateException) {
            refused = true
            assertTrue(error.message!!.contains("mismatch"))
        }
        assertTrue(refused)
    }

    @Test
    fun `multiple distinct OCR tags are ambiguous and cannot be manually confirmed`() {
        val read = PlayerTagOcr.extract(listOf("#QP2YG0JRJ", "#LGU09RPC9"))

        assertEquals(PlayerTagRead.Outcome.AMBIGUOUS, read.outcome)
        assertFalse(read.tagShaped)

        val ambiguous = applyTagRead(ProfileVerification.forProfile(tag), read)
        assertEquals(ProfileVerification.State.AMBIGUOUS, ambiguous.state)
        assertFalse(ambiguous.authorizesSession)
        assertTrue(ambiguous.detail.contains("multiple"))

        var refused = false
        try {
            applyManualConfirm(ambiguous)
        } catch (error: IllegalStateException) {
            refused = true
            assertTrue(error.message!!.contains("ambiguous"))
        }
        assertTrue(refused)
    }

    @Test
    fun `a later unreadable read cannot clear an ambiguous identity`() {
        val ambiguous = applyTagRead(
            ProfileVerification.forProfile(tag),
            PlayerTagOcr.extract(listOf("#QP2YG0JRJ", "#LGU09RPC9")),
        )

        val stillAmbiguous = applyTagRead(
            ambiguous,
            PlayerTagRead(rawText = "", tagShaped = false),
        )

        assertEquals(ProfileVerification.State.AMBIGUOUS, stillAmbiguous.state)
        assertFalse(stillAmbiguous.authorizesSession)
        var refused = false
        try {
            applyManualConfirm(stillAmbiguous)
        } catch (error: IllegalStateException) {
            refused = true
        }
        assertTrue(refused)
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
        assertNull(profileRefusalReason(confirmed.activeTag))
    }

    @Test
    fun `manual confirmation is refused before a tag read was attempted`() {
        var threw = false
        try {
            applyManualConfirm(ProfileVerification.forProfile(tag))
        } catch (error: IllegalStateException) {
            threw = true
            assertTrue(error.message!!.contains("attempted"))
        }
        assertTrue(threw)
    }

    @Test
    fun `an OCR verification with a different observed tag never authorizes`() {
        val inconsistent = ProfileVerification(
            activeTag = tag,
            state = ProfileVerification.State.VERIFIED_OCR,
            observedTag = "#LGU09RPC9",
        )

        assertFalse(inconsistent.authorizesSession)
    }

    @Test
    fun `a later unreadable read clears an earlier observed tag`() {
        val verified = applyTagRead(
            ProfileVerification.forProfile(tag),
            PlayerTagRead(rawText = "#QP2YG0JRJ", tagShaped = true),
        )
        val unreadable = applyTagRead(verified, PlayerTagRead(rawText = "", tagShaped = false))

        assertNull(unreadable.observedTag)
        assertFalse(unreadable.authorizesSession)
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
