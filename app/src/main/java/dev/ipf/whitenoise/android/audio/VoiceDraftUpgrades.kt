package dev.ipf.whitenoise.android.audio

import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Main-thread retries never hold up notification delivery or interrupt a running recorder. */
internal class VoiceDraftUpgrades(
    private val scope: CoroutineScope,
) {
    private class Pending(
        val head: VoiceNoteKey,
        val job: Job,
    )

    private val retries = mutableMapOf<VoiceNoteKey, Pending>()

    /** Retry transient disk/key failures and wait for a live capture or a newer draft to clear. */
    fun defer(
        old: VoiceNoteKey,
        head: VoiceNoteKey,
        busy: () -> Boolean,
        current: () -> Boolean,
        retry: suspend () -> Boolean,
    ) {
        retries[old]?.job?.cancel()
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    repeat(RETRIES) { attempt ->
                        delay(RETRY_DELAY_MS * (attempt + 1))
                        snapshotFlow { !current() || !busy() }.first { it }
                        if (!current() || retry()) return@launch
                    }
                } finally {
                    if (retries[old]?.job == coroutineContext[Job]) retries.remove(old)
                }
            }
        retries[old] = Pending(head, job)
        job.start()
    }

    /** Removal wins over an already scheduled retry, on either side of the move. */
    fun cancel(
        account: String,
        id: String? = null,
    ) {
        val matches =
            retries.filter { (old, pending) ->
                old.accountRef == account && (id == null || old.groupIdHex == id || pending.head.groupIdHex == id)
            }
        matches.keys.forEach { retries.remove(it)?.job?.cancel() }
    }

    private companion object {
        const val RETRIES = 3
        const val RETRY_DELAY_MS = 500L
    }
}
