package dev.ipf.whitenoise.android.ui.conversation.messages

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.timelineRowTtsHighlightPassage
import dev.ipf.whitenoise.android.ui.conversation.timelineRowTtsReadAloudProgress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.robolectric.Shadows.shadowOf

/** Shared production-bubble host and gestures for message-text gesture tests. */
abstract class MessageBubbleTextGestureFixture {
    @get:Rule
    val composeRule = createComposeRule()

    protected val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    protected val app = ApplicationProvider.getApplicationContext<Application>()

    protected fun assertNativeSpeakDisplayed() {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            nativeTextMenuProvider.dataProvider != null
        }
        composeRule.runOnIdle {
            assertTrue(
                checkNotNull(nativeTextMenuProvider.dataProvider)
                    .data()
                    .components
                    .filterIsInstance<TextContextMenuItem>()
                    .any { it.label == app.getString(R.string.speak_aloud) },
            )
        }
    }

    protected fun clickNativeSpeak() {
        composeRule.runOnIdle {
            val speakItem =
                checkNotNull(nativeTextMenuProvider.dataProvider)
                    .data()
                    .components
                    .filterIsInstance<TextContextMenuItem>()
                    .single { it.label == app.getString(R.string.speak_aloud) }
            speakItem.onClick(nativeTextMenuSession)
        }
    }

    protected val nativeTextMenuSession =
        object : androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession {
            override fun close() = Unit
        }

    protected val nativeTextMenuProvider = CapturingTextContextMenuProvider()

    protected fun registerProcessTextActivity(
        packageName: String,
        className: String,
        label: String,
    ) {
        val resolveInfo =
            ResolveInfo().apply {
                nonLocalizedLabel = label
                activityInfo =
                    ActivityInfo().apply {
                        this.packageName = packageName
                        name = className
                        exported = true
                    }
            }
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain"),
            resolveInfo,
        )
    }

    protected fun longPressOnMessageText(substring: String) {
        val pressOnHost = messageTextPositionOnHost(substring)
        composeRule.onNodeWithTag(MESSAGE_HOST_TAG).performTouchInput {
            down(pressOnHost)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            up()
        }
    }

    /** Double-taps the first character run matching [substring] in the rendered message text. */
    protected fun doubleTapOnMessageText(substring: String) = doubleTapAt(messageTextPositionOnHost(substring))

    /** Performs two taps at one host position, spaced inside the platform double-tap window. */
    protected fun doubleTapAt(pressOnHost: Offset) = doubleTapAcross(pressOnHost, pressOnHost)

    /** Performs a tap at [first] and another at [second], spaced inside the platform double-tap window. */
    protected fun doubleTapAcross(
        first: Offset,
        second: Offset,
    ) {
        composeRule.onNodeWithTag(MESSAGE_HOST_TAG).performTouchInput {
            down(first)
            up()
            advanceEventTime(
                (viewConfiguration.doubleTapMinTimeMillis + viewConfiguration.doubleTapTimeoutMillis) / 2,
            )
            down(second)
            up()
        }
    }

    protected fun singleTapOnMessageText(substring: String) {
        val pressOnHost = messageTextPositionOnHost(substring)
        composeRule.onNodeWithTag(MESSAGE_HOST_TAG).performTouchInput {
            down(pressOnHost)
            up()
        }
    }

    /** Host-space centre of the glyph at [charIndex] within [substring], defaulting to the substring's middle. */
    protected fun messageTextPositionOnHost(
        substring: String,
        charIndex: Int = substring.length / 2,
    ): Offset {
        val layoutResults = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(substring, substring = true, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action -> action(layoutResults) }
        val layout = layoutResults.single()
        val textBounds =
            composeRule
                .onNodeWithText(substring, substring = true, useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        val fullText = layout.layoutInput.text.text
        val targetOffset = fullText.indexOf(substring) + charIndex
        val glyphBounds = layout.getBoundingBox(targetOffset.coerceIn(0, fullText.length - 1))
        val pressInRoot =
            Offset(
                x = textBounds.left.value + glyphBounds.left + (glyphBounds.width / 2f),
                y = textBounds.top.value + glyphBounds.top + (glyphBounds.height / 2f),
            )
        val hostBounds = composeRule.onNodeWithTag(MESSAGE_HOST_TAG).getUnclippedBoundsInRoot()
        val pressOnHost =
            Offset(
                x = pressInRoot.x - hostBounds.left.value,
                y = pressInRoot.y - hostBounds.top.value,
            )

        return pressOnHost
    }

    protected fun waitForTts(
        engine: FakeSessionEngine,
        appState: WhiteNoiseAppState,
    ) {
        try {
            composeRule.waitUntil(timeoutMillis = 10_000) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                engine.spoken.isNotEmpty()
            }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError(
                "state=${appState.ttsController.state.value}; failure=${appState.ttsController.lastStartFailure}",
                timeout,
            )
        }
    }

    /** Message bubble host. */
    @Composable
    @Suppress("LongParameterList")
    protected fun messageBubbleHost(
        item: TimelineMessage,
        controller: ConversationController,
        appState: WhiteNoiseAppState,
        textSelectionMode: Boolean,
        onTextSelectionModeChange: (Boolean) -> Unit,
        isActionMenuOpen: Boolean = false,
        onActionMenuOpenChange: (Boolean) -> Unit = {},
        readOnly: Boolean = false,
    ) {
        val ttsState by appState.ttsController.state.collectAsState()
        CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides nativeTextMenuProvider) {
            MessageBubble(
                item = item,
                controller = controller,
                appState = appState,
                highlighted = false,
                selectionMode = false,
                textSelectionMode = textSelectionMode,
                onTextSelectionModeChange = onTextSelectionModeChange,
                onTextSelectionBoundsChange = {},
                batchSelectable = true,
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
                isActionMenuOpen = isActionMenuOpen,
                onActionMenuOpenChange = onActionMenuOpenChange,
                onQuickReactionsSave = {},
                onReplyPreviewClick = {},
                ttsHighlightPassage = timelineRowTtsHighlightPassage(item.record.messageIdHex, ttsState),
                ttsReadAloudProgress = timelineRowTtsReadAloudProgress(item.record.messageIdHex, ttsState),
                readOnly = readOnly,
            )
        }
    }

    protected class CapturingTextContextMenuProvider : TextContextMenuProvider {
        var dataProvider: TextContextMenuDataProvider? = null

        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider): Nothing {
            this.dataProvider = dataProvider
            awaitCancellation()
        }
    }

    /** App state with one signed-in account, a healthy conversation feed and, unless disabled, usable speech. */
    protected fun appStateWithTts(
        engine: FakeSessionEngine = FakeSessionEngine(),
        usableTts: Boolean = true,
    ): WhiteNoiseAppState {
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(EmptyDraftPersistence()),
                accountIdHexResolver = { null },
                accounts =
                    listOf(
                        AccountSummaryFfi(
                            label = ACCOUNT_REF,
                            accountIdHex = ACCOUNT_ID,
                            localSigning = true,
                            externalSigning = false,
                            signedOut = false,
                            running = true,
                            unlinked = false,
                        ),
                    ),
                activeAccountRef = ACCOUNT_REF,
            )
        // Gesture tests require a healthy native feed; feed loss is covered separately.
        appState.liveSubscriptionOverrides.conversation =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(ScriptedConversationTimelineSubscription(snapshotPage = null)),
                group = group(),
            ).subscriptions
        if (usableTts) appState.forceUsableTtsResolutionForTests()
        appState.ttsController.attachEngine(engine)
        return appState
    }

    protected fun conversationController(appState: WhiteNoiseAppState): ConversationController =
        ConversationController(appState = appState, initialGroup = group())

    /** Builds a received timeline message with the given body and optionally truncated content tokens. */
    protected fun timelineMessage(
        body: String,
        tokenizedPrefix: String? = null,
    ): TimelineMessage {
        val messageId = "05" + "00".repeat(31)
        return TimelineMessage(
            id = "msg:$messageId",
            record =
                AppMessageRecordFfi(
                    invalidated = false,
                    messageIdHex = messageId,
                    direction = "received",
                    groupIdHex = GROUP_ID,
                    sender = SENDER_ID,
                    plaintext = body,
                    contentTokens =
                        MarkdownDocumentFfi(
                            truncated = tokenizedPrefix != null,
                            blocks =
                                listOf(
                                    MarkdownBlockFfi.Paragraph(
                                        inlines = listOf(MarkdownInlineFfi.Text(tokenizedPrefix ?: body)),
                                    ),
                                ),
                            blankLinesBefore = byteArrayOf(),
                        ),
                    kind = 9uL,
                    tags = emptyList(),
                    sourceEpoch = null,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                    recordedAt = 1uL,
                    receivedAt = 1uL,
                    sticker = null,
                ),
            status = MessageStatus.Received,
        )
    }

    /** The same fixture message, sent by this account so it is eligible for editing. */
    protected fun ownTimelineMessage(body: String): TimelineMessage = ownCopy(timelineMessage(body))

    /** Re-addresses a fixture message as sent by this account. */
    protected fun ownCopy(item: TimelineMessage): TimelineMessage =
        item.copy(
            record = item.record.copy(direction = "sent", sender = ACCOUNT_ID),
            status = MessageStatus.Sent,
        )

    /** Mounts one production bubble in the tagged host used by the gesture helpers. */
    protected fun renderSingleBubble(
        item: TimelineMessage,
        controller: ConversationController,
        appState: WhiteNoiseAppState,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(
                        item = item,
                        controller = controller,
                        appState = appState,
                        textSelectionMode = false,
                        onTextSelectionModeChange = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    protected fun timelineMessageWithAutolink(): TimelineMessage {
        val body = "First sentence. Read https://example.com now. Third sentence."
        val item = timelineMessage(body)
        return item.copy(
            record =
                item.record.copy(
                    contentTokens =
                        MarkdownDocumentFfi(
                            truncated = false,
                            blocks =
                                listOf(
                                    MarkdownBlockFfi.Paragraph(
                                        inlines =
                                            listOf(
                                                MarkdownInlineFfi.Text("First sentence. Read "),
                                                MarkdownInlineFfi.Autolink(
                                                    url = "https://example.com",
                                                    kind = MarkdownAutolinkKindFfi.URI,
                                                    classification = MarkdownLinkDestinationKindFfi.WEB,
                                                ),
                                                MarkdownInlineFfi.Text(" now. Third sentence."),
                                            ),
                                    ),
                                ),
                            blankLinesBefore = byteArrayOf(),
                        ),
                ),
        )
    }

    protected fun projectedTtsEntry(item: TimelineMessage): TtsSpeakableEntry =
        runBlocking {
            projectTtsSpeakableEntry(
                message = item.record,
                editedText = null,
                senderDisplayName = "Sender",
                parseMarkdown = { error("stored content tokens must be used") },
            )!!
        }

    protected fun group() =
        AppGroupRecordFfi(
            groupIdHex = GROUP_ID,
            protocolProfile = AppProtocolProfileFfi.LEGACY,
            endpoint = "wss://relay.example",
            profilePresent = true,
            name = "Speak group",
            description = "",
            admins = listOf(ACCOUNT_ID),
            relays = emptyList(),
            nostrGroupIdHex = "03".repeat(32),
            avatarUrl = null,
            avatarDim = null,
            avatarThumbhash = null,
            imageHashHex = null,
            encryptedMedia =
                AppGroupEncryptedMediaComponentFfi(
                    componentId = 0x8008u,
                    component = "marmot.group.encrypted-media.v1",
                    required = true,
                    version = EncryptedMediaVersionFfi.V1,
                    mediaFormat = "encrypted-media-v1",
                    allowedLocatorKinds = listOf("blossom-v1"),
                    defaultBlobEndpoints =
                        listOf(
                            AppBlobEndpointFfi(
                                locatorKind = "blossom-v1",
                                baseUrl = "https://blossom.example",
                            ),
                        ),
                ),
            disappearingMessageSecs = 0uL,
            archived = false,
            pendingConfirmation = false,
            unrecoverable = false,
            selfMembership = SelfMembershipFfi.MEMBER,
            leaveRequestPending = false,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            disbanding = false,
            disbandRequest = null,
            disbanded = false,
            welcomerAccountIdHex = null,
            viaWelcomeMessageIdHex = null,
        )

    protected class EmptyDraftPersistence : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    protected companion object {
        const val ACCOUNT_REF = "personal"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val SENDER_ID = "02" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
        const val MESSAGE_HOST_TAG = "message-text-selection-host"
    }
}
