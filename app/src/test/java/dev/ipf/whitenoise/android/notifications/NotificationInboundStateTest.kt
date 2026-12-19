package dev.ipf.whitenoise.android.notifications

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import org.junit.Assert.assertEquals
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

    @Test
    fun settleNotificationTapCanRetainSavedBundleUntilTargetAccountActivates() {
        val savedState = SavedStateHandle()
        val inbound = NotificationInboundState(savedState)
        val target = NotificationTarget("account-b", "group-b", "message-b", NotificationTargetKind.MESSAGE)
        inbound.target = target
        inbound.requestId = 4L
        inbound.rememberPendingNotificationTap(target)

        assertTrue(inbound.settleNotificationTap(target, 4L, retainSavedUntilAccountActive = true))
        assertNull(inbound.target)
        assertEquals(target, inbound.pendingNotificationTap)

        inbound.clearSavedPendingNotificationTap("account-a")
        assertEquals(target, inbound.pendingNotificationTap)

        inbound.clearSavedPendingNotificationTap("account-b")
        assertNull(inbound.pendingNotificationTap)
    }

    private fun state(store: ViewModelStore): NotificationInboundState =
        ViewModelProvider(
            object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = store
            },
            ViewModelProvider.NewInstanceFactory(),
        )[NotificationInboundState::class.java]
}
