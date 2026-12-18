package dev.ipf.whitenoise.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerShortcutSide
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.defaultComposerShortcuts
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_SECRET_BANNER_REMOVE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_SECRET_BANNER_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_SECRET_DIALOG_CANCEL_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_SECRET_DIALOG_SEND_ANYWAY_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Controlled-frame contract for an accepted plain-text Send: the first
 * rendered frame after the tap already contains the optimistic outgoing
 * bubble, the composer clears, and the composer action never exposes progress
 * semantics — even while the Markdown parse hop and the network publish are
 * both still suspended. Delivery state belongs on the bubble.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ConversationSendFirstFrameTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun firstFrameAfterAcceptedSendContainsTheBubbleWithoutComposerProgress() {
        val releaseParse = CompletableDeferred<MarkdownDocumentFfi>()
        val releasePublish = CompletableDeferred<Unit>()
        val appState = appState()
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group(),
                textPublisher = { _, _, _, _ ->
                    releasePublish.await()
                    sentSummary()
                },
                markdownParser = { releaseParse.await() },
            )
        controller.markAuthoritativeTimelinePublishedForTest()
        composeRule.setUiOtherContent {
            ConversationScreen(
                appState = appState,
                chat =
                    ChatListItem(
                        group = group(),
                        latest = null,
                        otherMemberAccount = null,
                        memberCount = 2,
                        memberSnapshot = null,
                    ),
                controller = controller,
                onBack = {},
            )
        }
        composeRule.waitForIdle()
        val composer = composeRule.onNode(hasSetTextAction())
        composer.performClick()
        composer.performTextInput(SENT_TEXT)
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
            composeRule.mainClock.advanceTimeByFrame()
            // First frame: the bubble is in the transcript, the composer is
            // cleared, and no progress indicator exists anywhere — while both
            // the parse hop and the publish are still suspended.
            composeRule.onNodeWithText(SENT_TEXT).assertIsDisplayed()
            assertEquals("", composerText(composer))
            progressNodes().assertCountEquals(0)
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.onNodeWithText(SENT_TEXT).assertIsDisplayed()
            progressNodes().assertCountEquals(0)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        // Late work settles onto the bubble, never back into the composer.
        releaseParse.complete(
            MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0)),
        )
        releasePublish.complete(Unit)
        composeRule.onNodeWithText(SENT_TEXT).assertIsDisplayed()
        assertEquals("late completion must not resurrect composer state", "", composerText(composer))
        progressNodes().assertCountEquals(0)
    }

    /** The real screen must not treat its first locally persisted Paste as an entry restore. */
    @Test
    @Suppress("LongMethod")
    fun emptyComposerPasteAndSendDoNotOpenImeAfterDraftPersistence() {
        // Paste is optional in the default toolbar; this case saves a layout that shows it.
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .putString(
                "composer_toolbar_v1",
                ComposerToolbarSettings(defaultComposerShortcuts + ComposerShortcut.Paste)
                    .withSide(ComposerShortcut.Paste, ComposerShortcutSide.Right)
                    .encode(),
            ).commit()
        val appState = appState()
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group(),
                textPublisher = { _, _, _, _ -> sentSummary() },
                markdownParser = {
                    MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0))
                },
            )
        val keyboard = RecordingPasteKeyboard()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        controller.markAuthoritativeTimelinePublishedForTest()
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboard) {
                    WhiteNoiseTheme {
                        ConversationScreen(
                            appState = appState,
                            chat =
                                ChatListItem(
                                    group = group(),
                                    latest = null,
                                    otherMemberAccount = null,
                                    memberCount = 2,
                                    memberSnapshot = null,
                                ),
                            controller = controller,
                            onBack = {},
                        )
                    }
                }
            }
            composeRule.waitForIdle()
            val composer = composeRule.onNode(hasSetTextAction())
            composer.assertIsNotFocused()
            assertEquals("entry must not open the keyboard", 0, keyboard.shows)
            // Initial lifecycle resume may clear focus before the Paste action begins.
            val idleKeyboard = keyboard.shows to keyboard.hides
            println("Paste IME settled-entry=$idleKeyboard")
            clipboard.setPrimaryClip(ClipData.newHtmlText("sample", "clipboard message", "<b>clipboard message</b>"))
            composeRule.onNodeWithTag("composer.paste").performClick()
            composeRule.waitForIdle()
            composer.assertIsNotFocused()
            assertEquals("clipboard message", composerText(composer))
            assertEquals("clipboard message", appState.draftSnapshotFor(ACCOUNT_REF, GROUP_ID)?.textFieldValue?.text)
            println("Paste IME after-paste=${keyboard.shows to keyboard.hides}")
            assertEquals(idleKeyboard, keyboard.shows to keyboard.hides)
            composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
            composeRule.onNodeWithText("clipboard message").assertIsDisplayed()
            assertEquals("", composerText(composer))
            println("Paste IME after-send=${keyboard.shows to keyboard.hides}")
            assertEquals(idleKeyboard, keyboard.shows to keyboard.hides)
            composer.performClick()
            composer.assertIsFocused()
            val before = keyboard.shows to keyboard.hides
            clipboard.setPrimaryClip(ClipData.newPlainText("sample", "typing paste"))
            composeRule.onNodeWithTag("composer.paste").performClick()
            composeRule.waitForIdle()
            composer.assertIsFocused()
            assertEquals("typing paste", composerText(composer))
            println("Paste IME typing-before=$before after=${keyboard.shows to keyboard.hides}")
            assertEquals(before, keyboard.shows to keyboard.hides)
        } finally {
            clipboard.clearPrimaryClip()
            controller.onCleared()
        }
    }

    /** Proves tapping real Send in ConversationScreen guards an nsec draft until Send anyway is confirmed. */
    @Test
    fun secretDraftShowsBannerAndBlocksRealComposerSendUntilConfirmed() {
        val published = mutableListOf<String>()
        val appState = appState()
        val controller = testController(appState) { published += it }
        val secretDraft = "Check this $SAMPLE_NSEC"
        try {
            renderConversation(appState, controller)
            val composer = composeRule.onNode(hasSetTextAction())
            composer.performClick()
            composer.performTextInput(secretDraft)
            composeRule.waitForIdle()

            composeRule.onNodeWithTag(COMPOSER_SECRET_BANNER_TAG).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText(context.getString(R.string.composer_secret_send_title_nsec)).assertIsDisplayed()
            assertEquals("Send must not dispatch before confirmation", emptyList<String>(), published)

            composeRule.onNodeWithTag(COMPOSER_SECRET_DIALOG_CANCEL_TAG).performClick()
            composeRule.waitForIdle()
            assertEquals("Cancel must leave send blocked", emptyList<String>(), published)
            assertEquals(secretDraft, composerText(composer))

            composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag(COMPOSER_SECRET_DIALOG_SEND_ANYWAY_TAG).performClick()
            composeRule.waitForIdle()
            assertEquals(listOf(secretDraft), published)
        } finally {
            controller.onCleared()
        }
    }

    /** Proves Remove key on the real ConversationScreen banner strips the nsec and hides the warning. */
    @Test
    fun secretBannerRemoveKeyStripsSecretInRealConversationScreen() {
        val appState = appState()
        val controller = testController(appState)
        try {
            renderConversation(appState, controller)
            val composer = composeRule.onNode(hasSetTextAction())
            composer.performClick()
            composer.performTextInput("Keep me $SAMPLE_NSEC")
            composeRule.waitForIdle()

            composeRule.onNodeWithTag(COMPOSER_SECRET_BANNER_REMOVE_TAG).performClick()
            composeRule.waitForIdle()
            assertEquals("Keep me", composerText(composer))
            composeRule.onNodeWithTag(COMPOSER_SECRET_BANNER_TAG).assertDoesNotExist()
        } finally {
            controller.onCleared()
        }
    }

    /** Builds a published ConversationController recording any outgoing text passed to [onPublished]. */
    private fun testController(
        appState: dev.ipf.whitenoise.android.state.WhiteNoiseAppState,
        onPublished: (String) -> Unit = {},
    ): ConversationController =
        ConversationController(
            appState = appState,
            initialGroup = group(),
            textPublisher = { _, _, _, text ->
                onPublished(text)
                sentSummary()
            },
            markdownParser = {
                MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0))
            },
        ).also { it.markAuthoritativeTimelinePublishedForTest() }

    /** Renders the production ConversationScreen for [controller] and settles initial composition. */
    private fun renderConversation(
        appState: dev.ipf.whitenoise.android.state.WhiteNoiseAppState,
        controller: ConversationController,
    ) {
        composeRule.setUiOtherContent {
            ConversationScreen(
                appState = appState,
                chat =
                    ChatListItem(
                        group = group(),
                        latest = null,
                        otherMemberAccount = null,
                        memberCount = 2,
                        memberSnapshot = null,
                    ),
                controller = controller,
                onBack = {},
            )
        }
        composeRule.waitForIdle()
    }

    private class RecordingPasteKeyboard : SoftwareKeyboardController {
        var shows = 0
        var hides = 0

        override fun show() {
            shows++
        }

        override fun hide() {
            hides++
        }
    }

    private fun composerText(composer: androidx.compose.ui.test.SemanticsNodeInteraction): String =
        composer
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.EditableText)
            ?.text
            .orEmpty()

    private fun progressNodes() =
        composeRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
        )

    /** Builds an app state with a single running, locally signing active account. */
    private fun appState() =
        UiOtherFixtures.appState(
            context,
            ACCOUNT_REF,
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
            accountIdHexResolver = { ACCOUNT_ID },
        )

    private fun sentSummary() =
        SendSummaryFfi(
            published = 1u,
            messageIds = listOf("c3".repeat(32)),
            acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
        )

    private fun group() =
        UiOtherFixtures.groupRecord(GROUP_ID, "03".repeat(32)).copy(
            endpoint = "wss://relay.example",
            profilePresent = true,
            name = "Send group",
            admins = listOf(ACCOUNT_ID),
        )

    private companion object {
        const val ACCOUNT_REF = "alice"
        const val SENT_TEXT = "first frame message"
        val SAMPLE_NSEC = "nsec1" + "q".repeat(58)
        val ACCOUNT_ID = "a1".repeat(32)
        val GROUP_ID = "b2".repeat(32)
    }
}
