package dev.ipf.whitenoise.android.widget

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.requireCreatedGroupId
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Exercises the widget's normal loader against the packaged native chat list. */
@RunWith(AndroidJUnit4::class)
class WidgetNativeWindowDeviceTest {
    /** A manual reminder behind 50 read chats survives the native Unread filter at the widget's small limit. */
    @Test
    fun loadsOlderManualUnreadFromTheNativeWindow() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val name = "widget-window-${UUID.randomUUID()}"
            val root = File(context.cacheDir, name).apply { mkdirs() }
            MarmotAndroid.initialize(context)
            val relays = MarmotClient.bootstrapRelays
            val native = Marmot(root.path, relays, marmotDeploymentWhiteNoise())
            try {
                withTimeout(90_000) {
                    native.start()
                    val account = native.createIdentity(relays, relays)
                    val older =
                        native.createGroup(account.label, "Older reminder", emptyList(), null).requireCreatedGroupId()
                    // Native chat activity sorts on seconds, so make every read chat strictly newer.
                    delay(1_100)
                    repeat(50) { index ->
                        native
                            .createGroup(account.label, "Read ${index + 1}", emptyList(), null)
                            .requireCreatedGroupId()
                    }
                    native.setChatManuallyUnread(account.label, older, true)

                    native.openChatListWindow(account.label, ChatListViewFfi.CHATS, 50u).use { window ->
                        val initial = checkNotNull(window.snapshot())
                        assertEquals(50, initial.rows.size)
                        assertTrue(initial.rows.none { it.row.groupIdHex == older || it.row.hasUnread })
                    }

                    val app =
                        WhiteNoiseAppState(
                            context = context,
                            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                            accountIdHexResolver = { account.accountIdHex },
                            accounts = listOf(account),
                            activeAccountRef = account.label,
                            preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE),
                            schedulePushWakeRecovery = { false },
                            initialMarmotRuntime = AppMarmotRuntime(root.path, native),
                        )
                    val choice = ConversationWidgetChoice(account.label, unreadOnly = true)
                    val row = ConversationWidgets.loadRows(app, choice, setOf(account.label)).single()
                    assertEquals(older, row.group)
                    assertEquals("Older reminder", row.title)
                    assertTrue(row.unread)
                }
            } finally {
                try {
                    withTimeout(12_000) { native.shutdownAndClose() }
                } finally {
                    native.close()
                    root.deleteRecursively()
                    context.deleteSharedPreferences(name)
                }
            }
        }
}
