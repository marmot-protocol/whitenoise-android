package dev.ipf.whitenoise.android.translation

import android.content.Context
import android.net.ConnectivityManager
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.runShellCommand
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.TimelineRowMessageBubble
import dev.ipf.whitenoise.android.ui.conversation.composer.outgoingForSubmission
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit Pixel qualification for the publisher-signed app with either zero models or an offline model. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class PerfectTranslatorOfflineDeviceTest {
    @get:Rule val composeRule = createComposeRule()

    private val fixtureSettingsName = "perfect-translator-fixture-${System.nanoTime()}"

    /** Remove the fixture's dedicated preferences file from the target app. */
    @After
    fun removeFixtureSettings() {
        InstrumentationRegistry.getInstrumentation().targetContext.deleteSharedPreferences(fixtureSettingsName)
    }

    /** Qualify the recovery path before downloading a model into the signed app. */
    @Test
    fun signedProviderWithoutModelKeepsTheOriginalAndBlocksComposerSend() = qualifyProvider(offline = false)

    /** Exercise offline manual, automatic and composer translation with the downloaded model. */
    @Test
    fun signedProviderTranslatesManualAutomaticAndComposerTextOffline() = qualifyProvider(offline = true)

    /** Use the selected installed provider and restore the original app choice after the test. */
    private fun qualifyProvider(offline: Boolean) =
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
            val preferences = TranslationPreferences(context)
            val previous = preferences.provider()
            assertTrue(
                "Requires the publisher-signed Perfect Offline Translator in the fixture user",
                hasVerifiedOfflineTranslatorPackage(context, TranslationProvider.PERFECT_OFFLINE_TRANSLATOR),
            )
            if (offline) {
                assertEquals("1", instrumentation.runShellCommand("settings get global airplane_mode_on").trim())
                assertNull(connectivity.activeNetwork)
            }
            val group = conversationTimelineTestGroup()
            val live = ScriptedConversationLiveSubscriptions(emptyList(), group)
            val fixtureSettings = context.getSharedPreferences(fixtureSettingsName, Context.MODE_PRIVATE)
            val app = conversationTimelineTestAppState(live.subscriptions, preferences = fixtureSettings)
            val chat = checkNotNull(app.translationScope(ConversationTimelineTestIds.ACCOUNT_REF, group.groupIdHex))
            app.saveSetting(TRANSLATION_ENABLED_SETTING, chat, false).getOrThrow()
            app.saveSetting(TRANSLATION_TARGET_SETTING, chat, "es").getOrThrow()
            val controller =
                composeRule.runOnUiThread { ConversationController(app, group, startOnConstruction = false) }
            val mainScope = CoroutineScope(coroutineContext + Dispatchers.Main.immediate)
            val incoming =
                ConversationTranslationSession(
                    mainScope,
                    { selectedTranslationEngine(context) },
                    { true },
                    incomingChoice = { app.translationChoiceForChat(controller.boundAccountRef, group.groupIdHex) },
                    perfectDeadline = { PerfectTranslationDeadline() },
                )
            val composer =
                ComposerTranslationState(
                    scope = mainScope,
                    engine = { selectedTranslationEngine(context) },
                    ownerCurrent = { true },
                    initialTarget = "fr",
                    onTargetSaved = {},
                    noticeAccepted = { true },
                    onNoticeAccepted = {},
                )
            try {
                withContext(Dispatchers.Main) {
                    preferences.selectProvider(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
                }
                exerciseTranslationUi(offline, incoming, composer, controller)
                if (offline) assertNull(connectivity.activeNetwork)
            } finally {
                withContext(Dispatchers.Main) {
                    composer.close()
                    incoming.clear()
                    controller.onCleared()
                    preferences.selectProvider(previous)
                }
            }
        }

    private suspend fun exerciseTranslationUi(
        offline: Boolean,
        incoming: ConversationTranslationSession,
        composer: ComposerTranslationState,
        controller: ConversationController,
    ) {
        val original = "Hello, how are you today?"
        val draft = "Good morning. Thank you very much."
        val row =
            withContext(Dispatchers.Main) {
                controller.applyTimelinePage(
                    timelinePage(timelineRecord(ConversationTimelineTestIds.MESSAGE_A, 10uL, original)),
                    replaceWindow = true,
                    updatePagination = true,
                )
                controller.timeline.single()
            }
        val record = row.record
        val message =
            TranslationSource(
                record.messageIdHex,
                original,
                "es",
                translationSourceRevision(record, null),
                record.recordedAt,
            )
        composeRule.setContent { Fixture(incoming, composer, controller, draft) }
        composeRule.onNodeWithText(original, useUnmergedTree = true).assertIsDisplayed()
        composeRule.runOnIdle { incoming.translateMessage(message) }
        awaitTranslation("manual incoming") { incoming.failure != null || message in incoming.renditions }
        composeRule.runOnIdle {
            composer.toggle()
            composer.update(draft)
        }
        awaitTranslation("composer") { composer.failure != null || composer.outgoingFor(draft) != null }
        composeRule.runOnIdle {
            if (offline) assertOfflineTranslations(incoming, composer, message, draft)
        }
        if (offline) {
            val received = composeRule.runOnIdle { incoming.renditions.getValue(message).text }
            val outgoing = composeRule.runOnIdle { checkNotNull(composer.outgoingForSubmission(draft)) }
            composeRule.onNodeWithText(received, useUnmergedTree = true).assertIsDisplayed()
            composeRule.onNodeWithText(outgoing, useUnmergedTree = true).assertIsDisplayed()
            composeRule.onNodeWithTag(MESSAGE_TRANSLATION_TOGGLE_TEST_TAG).performClick()
        } else {
            composeRule.runOnIdle {
                assertEquals(TranslationFailure.MODEL_MISSING, incoming.failure)
                assertTrue(incoming.renditions.isEmpty())
                assertEquals(TranslationFailure.MODEL_MISSING, composer.failure)
                assertNull(composer.outgoingForSubmission(draft))
            }
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val recovery = context.getString(R.string.translation_perfect_model_missing)
            composeRule.onNodeWithText(recovery, useUnmergedTree = true).assertIsDisplayed()
        }
        composeRule.onNodeWithText(original, useUnmergedTree = true).assertIsDisplayed()
        if (offline) assertAutomaticTranslation(controller, incoming)
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun Fixture(
        incoming: ConversationTranslationSession,
        composer: ComposerTranslationState,
        controller: ConversationController,
        draft: String,
    ) {
        WhiteNoiseTheme {
            CompositionLocalProvider(LocalConversationTranslation provides incoming) {
                TranslationObservationEffect(incoming, controller)
                Column {
                    controller.timeline.singleOrNull()?.let { FixtureBubble(controller, it) }
                    if (composer.active) ComposerTranslationPreview(composer, draft)
                }
            }
        }
    }

    /** The production bubble requests automatic translation for the current received row. */
    @Composable
    @Suppress("FunctionNaming")
    private fun FixtureBubble(
        controller: ConversationController,
        row: TimelineMessage,
    ) {
        TimelineRowMessageBubble(
            messageIdHex = row.record.messageIdHex,
            item = row,
            controller = controller,
            appState = controller.appState,
            highlighted = false,
            selectionMode = false,
            textSelectionMode = false,
            onTextSelectionModeChange = {},
            onTextSelectionBoundsChange = {},
            batchSelectable = false,
            selected = false,
            onToggleSelection = {},
            rangeDragActive = false,
            onDragSelectionStart = {},
            onDragSelection = { false },
            onDragSelectionEnd = {},
            onDragSelectionCancel = {},
            quickReactionEmojis = emptyList(),
            recentEmojis = emptyList(),
            onEmojiUsed = {},
            isActionMenuOpen = false,
            onActionMenuOpenChange = {},
            onReplyPreviewClick = {},
            showSenderName = false,
            showSenderAvatar = false,
            collapseLongMessages = false,
            parseMarkdown = { row.record.contentTokens },
        )
    }

    /** Check the manual Spanish translation and the French text returned at the composer send boundary. */
    private fun assertOfflineTranslations(
        incoming: ConversationTranslationSession,
        composer: ComposerTranslationState,
        message: TranslationSource,
        draft: String,
    ) {
        assertNull(incoming.failure)
        val rendered = incoming.renditions.getValue(message).text
        assertNotEquals(message.text, rendered)
        assertTrue(rendered, "hola" in rendered.lowercase() || "cómo" in rendered.lowercase())
        assertNull(composer.failure)
        val outgoing = checkNotNull(composer.outgoingForSubmission(draft))
        assertNotEquals(draft, outgoing)
        assertTrue(outgoing, "bonjour" in outgoing.lowercase() || "merci" in outgoing.lowercase())
    }

    /** A received bubble becomes translated after enabling automatic translation for this chat. */
    private suspend fun assertAutomaticTranslation(
        controller: ConversationController,
        incoming: ConversationTranslationSession,
    ) {
        val app = controller.appState
        val chat = checkNotNull(app.translationScope(controller.boundAccountRef, controller.group.groupIdHex))
        val original = "See you tomorrow!"
        val id = ConversationTimelineTestIds.MESSAGE_B
        withContext(Dispatchers.Main) {
            controller.applyTimelinePage(
                timelinePage(timelineRecord(id, 20uL, original)),
                replaceWindow = true,
                updatePagination = true,
            )
        }
        composeRule.onNodeWithText(original, useUnmergedTree = true).assertIsDisplayed()
        app.saveSetting(TRANSLATION_ENABLED_SETTING, chat, true).getOrThrow()
        composeRule.runOnIdle { assertEquals(TranslationChoice(enabled = true, target = "es"), incoming.incoming) }
        awaitTranslation("automatic incoming") {
            incoming.failure != null || incoming.renditions.keys.any { it.messageId == id }
        }
        val translated =
            composeRule.runOnIdle {
                assertNull(incoming.failure)
                incoming.renditions.entries
                    .single { it.key.messageId == id }
                    .value.text
            }
        assertNotEquals(original, translated)
        assertTrue(translated, "mañana" in translated.lowercase())
        composeRule.onNodeWithText(translated, useUnmergedTree = true).assertIsDisplayed()
    }

    /** Advance Compose so the bubble can react to a saved setting while the signed service runs. */
    private fun awaitTranslation(
        scenario: String,
        predicate: () -> Boolean,
    ) {
        try {
            composeRule.waitUntil(timeoutMillis = 160_000L) { composeRule.runOnUiThread(predicate) }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for $scenario translation", timeout)
        }
    }
}
