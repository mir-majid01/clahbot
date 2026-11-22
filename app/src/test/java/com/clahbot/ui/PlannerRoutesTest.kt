package com.clahbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The floating controller's three-dot menu and its direct Verify/Import
 * actions must all reach a dashboard handler, and a profile-scoped action must
 * never be sent without naming the profile.
 */
class PlannerRoutesTest {

    private val profileScoped = listOf(
        PlannerRoutes.SWITCH,
        PlannerRoutes.RENAME,
        PlannerRoutes.EDIT_JSON,
        PlannerRoutes.EXPORT,
        PlannerRoutes.DELETE,
    )

    @Test
    fun `profile menu actions are all accepted and need a tag`() {
        for (action in profileScoped) {
            assertTrue("$action must be routable", PlannerRoutes.accepts(action))
            assertTrue("$action must need a profile", PlannerRoutes.requiresProfile(action))
            val refused = PlannerRoutes.resolve(action, null)
            assertTrue("$action without a tag must be refused", refused is PlannerRoutes.Result.Refused)
            val blank = PlannerRoutes.resolve(action, "   ")
            assertTrue("$action with a blank tag must be refused", blank is PlannerRoutes.Result.Refused)

            val open = PlannerRoutes.resolve(action, "#QP2YG0JRJ")
            assertTrue(open is PlannerRoutes.Result.Open)
            open as PlannerRoutes.Result.Open
            assertEquals(action, open.action)
            assertEquals("#QP2YG0JRJ", open.tag)
        }
    }

    @Test
    fun `verify and import do not require a selected profile`() {
        for (action in listOf(PlannerRoutes.VERIFY, PlannerRoutes.IMPORT)) {
            assertTrue(PlannerRoutes.accepts(action))
            assertFalse(PlannerRoutes.requiresProfile(action))
            val open = PlannerRoutes.resolve(action, null)
            assertTrue(open is PlannerRoutes.Result.Open)
            open as PlannerRoutes.Result.Open
            assertEquals(action, open.action)
            assertEquals(null, open.tag)
            // A stray tag is dropped rather than applied to an account-wide action.
            val withTag = PlannerRoutes.resolve(action, "#QP2YG0JRJ") as PlannerRoutes.Result.Open
            assertEquals(null, withTag.tag)
        }
    }

    @Test
    fun `unknown and missing actions are refused`() {
        assertFalse(PlannerRoutes.accepts(null))
        assertFalse(PlannerRoutes.accepts(""))
        assertFalse(PlannerRoutes.accepts("upgrade"))
        assertTrue(PlannerRoutes.resolve("upgrade", null) is PlannerRoutes.Result.Refused)
        assertTrue(PlannerRoutes.resolve(null, "#QP2YG0JRJ") is PlannerRoutes.Result.Refused)
        assertFalse(PlannerRoutes.requiresProfile("upgrade"))
    }

    /**
     * The dashboard's `LaunchedEffect` handles exactly these strings. If a route
     * is added here without a handler (or vice versa) the controller would open
     * a planner state that silently does nothing.
     */
    @Test
    fun `route table matches the dashboard action strings`() {
        val dashboardHandled = setOf("verify", "import", "export", "switch", "rename", "edit", "delete")
        val routed = profileScoped + PlannerRoutes.IMPORT + PlannerRoutes.VERIFY
        assertEquals(dashboardHandled, routed.toSet())
    }
}
