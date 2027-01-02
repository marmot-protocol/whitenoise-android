package dev.ipf.whitenoise.android.translation

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.saveSetting
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationTranslationNoticeTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun unsupportedSavedTargetShowsAnotherNoticeAfterDismissal() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = TranslationPreferences(context)
        val previousProvider = preferences.provider()
        val perfect = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
        val account = ConversationTimelineTestIds.ACCOUNT_REF
        val group = conversationTimelineTestGroup()
        val subscriptions = ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions
        val app = conversationTimelineTestAppState(subscriptions)
        val controller =
            ConversationController(
                appState = app,
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                initialChatListRow = notificationChatListRow(),
                accountRefOverride = account,
                startOnConstruction = false,
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            )
        try {
            runBlocking { app.saveSetting(TRANSLATION_TARGET_SETTING, SettingScope.Device, "ms").getOrThrow() }
            preferences.selectProvider(perfect)
            lateinit var session: ConversationTranslationSession
            composeRule.setContent {
                session = rememberConversationTranslation(app, account, controller, routeActive = true)
            }
            val source = TranslationSource(ConversationTimelineTestIds.MESSAGE_A, "Bonjour", "ms")
            val noticeTitle = AppText.Resource(recoveryNotice(TranslationFailure.UNSUPPORTED_LANGUAGE, perfect))

            composeRule.runOnIdle { session.translateMessage(listOf(source)) }
            val first = composeRule.runOnIdle { requireNotNull(app.transientNotice) }
            assertEquals(noticeTitle, first.title)
            composeRule.runOnIdle { app.clearTransientNotice(first) }
            composeRule.runOnIdle { assertNull(app.transientNotice) }

            composeRule.runOnIdle { session.translateMessage(listOf(source)) }
            composeRule.runOnIdle {
                val second = requireNotNull(app.transientNotice)
                assertEquals(noticeTitle, second.title)
                assertNotEquals(first.id, second.id)
                assertNull(session.shownBodyTranslation(listOf(source)))
            }
        } finally {
            controller.onCleared()
            preferences.selectProvider(previousProvider)
        }
    }
}
