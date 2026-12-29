package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute

/**
 * Saved state for the open Settings pages ([places], home excluded): a page below the top keeps its saved state, such
 * as its scroll position or a search query, for the Back that returns to it, and loses it once it leaves the stack.
 */
@Composable
internal fun rememberSettingsPageState(places: List<ShellRoute.Settings>): SaveableStateHolder {
    val pageState = rememberSaveableStateHolder()
    val pageKeys = places.map(::settingsPageStateKey).toSet()
    val retainedPageKeys = remember { mutableSetOf<String>() }
    SideEffect {
        (retainedPageKeys - pageKeys).forEach(pageState::removeState)
        retainedPageKeys.retainAll(pageKeys)
        retainedPageKeys += pageKeys
    }
    return pageState
}

/** Clears saved drafts when an in-place Settings editor gives way to another page. */
internal val LocalDiscardSettingsPageState = staticCompositionLocalOf<() -> Unit> { {} }

/** Supplies a page-scoped discard callback without changing the saved-state keys of its contents. */
@Composable
internal fun rememberSettingsPageDiscard(
    pageState: SaveableStateHolder,
    place: ShellRoute.Settings,
): ProvidedValue<() -> Unit> =
    remember(pageState, place) {
        LocalDiscardSettingsPageState provides { pageState.removeState(settingsPageStateKey(place)) }
    }

/** The current Settings opener chain supplies the depth for nested route motion. */
internal fun settingsPageMotionDepth(places: List<ShellRoute.Settings>): (SettingsDetail?) -> Int =
    { route -> places.indexOfLast { it.detail == route }.takeIf { it >= 0 }?.plus(1) ?: settingsDetailDepth(route) }

/** The saved-state key of one open Settings page: its destination and, for a one-item page, its item. */
internal fun settingsPageStateKey(place: ShellRoute.Settings): String {
    val item = place.arg?.let { ":$it" }.orEmpty()
    return "settings-page:" + place.detail?.name + item
}
