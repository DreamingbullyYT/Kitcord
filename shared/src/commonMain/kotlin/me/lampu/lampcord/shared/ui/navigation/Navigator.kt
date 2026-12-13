package me.lampu.lampcord.shared.ui.navigation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.navigation3.runtime.NavKey

class Navigator(
    val state: NavigationState,
) {
    val canGoBack: Boolean
        get() {
            val stack = state.backStacks[state.topLevelRoute] ?: return false
            return stack.isNotEmpty() &&
                (stack.lastOrNull() != state.topLevelRoute || state.topLevelRoute != state.startRoute)
        }

    val canGoBackInStack: Boolean
        get() {
            val stack = state.backStacks[state.topLevelRoute] ?: return false
            return stack.lastOrNull() != state.topLevelRoute
        }

    fun navigate(route: NavKey) {
        val topLevelKey = state.backStacks.keys.find { it::class == route::class }
        if (topLevelKey != null) {
            if (state.topLevelRoute::class == route::class) {
                val stack = state.backStacks.getValue(topLevelKey)
                while (stack.size > 1) stack.removeLastOrNull()
            }
            state.topLevelRoute = topLevelKey
        } else {
            val stack = state.backStacks[state.topLevelRoute] ?: return
            if (stack.lastOrNull() != route) {
                stack.add(route)
            }
        }
    }

    /**
     * Returns to a route already represented by a top-level stack or the current
     * stack. Top-level stacks are reset to their root so stale detail routes do
     * not reappear when the user returns to that tab.
     */
    fun goBackTo(route: Screen): Boolean {
        val targetTopLevelStack = state.backStacks[route]
        if (targetTopLevelStack != null) {
            state.topLevelRoute = route
            while (targetTopLevelStack.size > 1) targetTopLevelStack.removeLastOrNull()
            return true
        }

        val currentStack = state.backStacks[state.topLevelRoute] ?: return false
        val targetIndex = currentStack.indexOfLast { it == route }
        if (targetIndex < 0) return false
        while (currentStack.size > targetIndex + 1) currentStack.removeLastOrNull()
        return true
    }

    fun goBack(): Boolean {
        val currentStack =
            state.backStacks[state.topLevelRoute]
                ?: error("Stack for ${state.topLevelRoute} not found")
        val currentRoute = currentStack.last()

        if (currentRoute == state.topLevelRoute) {
            if (state.topLevelRoute == state.startRoute) return false
            state.topLevelRoute = state.startRoute
        } else {
            currentStack.removeLastOrNull()
        }
        return true
    }
}
