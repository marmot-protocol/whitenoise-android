package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.emptyTimelinePage
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_TOP_BAR_TAG
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real shell, chat opening and Settings navigation with one local account and read-only timeline. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ShellRoutesMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Use both shell entry points and verify a Settings hit reveals its row without opening the editor. */
    @Test
    fun openChatThenSearchAppearanceFromShell() {
        val scene = mountShell()
        val row = By.textContains("Timeline group")
        val settings = By.descContains(scene.string(R.string.open_settings))
        val search = By.res("settings.search.open")
        val result = By.res("settings.search.result.Appearance.font_size")
        val fontSize = By.textContains(scene.string(R.string.font_size))
        val header = By.res(CONVERSATION_TOP_BAR_TAG)
        scene.hold(row)
        // The freshly seeded head has a temporary input gate in addition to placement motion.
        SystemClock.sleep(500)
        scenario.scenario.traceMotionFrames("shell_routes") { mark ->
            mark("chat")
            scene.tap(row)
            scene.hold(header)
            mark("back")
            assertTrue(scene.device.pressBack())
            scene.absent(header)
            scene.hold(settings)
            mark("settings")
            scene.tap(settings)
            scene.hold(search)
            mark("search")
            scene.tap(search)
            scene.hold(By.res("settings.search.field"))
            mark("query")
            scene.find(By.clazz("android.widget.EditText")).text = "text size"
            scene.hold(result)
            mark("appearance")
            scene.tap(result)
            scene.absent(result)
            scene.hold(fontSize)
            SystemClock.sleep(2_400)
            scene.find(fontSize)
            scene.absent(scene.text(R.string.font_size_preview))
            mark("results")
            scene.tap(By.res(WHITE_NOISE_TOP_BAR_BACK_TAG))
            scene.hold(result)
        }
    }

    private fun mountShell() =
        SettingsRecording(scenario, amoled = false) {
            val context = LocalContext.current.applicationContext
            val store = remember { "motion-shell-${System.nanoTime()}" }
            val app = remember { shellState(context, store) }
            DisposableEffect(app) {
                onDispose {
                    app.profileScope.cancel()
                    app.mutationsScope.cancel()
                    context.deleteSharedPreferences(store)
                }
            }
            MainShell(appState = app)
            LaunchedEffect(app) {
                val row =
                    notificationChatListRow().copy(
                        lastMessage = null,
                        hasUnread = false,
                        unreadCount = 0uL,
                        firstUnreadMessageIdHex = null,
                    )
                // The recording's bounded row lookup fails if the shell never binds the seeded account.
                while (true) {
                    val chats = app.chatsController
                    if (chats != null && chats.boundAccountRef == app.activeAccountRef && !chats.isLoading) {
                        chats.applyChatListRow(row)
                        break
                    }
                    delay(40)
                }
            }
        }

    private fun shellState(
        context: Context,
        store: String,
    ): WhiteNoiseAppState {
        val ref = ConversationTimelineTestIds.ACCOUNT_REF
        val id = ConversationTimelineTestIds.ACCOUNT_ID
        val timeline = ScriptedConversationTimelineSubscription(emptyTimelinePage())
        val live = ScriptedConversationLiveSubscriptions(listOf(timeline), conversationTimelineTestGroup())
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { id },
            accounts = listOf(AccountSummaryFfi(ref, id, true, false, false, true, false)),
            activeAccountRef = ref,
            profileReader = { null },
            profileDisplayNameReader = { null },
            profileRefreshRequest = {},
            marmotRuntimeFactory = { error("Offline fixture") },
            schedulePushWakeRecovery = { false },
            preferences = context.getSharedPreferences(store, Context.MODE_PRIVATE),
        ).also { it.liveSubscriptionOverrides.conversation = live.subscriptions }
    }
}
