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

    /** Queues the chooser on a tile launch this app minted. */
    fun accept(
        intent: Intent?,
        tokens: NotificationTapTokens,
    ): Boolean {
        if (!isTileTap(intent, tokens)) return false
        pending = true
        return true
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
        private const val TAP_KEY = "notification-profile-tile"

        /** The tile's hand-off to the app when App Lock protects the chooser, stamped as minted by this app. */
        fun launchIntent(context: Context): Intent =
            NotificationTapTokens
                .create(context)
                .stamp(Intent(context, MainActivity::class.java).setAction(ACTION_OPEN), TAP_KEY)

        /** Whether [intent] is the tile's own hand-off rather than another app naming the exported Activity. */
        fun isTileTap(
            intent: Intent?,
            tokens: NotificationTapTokens,
        ): Boolean = intent?.action == ACTION_OPEN && tokens.isStamped(intent, TAP_KEY)
    }
}
