package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.NotificationProfileQuickSheet

/**
 * Holds a tile tap until the normal app lock has allowed private content to appear. Retained, because the Activity
 * clears the tile intent, so a recreation during the lock decision still opens the chooser.
 */
internal class NotificationProfileTileRoute : ViewModel() {
    var pending by mutableStateOf(false)
        private set

    /** The queued chooser as a pending route, null once none is queued. */
    val route: Boolean? get() = pending.takeIf { it }

    /** Clears a queued chooser when a newer notification or internal route supersedes it. */
    fun dismiss() {
        pending = false
    }

    /** Queues the chooser on an authenticated tile launch. */
    fun accept(
        intent: Intent?,
        tokens: NotificationTapTokens,
    ): Boolean {
        val authorized =
            intent?.action == ACTION_OPEN &&
                tokens.isValid(TAP_KEY, intent.getStringExtra(EXTRA_TAP_TOKEN))
        if (authorized) pending = true
        return authorized
    }

    @Composable
    @Suppress("FunctionNaming")
    fun Content(state: WhiteNoiseAppState) {
        val isReady = state.phase == AppPhase.Ready && state.appInForeground && state.activeAccountRef != null
        val canShow = pending && !state.appLock.screenVisible && !state.appLock.evaluationPending
        if (isReady && canShow) {
            NotificationProfileQuickSheet(state, onDismiss = { pending = false })
        }
    }

    companion object {
        const val ACTION_OPEN = "dev.ipf.whitenoise.android.action.OPEN_NOTIFICATION_PROFILE_CHOOSER"
        private const val EXTRA_TAP_TOKEN = "dev.ipf.whitenoise.android.extra.NOTIFICATION_PROFILE_TILE_TOKEN"
        internal const val TAP_KEY = "notification-profile-tile"
        private const val DEVICE_TOKEN_OWNER = "__device_notification_profile_tile__"

        /** Builds an authenticated Quick Settings tile handoff intent for [MainActivity]. */
        fun intent(context: Context): Intent =
            Intent(context, MainActivity::class.java).apply {
                action = ACTION_OPEN
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val token = NotificationTapTokens.create(context).tokenFor(TAP_KEY, DEVICE_TOKEN_OWNER)
                putExtra(EXTRA_TAP_TOKEN, token)
            }
    }
}
