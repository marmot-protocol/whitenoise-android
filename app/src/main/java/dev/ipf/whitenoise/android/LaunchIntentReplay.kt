package dev.ipf.whitenoise.android

import android.content.Intent
import android.os.Bundle
import androidx.savedstate.SavedStateRegistry
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder

/**
 * Decides whether a recreated [MainActivity] routes the intent it gets back (#4509). After process death Android hands
 * back the task's launch intent, not the one the Activity last held, and the retained state that kept a pending route
 * is gone. The launch intent is therefore routed again only when the route it started was still pending, and no newer
 * route had been accepted, when the Activity saved its state. A handled or superseded launch intent is never routed
 * again; links, choosers, invitations and shares with a saved restore token are restored from their own saved state.
 *
 * [routeGeneration] advances for every accepted route. [pendingRoutes] lists what an inbound intent can leave pending
 * (a notification tap, a held pin tap, a Devices request, an update tap, a profile chooser, a share not yet saved),
 * each null once settled.
 */
internal class LaunchIntentReplay(
    private val routeGeneration: () -> Long,
    private val pendingRoutes: () -> List<Any?>,
) {
    private var launchGeneration: Long? = null
    private var launchRoutes: List<Any?> = emptyList()

    /**
     * Saves whether the launch route is still pending and returns whether this Activity may route the intent it was
     * created with: always on a first creation ([savedState] is null), else only when that route was saved pending.
     */
    fun attach(
        registry: SavedStateRegistry,
        savedState: Bundle?,
    ): Boolean {
        val restored = registry.consumeRestoredStateForKey(SAVED_STATE_KEY)
        registry.registerSavedStateProvider(SAVED_STATE_KEY) {
            Bundle().apply { putBoolean(LAUNCH_PENDING_KEY, launchRoutePending()) }
        }
        return savedState == null || restored?.getBoolean(LAUNCH_PENDING_KEY) == true
    }

    /** Records what routing the creation intent left pending; when it was not [routed], nothing can replay it. */
    fun launched(routed: Boolean) {
        launchGeneration = routeGeneration().takeIf { routed }
        launchRoutes = pendingRoutes()
    }

    /**
     * Wraps the replay of a tap held for the App Lock decision. When no route has been accepted since the launch, the
     * held tap is the launch intent's, so what it leaves pending still restores the launch intent after process death.
     */
    fun continuing(route: (Intent) -> Unit): (Intent) -> Unit =
        { intent ->
            val continuesLaunch = launchGeneration == routeGeneration()
            route(intent)
            if (continuesLaunch) launched(routed = true)
        }

    /** True while the newest route is the launch intent's and something it started is still pending. */
    fun launchRoutePending(): Boolean =
        launchGeneration == routeGeneration() &&
            pendingRoutes().zip(launchRoutes).any { (now, atLaunch) -> now != null && now == atLaunch }

    private companion object {
        const val SAVED_STATE_KEY = "launch_intent_replay"
        const val LAUNCH_PENDING_KEY = "launch_route_pending"
    }
}

/**
 * The id of the unresolved share whose encrypted restore token is not saved yet; only its launch intent can restore it.
 * The id stays stable while the import updates the request, for example with a storage error.
 */
internal val MainShellStateHolder.unsavedShareRoute: String?
    get() = visibleShareRequest?.requestId?.takeIf { it != pendingShareRequestId }
