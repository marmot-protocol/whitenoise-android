package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

/** Search survives a detail visit, while its query and scroll are owned by the account and runtime. */
internal class SettingsSearchSession private constructor(
    private val saved: SavedSearch,
    private val owner: Pair<String?, Int>,
    private val resolveString: (Int) -> String,
    private val eligibility: SettingsSearchEligibility,
    private val origin: SettingsSearchEntry?,
    private val documents: List<SettingsSearchDocument>,
) {
    val showSearch: Boolean get() = saved.open && origin == null
    val query: String get() = saved.query
    val resultList: LazyListState get() = saved.resultList
    val revealed: Boolean get() = saved.revealed

    /** Ranks against the catalog and eligibility captured for the rendered Settings route. */
    @Composable
    fun results(
        open: Boolean,
        query: String,
    ): List<SettingsSearchDocument> = rememberSettingsSearchResults(open, documents, query)

    /** Opening search dismisses a reveal. Closing it clears the query. */
    fun setOpen(open: Boolean) {
        if (open) clearOrigin()
        saved.open = open
        if (!open) saved.query = ""
    }

    /** A changed query starts at the strongest result. Detail return keeps the current viewport. */
    fun editQuery(value: String) {
        val next = value.take(SETTINGS_SEARCH_MAX_QUERY)
        if (next != saved.query) {
            saved.query = next
            resultList.requestScrollToItem(0)
        }
    }

    /** Ends a result reveal while retaining the search query and viewport. */
    fun clearOrigin() {
        saved.originId = null
    }

    /** Consumes home Back when the current composition is revealing a result. */
    fun dismissHomeReveal(): Boolean {
        if (origin == null) return false
        clearOrigin()
        return true
    }

    /** Dismisses a reveal before closing search and lets the shell handle Back once both are gone. */
    fun backFromHome(): Boolean {
        if (dismissHomeReveal()) return true
        val wasOpen = saved.open
        if (wasOpen) setOpen(false)
        return wasOpen
    }

    /** Supplies a reveal only on the matching route and while its prerequisites still hold. */
    fun targetFor(route: SettingsDetail?) = origin?.takeIf { it.destination == route && eligibility.allows(it) }

    /** Keeps a revealed row from scrolling into view again during the same visit. */
    fun markRevealed() {
        saved.revealed = true
    }

    /** Checks whether the tap can hide the keyboard, then whether its result can still navigate. */
    fun select(
        appState: WhiteNoiseAppState,
        entry: SettingsSearchEntry,
        onInteractiveTap: () -> Unit,
    ): Boolean {
        val livePush =
            if (entry.pushRequired) appState.nativePushCapability().isAvailable else eligibility.pushAvailable
        val current = settingsSearchEligibilitySnapshot(appState, livePush)
        val interactive = !appState.signOutInProgress && !appState.appLock.screenVisible && !appState.wipeInProgress
        if (!current.allows(entry) || !interactive) return false
        onInteractiveTap()
        val currentDocument =
            prepareSettingsSearch(
                listOf(entry),
                settingsSearchEligibilitySnapshot(appState, eligibility.pushAvailable),
                resolveString,
            )
        val stillMatches =
            owner == (appState.activeAccountRef to appState.runtimeGeneration) &&
                searchSettings(currentDocument, saved.query).isNotEmpty()
        if (stillMatches) {
            saved.originId = entry.id
            saved.revealed = false
        }
        return stillMatches
    }

    private class SavedSearch(
        open: MutableState<Boolean>,
        query: MutableState<String>,
        originId: MutableState<String?>,
        val resultList: LazyListState,
        revealed: MutableState<Boolean>,
    ) {
        var open by open
        var query by query
        var originId by originId
        var revealed by revealed
    }

    companion object {
        /** Restores the saved fields above route motion using the active account and runtime as inputs. */
        @Composable
        fun rememberSession(appState: WhiteNoiseAppState): SettingsSearchSession {
            val resources = LocalContext.current.resources
            val owner = appState.activeAccountRef to appState.runtimeGeneration
            val open = rememberSaveable(owner.first, owner.second) { mutableStateOf(false) }
            val query = rememberSaveable(owner.first, owner.second) { mutableStateOf("") }
            val originId = rememberSaveable(owner.first, owner.second) { mutableStateOf<String?>(null) }
            val resultList =
                rememberSaveable(owner.first, owner.second, saver = LazyListState.Saver) { LazyListState() }
            val revealed = rememberSaveable(owner.first, owner.second) { mutableStateOf(false) }
            val saved =
                remember(open, query, originId, resultList, revealed) {
                    SavedSearch(open, query, originId, resultList, revealed)
                }
            val catalog = rememberDeferredSettingsCatalog(saved.open || saved.originId != null)
            val origin = saved.originId?.let { id -> catalog.firstOrNull { it.id == id } }
            val eligibility = settingsSearchEligibility(appState, saved.open)
            val configuration = LocalConfiguration.current
            val documents =
                remember(saved.open, configuration, eligibility, catalog) {
                    prepareSettingsSearchIfOpen(saved.open, catalog, eligibility, resources::getString)
                }
            val session =
                remember(saved, owner, resources, eligibility, origin, documents) {
                    SettingsSearchSession(saved, owner, resources::getString, eligibility, origin, documents)
                }
            LaunchedEffect(appState.appLock.screenVisible, appState.signOutInProgress, appState.wipeInProgress) {
                if (appState.appLock.screenVisible || appState.signOutInProgress || appState.wipeInProgress) {
                    session.setOpen(false)
                    session.clearOrigin()
                }
            }
            return session
        }
    }
}
