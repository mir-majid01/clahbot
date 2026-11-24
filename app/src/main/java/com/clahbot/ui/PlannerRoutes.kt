package com.clahbot.ui

/**
 * The floating controller's Village Planner routes.
 *
 * One table decides which dashboard action a controller gesture opens and
 * whether that action needs a profile tag. The service, the intent reader and
 * the dashboard all read it, so a menu entry can never open an action the
 * dashboard does not handle, and a profile-scoped action can never be sent
 * without naming the profile it applies to.
 *
 * This is routing only: it never imports, exports, verifies or deletes
 * anything by itself.
 */
object PlannerRoutes {

    const val SWITCH = "switch"
    const val RENAME = "rename"
    const val EDIT_JSON = "edit"
    const val EXPORT = "export"
    const val DELETE = "delete"
    const val IMPORT = "import"
    const val VERIFY = "verify"

    /**
     * Pseudo-action: "open the planner, nothing else". The controller's Village
     * entry sends this, and the dashboard maps it back to "no action" while
     * still scrolling to the planner card.
     */
    const val OPEN = "open"

    /** Actions the dashboard implements, in menu order. */
    private val ACTIONS: Map<String, Boolean> = linkedMapOf(
        SWITCH to true,
        RENAME to true,
        EDIT_JSON to true,
        EXPORT to true,
        DELETE to true,
        IMPORT to false,
        VERIFY to false,
    )

    /** True when the dashboard has a handler for [action]. */
    fun accepts(action: String?): Boolean = action != null && ACTIONS.containsKey(action)

    /** True when the action applies to one saved profile and needs its tag. */
    fun requiresProfile(action: String): Boolean = ACTIONS[action] == true

    /**
     * Resolves one controller gesture into the extras the dashboard needs.
     *
     * Unknown actions are refused. A profile-scoped action without a tag is
     * refused instead of opening the dashboard with an ambiguous target.
     */
    fun resolve(action: String?, tag: String?): Result = when {
        !accepts(action) -> Result.Refused("unknown planner action: ${action ?: "none"}")
        requiresProfile(action!!) && tag.isNullOrBlank() ->
            Result.Refused("$action needs a selected profile")
        requiresProfile(action) -> Result.Open(action, tag)
        else -> Result.Open(action, null)
    }

    /**
     * Resolves what a controller intent asks for.
     *
     * `openPlanner` is the bare "open the planner" extra; `action`/`tag` carry
     * a specific request. Returns null when the intent asks for nothing.
     *
     * This is the single place the navigation contract lives, so the extra the
     * controller sends and the destination the dashboard opens cannot drift
     * apart (Round 4.1: the extra was sent but never read, so Village only
     * re-opened the dashboard at the top).
     */
    fun routeForIntent(openPlanner: Boolean, action: String?, tag: String?): Result? = when {
        action == null -> if (openPlanner) Result.Open(OPEN, null) else null
        else -> resolve(action, tag)
    }

    sealed interface Result {
        data class Open(val action: String, val tag: String?) : Result
        data class Refused(val reason: String) : Result
    }
}
