package com.clahbot.walls

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 4.4 Stage 5 — the guard rail on the one switch that can spend without
 * a second human tap.
 *
 * The final game confirmation tap is the only place in the app where a tap
 * spends real resources without the user pressing anything. It is gated by
 * [WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED], which stays FALSE until a
 * physical device validation proves BOTH:
 *
 *  - the row selection lands on the APPROVED wall (the "Wall (Level N)" label
 *    of the selected wall matches the approved row), and
 *  - the intermediate confirmation panel is detected reliably (the upgrade
 *    question, the cost and the currency are read from the game's own panel).
 *
 * The machine-level behaviour (the dialog is validated, the spend tap is
 * withheld, a SAFETY_STOPPED event is recorded) is covered by
 * [AutoWallsMachineTest]. The runtime-level behaviour (the confirm tap is
 * never dispatched) is covered by [AutoWallsRuntimeTest]. This file guards
 * the thing neither of those can see: the PRODUCTION wiring.
 *
 * These tests are deliberately FAILING if someone enables the spend. Enabling
 * it is allowed, but only together with a device validation report — and then
 * this file must be updated with a reference to that report.
 */
class WallConfirmPolicyTest {

    @Test
    fun `the production switch is OFF until device validation exists`() {
        assertFalse(
            "WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED is TRUE. The final " +
                "confirmation tap spends real resources without a second human " +
                "tap. It may only be enabled after a device validation report " +
                "proves the row selection and the intermediate confirmation " +
                "panel — update this test with a reference to that report.",
            WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED
        )
    }

    @Test
    fun `the disabled reason names what still has to be proven`() {
        val reason = WallConfirmPolicy.FINAL_CONFIRMATION_DISABLED_REASON
        assertTrue(reason.contains("device validation"))
        assertTrue(reason.contains("row selection"))
        assertTrue(reason.contains("confirmation panel"))
    }

    @Test
    fun `the service wires the switch instead of a literal`() {
        // The constant above is only a guard if the production code READS it.
        // A literal `true` at the call site would silently re-enable the spend
        // while this file still says FALSE.
        val source = sourceFile("com/clahbot/service/FloatingMenuService.kt").readText()
        val code = stripComments(source)

        assertTrue(
            "FloatingMenuService must pass WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED " +
                "to the runtime",
            code.contains("allowFinalConfirmation = WallConfirmPolicy.FINAL_CONFIRMATION_ENABLED")
        )
        assertFalse(
            "FloatingMenuService must not pass a literal true for allowFinalConfirmation",
            code.contains("allowFinalConfirmation = true")
        )
    }

    @Test
    fun `the runtime default withholds the final tap`() {
        // A caller that forgets to pass the flag must not get a spending
        // runtime by accident, so the constructor default is false too.
        val source = sourceFile("com/clahbot/walls/AutoWallsRuntime.kt").readText()
        val code = stripComments(source)

        assertTrue(
            "AutoWallsRuntime must declare allowFinalConfirmation with a false default",
            code.contains("allowFinalConfirmation: Boolean = false")
        )
    }

    @Test
    fun `no production file enables the final confirmation directly`() {
        // Belt and braces: no wall source may set the flag to a literal true.
        val offenders = wallSources()
            .filter { file ->
                val code = stripComments(file.readText())
                code.contains("allowFinalConfirmation = true") ||
                    code.contains("allowFinalTap = true")
            }
            .map { it.name }

        assertTrue(
            "these production files enable the final confirmation tap directly: $offenders",
            offenders.isEmpty()
        )
    }

    @Test
    fun `the machine reports the safety stop instead of a tap`() {
        // With the final tap withheld, a validated confirmation must produce
        // CONFIRMATION_VALIDATED (the panel WAS read) and then SAFETY_STOPPED
        // (the spend tap was NOT dispatched) — never ATTEMPTED.
        val candidate = WallCandidate(
            id = "wall-17-gold",
            level = 17,
            targetLevel = 18,
            price = 2_500_000L,
            currency = "gold",
            listIndex = 0,
            confidence = 0.9f,
            count = 317,
            title = "Wall x 317",
        )
        val machine = AutoWallsMachine(
            config = AutoWallsConfig(enabled = true, allowTapping = true),
        )
        // The machine only reaches the confirmation after the trigger passes.
        machine.onTrigger(
            TriggerEvaluation(
                listOf(TriggerCondition("attacks", true, "10 attacks since the last verified upgrade"))
            )
        )
        machine.onRows(listOf(candidate))
        machine.onRowTapResult(true)

        val lines = listOf(
            OcrLine("Upgrade Wall to Level 17?", OcrBox(300, 20, 900, 60), emptyList()),
            OcrLine("CONFIRM", OcrBox(760, 560, 880, 590), emptyList()),
            OcrLine("2 500 000", OcrBox(760, 592, 880, 622), emptyList()),
        )
        // The cost row carries the gold icon, as it does on the real capture.
        val action = machine.onConfirmation(lines, allowFinalTap = false, currencyAt = { box ->
            if (box.top in 588..630) "gold" else null
        })

        assertEquals(AutoWallsState.SAFETY_BLOCKED, machine.state)
        assertTrue(
            "the validation must be recorded",
            machine.events.any { it.status == WallEventStatus.CONFIRMATION_VALIDATED }
        )
        assertEquals(WallEventStatus.SAFETY_STOPPED, machine.events.last().status)
        assertFalse(
            "no spend may be attempted while the tap is withheld",
            machine.events.any { it.status == WallEventStatus.ATTEMPTED }
        )
        assertTrue(
            "the stop must be an Action.Stop",
            action is AutoWallsMachine.Action.Stop
        )
    }

    // ---- source helpers -----------------------------------------------------

    /** Finds a production source file, whether the test runs from the repo root
     *  or from the app module. */
    private fun sourceFile(relative: String): File {
        val candidates = listOf(
            File("src/main/java/$relative"),
            File("app/src/main/java/$relative")
        )
        var base: File? = File(".").absoluteFile
        while (base != null) {
            for (candidate in candidates) {
                val file = File(base, candidate.path)
                if (file.isFile) return file
            }
            base = base.parentFile
        }
        throw AssertionError(
            "production source not found (looked for " +
                candidates.joinToString { it.path } + " from ${File(".").absolutePath})"
        )
    }

    /** Every production source under the walls package. */
    private fun wallSources(): List<File> {
        val candidates = listOf(
            File("src/main/java/com/clahbot/walls"),
            File("app/src/main/java/com/clahbot/walls")
        )
        var base: File? = File(".").absoluteFile
        while (base != null) {
            for (candidate in candidates) {
                val dir = File(base, candidate.path)
                if (dir.isDirectory) {
                    return dir.walkTopDown()
                        .filter { it.isFile && it.extension == "kt" }
                        .toList()
                }
            }
            base = base.parentFile
        }
        throw AssertionError(
            "the walls source directory was not found (looked for " +
                candidates.joinToString { it.path } + " from ${File(".").absolutePath})"
        )
    }

    /**
     * Removes comments and string literals so only real code is searched: a
     * mention of "allowFinalConfirmation = true" inside a comment or a string
     * must not fail the guard.
     */
    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        var inLineComment = false
        var inBlockComment = false
        var inString = false
        var inRawString = false
        while (i < source.length) {
            val c = source[i]
            val next = if (i + 1 < source.length) source[i + 1] else '\u0000'
            when {
                inLineComment -> {
                    if (c == '\n') {
                        inLineComment = false
                        out.append(c)
                    }
                    i++
                }
                inBlockComment -> {
                    if (c == '*' && next == '/') {
                        inBlockComment = false
                        i += 2
                    } else {
                        if (c == '\n') out.append(c)
                        i++
                    }
                }
                inRawString -> {
                    if (c == '"' && source.startsWith("\"\"\"", i)) {
                        inRawString = false
                        i += 3
                    } else {
                        if (c == '\n') out.append(c)
                        i++
                    }
                }
                inString -> {
                    if (c == '\\') {
                        i += 2
                    } else if (c == '"') {
                        inString = false
                        i++
                    } else {
                        if (c == '\n') out.append(c)
                        i++
                    }
                }
                else -> when {
                    c == '/' && next == '/' -> {
                        inLineComment = true
                        i += 2
                    }
                    c == '/' && next == '*' -> {
                        inBlockComment = true
                        i += 2
                    }
                    source.startsWith("\"\"\"", i) -> {
                        inRawString = true
                        i += 3
                    }
                    c == '"' -> {
                        inString = true
                        i++
                    }
                    else -> {
                        out.append(c)
                        i++
                    }
                }
            }
        }
        return out.toString()
    }
}
