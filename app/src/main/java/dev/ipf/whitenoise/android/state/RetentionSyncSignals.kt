package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** Recover any updates missed while reconnecting. Block snapshots arrive outside the normal event feed. */
internal fun WhiteNoiseAppState.refreshRetentionAndKeys(
    stream: CoroutineScope,
    runtime: MarmotInterface,
) {
    peerKeyChanges.invalidate()
    retentionWakes.invalidate()
    HistoryBackupScheduleSignals.invalidate()
    stream.launch(Dispatchers.IO) {
        authoritativeAccounts
            .map { rows ->
                rows.orEmpty().filter { it.isSignedInSigningAccount() }.associate { it.label to it.accountIdHex }
            }.distinctUntilChanged()
            .collectLatest { accounts ->
                coroutineScope {
                    accounts.keys.forEach { owner ->
                        launch { retentionWakes.observeBlockRevisions(runtime, owner) }
                    }
                }
            }
    }
}

/** Even a background account can release an unread retention anchor when another device blocks the sender. */
private suspend fun RetentionWakeSchedule.observeBlockRevisions(
    runtime: MarmotInterface,
    owner: String,
) {
    while (currentCoroutineContext().isActive) {
        runCatchingCancellable {
            runtime.subscribeBlockedUsers(owner).use { feed ->
                invalidate()
                while (feed.next() != null) invalidate()
            }
        }
        delay(TimeUnit.MINUTES.toMillis(1))
    }
}
