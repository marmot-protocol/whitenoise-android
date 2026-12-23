package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DeviceLinkAttemptHistoryTest {
    @Test
    fun onlyUnreviewedExpirySurvivesSnapshotAndProcessChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val history = DeviceLinkAttemptHistory(context, nowSeconds = { NOW })
        history.reviewed(DeviceLinkRequest("alice", "reviewed", NOW - 2))
        history.observe(
            mapOf("alice" to snapshot(expired("reviewed"), expired("missed"), cancelled())),
            watchedAccounts = setOf("alice", "bob"),
        )
        history.observe(mapOf("alice" to snapshot()), watchedAccounts = setOf("alice", "bob"))
        val restarted = DeviceLinkAttemptHistory(context, nowSeconds = { NOW })
        assertEquals(listOf("missed"), restarted.missed("alice").map(DeviceLinkAttempt::id))
        assertTrue(restarted.missed("bob").isEmpty())
        restarted.observe(emptyMap(), watchedAccounts = setOf("bob"))
        assertTrue(DeviceLinkAttemptHistory(context, nowSeconds = { NOW }).missed("alice").isEmpty())
    }

    @Test
    fun forgettingTheOnlyProfileRemovesItsPersistedAttempts() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val history = DeviceLinkAttemptHistory(context, nowSeconds = { NOW })
        history.observe(mapOf("alice" to snapshot(expired("old"))), watchedAccounts = setOf("alice"))
        history.forget("alice")
        assertTrue(DeviceLinkAttemptHistory(context, nowSeconds = { NOW }).missed("alice").isEmpty())
    }

    /** MDK drops a refused request at once, so the refusal itself has to outlive the process. */
    @Test
    fun aRefusalStillCountsAfterARestart() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val before = watcher(context, "first")
            before.reread("alice")
            before.refuse(before.queue.notice!!)
            val restarted = watcher(context, "second")
            restarted.reread("alice")
            assertTrue(restarted.queue.notice!!.repeated)
        }

    /** Older versions stored requests that merely went unanswered, which are not refusals. */
    @Test
    fun requestsStoredByAnOlderVersionDoNotCount() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val stored = context.getSharedPreferences("device_link_request_history", Context.MODE_PRIVATE)
            stored.edit().putStringSet("alice", setOf("${NOW * 1000}:first")).commit()
            val updated = watcher(context, "second")
            updated.reread("alice")
            assertFalse(updated.queue.notice!!.repeated)
        }

    /** A watcher over the stored records whose profile lists one request, [waiting] for an answer. */
    private fun watcher(
        context: Context,
        waiting: String,
    ) = DeviceLinkRequestWatcher(
        readSnapshot = { snapshot(expired(waiting).copy(state = DeviceLinkPromptStateFfi.Preparing)) },
        nowMs = { NOW * 1000 },
        records = DeviceLinkRequestRecords(context),
    )

    companion object {
        private const val NOW = 1_800_000_000L

        private fun snapshot(vararg prompts: DeviceLinkPromptFfi) =
            DeviceLinkSnapshotFfi(
                newDevice = null,
                prompts = prompts.toList(),
                moves = emptyList(),
            )

        private fun expired(id: String) =
            DeviceLinkPromptFfi(
                promptId = id,
                slotIdHex = null,
                requestedAt = (NOW - 2).toULong(),
                state = DeviceLinkPromptStateFfi.Ended(DeviceLinkEndReasonFfi.TIMED_OUT),
            )

        private fun cancelled(): DeviceLinkPromptFfi {
            val state = DeviceLinkPromptStateFfi.Ended(DeviceLinkEndReasonFfi.CANCELLED)
            return expired("cancelled").copy(state = state)
        }
    }
}
