package com.clahbot.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The isolation guarantee of the diagnostic mode.
 *
 * The whole point of the Round 3.1 capture is that it only READS the screen.
 * This test proves it structurally rather than by reading the code: every
 * source file in the diagnostic package is stripped of comments and string
 * literals and then searched for the identifiers that could touch the game.
 *
 * If somebody later adds a gesture, a tap, a scroll or a wall-upgrade call to
 * this package, this test fails.
 */
class DiagIsolationTest {

    /**
     * Identifiers that could change the game screen. Matching is done on whole
     * identifiers, so a harmless word that merely contains one of them does
     * not trip the test.
     */
    private val forbiddenIdentifiers = listOf(
        "dispatchGesture",
        "swipeOnScreen",
        "GameInput",
        "GestureAuthority",
        "GestureCommand",
        "GestureResult",
        "MacroPlayer",
        "Tap",
        "tapBox",
        "UpgradeConfirmation",
        "setAllowWallTapping",
        "allowTapping",
        "AutoWallsRuntime",
        "AutoWallsScanner",
        "ScanGate",
        "enqueueAndAwait",
        "startWallTxn"
    )

    @Test
    fun `the diagnostic package contains no gesture, tap or upgrade identifier`() {
        val dir = diagSourceDir()
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".kt") }
        assertTrue("no Kotlin sources found in ${dir.path}", !files.isNullOrEmpty())

        val violations = ArrayList<String>()
        for (file in files!!.sortedBy { it.name }) {
            val code = stripCommentsAndStrings(file.readText())
            for (identifier in forbiddenIdentifiers) {
                val pattern = Regex("(?<![A-Za-z0-9_])${Regex.escape(identifier)}(?![A-Za-z0-9_])")
                if (pattern.containsMatchIn(code)) {
                    violations += "${file.name} references '$identifier'"
                }
            }
        }
        assertTrue(
            "the diagnostic package must stay read-only, found:\n" + violations.joinToString("\n"),
            violations.isEmpty()
        )
    }

    @Test
    fun `the diagnostic package declares no gesture, tap, scroll or upgrade method`() {
        val dir = diagSourceDir()
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".kt") }!!
        val forbiddenWords = listOf("gesture", "dispatch", "swipe", "scroll", "tap", "upgrade", "confirm")

        val violations = ArrayList<String>()
        for (file in files.sortedBy { it.name }) {
            val code = stripCommentsAndStrings(file.readText())
            for (match in Regex("fun\\s+([A-Za-z0-9_]+)").findAll(code)) {
                val name = match.groupValues[1].lowercase()
                for (word in forbiddenWords) {
                    if (name.contains(word)) violations += "${file.name} declares fun ${match.groupValues[1]}"
                }
            }
        }
        assertTrue(
            "the diagnostic package must not declare a screen-touching method, found:\n" +
                violations.joinToString("\n"),
            violations.isEmpty()
        )
    }

    @Test
    fun `the diagnostic package never references the wall runtime or scanner`() {
        val dir = diagSourceDir()
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".kt") }!!
        val joined = files.joinToString("\n") { stripCommentsAndStrings(it.readText()) }

        // The scan *constants* are allowed (the diagnostic records them), but
        // the runtime and the scanner — the parts that actually move the game
        // — are not.
        assertTrue(!joined.contains("AutoWallsRuntime"))
        assertTrue(!joined.contains("AutoWallsScanner"))
        assertTrue(!joined.contains("WallSelection"))
        assertTrue(!joined.contains("WallTransaction"))
    }

    @Test
    fun `the diagnostic source directory exists`() {
        val dir = diagSourceDir()
        assertTrue("diagnostic sources not found", dir.isDirectory)
        assertTrue("no sources in ${dir.path}", dir.listFiles()!!.isNotEmpty())
    }

    /** Finds the diagnostic sources, whether the test runs from the repo root
     *  or from the app module. */
    private fun diagSourceDir(): File {
        val relative = listOf(
            File("src/main/java/com/clahbot/diag"),
            File("app/src/main/java/com/clahbot/diag")
        )
        var base: File? = File(".").absoluteFile
        while (base != null) {
            for (candidate in relative) {
                val dir = File(base, candidate.path)
                if (dir.isDirectory) return dir
            }
            base = base.parentFile
        }
        throw AssertionError(
            "diagnostic source directory not found (looked for " +
                relative.joinToString { it.path } + " from ${File(".").absolutePath})"
        )
    }

    /**
     * Removes comments and string literals so only real code is searched.
     * Written as a small state machine because the obvious regexes get
     * confused by a line-comment marker inside a string and by a
     * block-comment opener inside a comment.
     */
    private fun stripCommentsAndStrings(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        var state = State.CODE
        while (i < source.length) {
            val c = source[i]
            val next = if (i + 1 < source.length) source[i + 1] else '\u0000'
            when (state) {
                State.CODE -> when {
                    c == '/' && next == '/' -> {
                        state = State.LINE_COMMENT
                        i++
                    }
                    c == '/' && next == '*' -> {
                        state = State.BLOCK_COMMENT
                        i++
                    }
                    c == '"' && source.startsWith("\"\"\"", i) -> {
                        state = State.TRIPLE_STRING
                        i += 2
                    }
                    c == '"' -> {
                        state = State.STRING
                    }
                    c == '\'' -> {
                        state = State.CHAR
                    }
                    else -> out.append(c)
                }
                State.LINE_COMMENT -> {
                    if (c == '\n') {
                        state = State.CODE
                        out.append(c)
                    }
                }
                State.BLOCK_COMMENT -> {
                    if (c == '*' && next == '/') {
                        state = State.CODE
                        i++
                    }
                }
                State.STRING -> {
                    if (c == '\\') {
                        i++
                    } else if (c == '"') {
                        state = State.CODE
                    }
                }
                State.TRIPLE_STRING -> {
                    if (c == '"' && source.startsWith("\"\"\"", i)) {
                        state = State.CODE
                        i += 2
                    }
                }
                State.CHAR -> {
                    if (c == '\\') {
                        i++
                    } else if (c == '\'') {
                        state = State.CODE
                    }
                }
            }
            i++
        }
        return out.toString()
    }

    private enum class State { CODE, LINE_COMMENT, BLOCK_COMMENT, STRING, TRIPLE_STRING, CHAR }

    @Test
    fun `the comment stripper really removes comments`() {
        val stripped = stripCommentsAndStrings(
            """
            // dispatchGesture here
            /* swipeOnScreen here */
            val ok = "dispatchGesture in a string"
            val also = 'x'
            """.trimIndent()
        )
        assertTrue("a line comment must be stripped", !stripped.contains("dispatchGesture"))
        assertTrue("a block comment must be stripped", !stripped.contains("swipeOnScreen"))
        val meaningful = stripped.lines().map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals(listOf("val ok =", "val also ="), meaningful)
    }
}
