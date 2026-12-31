package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.CHAT_LIST_PROJECTION_TRACE
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowTrace
import java.time.Duration

/** The mounted effect hands its real callbacks the chat list, which they only project while an update waits. */
@RunWith(RobolectricTestRunner::class)
class ChatListShortcutRefreshEffectTest {
    @get:Rule val composeRule = createComposeRule()

    /** Leaves neither trace state nor pictures of an earlier test. */
    @Before
    @After
    fun reset() {
        ShadowTrace.reset()
        AvatarImageLoader.clear()
    }

    /** Direct Share and pins both take the published list; an update nobody published yet shows that each one ran. */
    @Test
    fun directShareAndPinsReuseThePublishedList() {
        val appState = appState()
        val controller =
            ChatsController(appState, initialAccountRef = ACCOUNT, memberSnapshotLoader = { _, _ -> emptyList() })
        try {
            controller.setChatListVisible(false)
            controller.applyChatListRow(row(unread = 0uL))
            controller.applyLocalGroupUpdate(StateRecords.groupRecord(GROUP, nostrGroupIdHex = GROUP, name = GROUP))
            controller.setChatListVisible(true)
            controller.isLoading = false
            composeRule.setContent { ChatListShortcutRefreshEffect(appState, controller, listHidden = false) }
            assertEquals("Direct Share reuses the published list", 0, projectionsAfter { })
            assertEquals("pins reuse the published list", 0, projectionsAfter { decodeAvatar("first") })

            controller.setChatListVisible(false)
            val published =
                projectionsAfter {
                    controller.applyChatListRow(row(unread = 1uL))
                    controller.recompute()
                }
            assertEquals("Direct Share projects a waiting update", 1, published)
            assertEquals("pins project a waiting update", 1, projectionsAfter { decodeAvatar("second") })
        } finally {
            controller.onCleared()
        }
    }

    /** How often the mounted effect projects the whole chat list after [change], whose own work doesn't count. */
    private fun projectionsAfter(change: () -> Unit): Int {
        composeRule.runOnIdle {
            change()
            ShadowTrace.reset()
            ShadowTrace.setEnabled(true)
        }
        repeat(2) {
            composeRule.mainClock.advanceTimeBy(REFRESH_MS)
            composeRule.runOnIdle { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(REFRESH_MS)) }
            composeRule.waitForIdle()
        }
        return ShadowTrace.getPreviousSections().count { it == CHAT_LIST_PROJECTION_TRACE }
    }

    /** Puts one decoded picture in the cache, which refreshes the pins only. */
    private fun decodeAvatar(name: String) {
        val pixels = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).asImageBitmap()
        AvatarImageLoader.putCached("https://example.invalid/$name.png", pixels)
    }

    /** The only chat's native row with [unread] messages. */
    private fun row(unread: ULong) =
        StateRecords
            .chatListRow(groupIdHex = GROUP, title = GROUP)
            .copy(hasUnread = unread > 0uL, unreadCount = unread, updatedAt = 1uL + unread)

    /** An in-memory account shell with no native runtime. */
    private fun appState() =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(NoOpDraftPersistence),
            accountIdHexResolver = { null },
            accounts = listOf(StateRecords.accountSummary(label = ACCOUNT, accountIdHex = "a".repeat(64))),
            activeAccountRef = ACCOUNT,
        )

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "group-a"
        const val REFRESH_MS = 600L
    }
}
