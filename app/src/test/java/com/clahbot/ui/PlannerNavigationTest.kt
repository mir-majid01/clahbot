package com.clahbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 4.1 Part 3: one navigation contract for the Village entry.
 *
 * The controller sends `EXTRA_OPEN_PLANNER` for the Village button and
 * `EXTRA_PLANNER_ACTION` for a specific profile action. The Activity used to
 * read only the action extra, so the Village button simply re-opened the
 * dashboard at the top (and, on the build that was installed on the phone, the
 * extra was never read at all). [PlannerRoutes.routeForIntent] is now the single
 * place that decides, and these tests pin its answers.
 */
class PlannerNavigationTest {

    @Test
    fun `a bare open-planner intent targets the planner itself`() {
        val route = PlannerRoutes.routeForIntent(openPlanner = true, action = null, tag = null)

        assertTrue(route is PlannerRoutes.Result.Open)
        assertEquals(PlannerRoutes.OPEN, (route as PlannerRoutes.Result.Open).action)
        assertNull(route.tag)
    }

    @Test
    fun `an intent with nothing planner-related opens nothing`() {
        assertNull(PlannerRoutes.routeForIntent(openPlanner = false, action = null, tag = null))
    }

    @Test
    fun `a malformed empty action is refused rather than opened`() {
        val route = PlannerRoutes.routeForIntent(openPlanner = true, action = "", tag = null)

        assertTrue(route is PlannerRoutes.Result.Refused)
    }

    @Test
    fun `import is a separate action, not the Village entry`() {
        val route = PlannerRoutes.routeForIntent(openPlanner = true, action = "import", tag = null)

        assertEquals("import", (route as PlannerRoutes.Result.Open).action)
        assertNull(route.tag)
    }

    @Test
    fun `a profile action without a profile is refused`() {
        val route = PlannerRoutes.routeForIntent(openPlanner = true, action = "rename", tag = null)

        assertTrue(route is PlannerRoutes.Result.Refused)
    }

    @Test
    fun `an unknown action never opens the dashboard planner`() {
        val route = PlannerRoutes.routeForIntent(openPlanner = true, action = "delete-everything", tag = null)

        assertTrue(route is PlannerRoutes.Result.Refused)
    }

    @Test
    fun `a profile action keeps its tag`() {
        val route = PlannerRoutes.routeForIntent(
            openPlanner = true, action = "export", tag = "#QP2YG0JRJ"
        )

        assertEquals("#QP2YG0JRJ", (route as PlannerRoutes.Result.Open).tag)
    }
}
