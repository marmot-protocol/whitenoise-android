package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Returns a parked window to the latest, as asked when the reader sits on its newest message (#4805), only while the
 * window it saw at [expectedRevision] is still the handle's newest. A jump or page that installed a newer window
 * first, before the screen showed it, keeps that window: the return is skipped and asked again for the window that
 * follows. Runs under the active-call guard, like those commands, so neither can land between the check and the
 * return. True when the window returned.
 */
internal suspend fun ConversationController.returnParkedWindowToLatest(
    expectedRevision: ConversationWindowRevisionFfi?,
): Boolean =
    timelineSubscriptionActiveCallMutex.withLock {
        val handle = window.readySubscription ?: return@withLock false

        fun ownsHandle(): Boolean =
            synchronized(liveSubscriptionLock) {
                !accountTeardownRequested && timelineSubscription === handle && window.readySubscription === handle
            }
        val stillSeen = expectedRevision != null && handle.latestInstalledWindow()?.frame?.revision == expectedRevision
        if (!stillSeen || !ownsHandle()) return@withLock false
        val latest = withContext(Dispatchers.IO) { handle.returnToLatest() } ?: return@withLock false
        val page = warmLaterPageEventCards(latest)
        withContext(Dispatchers.Main.immediate) {
            // Installing the returned page is a main-thread commit, and its owner may have retired meanwhile.
            if (!ownsHandle()) return@withContext false
            applyTimelinePage(page, replaceWindow = false, updatePagination = true, reconcileNewExtendedRecords = true)
            true
        }
    }
