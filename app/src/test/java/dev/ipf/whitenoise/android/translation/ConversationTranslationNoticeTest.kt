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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun queuedAutomaticRequestsKeepTheSameGeneralFailureNotice() =
        runTest {
            checkAutomaticFailureNotice(TranslationFailure.MODEL_MISSING) {
                TranslationException(TranslationFailure.MODEL_MISSING)
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun queuedAutomaticConnectionFailuresKeepTheSameNotice() =
        runTest {
            checkAutomaticFailureNotice(TranslationFailure.CONNECTION) {
                IllegalStateException("translator disconnected")
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.checkAutomaticFailureNotice(
        expected: TranslationFailure,
        exception: () -> Throwable,
    ) {
        val texts = listOf("First message", "Second message", "Third message")
        val releases = texts.associateWith { CompletableDeferred<Unit>() }
        val translator =
            object : TranslationEngine {
                override val identity = TranslationEngineIdentity("test.local", "test", 1)
                override val trust = TranslationTrust.LOCAL

                override suspend fun translate(
                    text: String,
                    source: String,
                    target: String,
                ): String {
                    releases.getValue(text).await()
                    throw exception()
                }
            }
        val session = ConversationTranslationSession(this, { translator }, { true })
        texts.forEachIndexed { index, text ->
            session.request(TranslationSource("$index", text, "es"), automatic = true)
        }
        runCurrent()
        releases.getValue(texts.first()).complete(Unit)
        runCurrent()
        val first = requireNotNull(session.failureNotice)
        assertEquals(expected, first.cause)
        texts.drop(1).forEach { text ->
            releases.getValue(text).complete(Unit)
            runCurrent()
            assertSame(first, session.failureNotice)
        }
        assertEquals(emptySet<TranslationSource>(), session.pendingSources)
    }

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
