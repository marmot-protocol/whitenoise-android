package dev.ipf.whitenoise.android.notifications

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import dev.ipf.whitenoise.android.updates.AppUpdateTapState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NotificationInboundStateTest {
    @Test
    fun recreatedActivityOwnerRetainsPendingTextAndRequestIdentityUntilHandled() {
        val store = ViewModelStore()
        val original = state(store)
        val target =
            NotificationTarget(
                "account-b",
                "group-b",
                "message-b",
                NotificationTargetKind.MESSAGE,
                NotificationReplyDraft("accepted-tap", "half typed"),
            )
        original.target = target
        original.requestId = 7

        val recreated = state(store)
        assertSame(original, recreated)
        assertEquals(target, recreated.target)
        assertEquals(7L, recreated.requestId)

        recreated.target = null
        assertNull(state(store).target)
        store.clear()
    }

    @Test
    fun separateTaskCannotInheritAnotherTasksPrivatePendingReply() {
        val firstStore = ViewModelStore()
        state(firstStore).target =
            NotificationTarget(
                "account-b",
                "group-b",
                null,
                NotificationTargetKind.MESSAGE,
                NotificationReplyDraft("accepted-tap", "private text"),
            )
        val secondStore = ViewModelStore()
        assertNull(state(secondStore).target)
        firstStore.clear()
        secondStore.clear()
    }

    /** Settling an early-open tap retains its saved bundle and clears only an exact matching entry. */
    @Test
    fun settleNotificationTapCanRetainSavedBundleUntilTargetAccountActivates() {
        val savedState = SavedStateHandle()
        val inbound = NotificationInboundState(savedState)
        val target = NotificationTarget("account-b", "group-b", "message-b", NotificationTargetKind.MESSAGE)
        val other = NotificationTarget("account-a", "group-a", "message-a", NotificationTargetKind.MESSAGE)
        inbound.target = target
        inbound.requestId = 4L
        inbound.rememberPendingNotificationTap(target)

        assertTrue(inbound.settleNotificationTap(target, 4L, retainSavedUntilAccountActive = true))
        assertNull(inbound.target)
        assertEquals(target, inbound.pendingNotificationTap)

        inbound.clearSavedPendingNotificationTap(other)
        assertEquals(target, inbound.pendingNotificationTap)

        inbound.clearSavedPendingNotificationTap(target)
        assertNull(inbound.pendingNotificationTap)
    }

    /** Acknowledging an update or summary tap and immediately recording another yields a distinct tap id. */
    @Test
    fun appUpdateAndSummaryTapIdsStayMonotonicAcrossClearAndRetap() {
        val savedState = SavedStateHandle()
        val taps = AppUpdateTapState(savedState)

        taps.recordUpdateTap()
        val firstUpdate = taps.pending
        taps.clearUpdateTap(firstUpdate)
        assertEquals(0, taps.pending)
        taps.recordUpdateTap()
        assertNotEquals(firstUpdate, taps.pending)

        taps.recordSummaryTap()
        val firstSummary = taps.summaryPending
        taps.clearSummaryTap(firstSummary)
        assertEquals(0, taps.summaryPending)
        taps.recordSummaryTap()
        assertNotEquals(firstSummary, taps.summaryPending)

        val restored = AppUpdateTapState(savedState)
        assertEquals(taps.pending, restored.pending)
        assertEquals(taps.summaryPending, restored.summaryPending)
        restored.clearUpdateTap(restored.pending)
        restored.recordUpdateTap()
        assertNotEquals(taps.pending, restored.pending)
    }

    private fun state(store: ViewModelStore): NotificationInboundState =
        ViewModelProvider(
            object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = store
            },
            ViewModelProvider.NewInstanceFactory(),
        )[NotificationInboundState::class.java]
}
