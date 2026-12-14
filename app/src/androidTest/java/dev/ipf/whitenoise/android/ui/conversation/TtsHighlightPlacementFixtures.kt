package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.AnnotatedString
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.marmotkit.MarkdownListItemFfi
import dev.ipf.marmotkit.MarkdownListKindFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsSpeechEngine
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import java.util.Locale

/** Reusable data, replay-engine and pixel fixtures for read-aloud placement scenarios. */
internal object TtsHighlightPlacementFixtures {
    fun SemanticsNode.descendants(): List<SemanticsNode> = children + children.flatMap { it.descendants() }

    fun SemanticsNode.text(): String =
        config
            .getOrNull(SemanticsProperties.Text)
            .orEmpty()
            .joinToString("") { annotated: AnnotatedString -> annotated.text }

    data class PixelPoint(
        val x: Float,
        val y: Float,
    )

    data class RenderedFrame(
        val width: Int,
        val height: Int,
        val pixels: IntArray,
    ) {
        /** Lists centers of pixels changed between equal-sized frames. */
        fun changedPixels(other: RenderedFrame): List<PixelPoint> {
            assertEquals(width, other.width)
            assertEquals(height, other.height)
            return pixels.indices
                .filter { pixels[it] != other.pixels[it] }
                .map { index -> PixelPoint(index % width + 0.5f, index / width + 0.5f) }
        }
    }

    enum class SentenceStartPlacement {
        WrappedLineStart,
        MidLine,
    }

    /** Places a local character cell into root coordinates. */
    fun androidx.compose.ui.geometry.Rect.translate(
        x: Float,
        y: Float,
    ): androidx.compose.ui.geometry.Rect =
        androidx.compose.ui.geometry
            .Rect(left + x, top + y, right + x, bottom + y)

    /** Pixel-center containment with one-pixel rasterization tolerance by default. */
    fun androidx.compose.ui.geometry.Rect.contains(
        x: Float,
        y: Float,
        tolerance: Float = 1f,
    ): Boolean = x >= left - tolerance && x <= right + tolerance && y >= top - tolerance && y <= bottom + tolerance

    /** Captures a root-sized frame so exact changed-pixel coordinates remain comparable. */
    fun ComposeContentTestRule.captureFrame(useUnmergedTree: Boolean = true): RenderedFrame {
        val pixelMap = onRoot(useUnmergedTree = useUnmergedTree).captureToImage().toPixelMap()
        return RenderedFrame(
            width = pixelMap.width,
            height = pixelMap.height,
            pixels =
                IntArray(pixelMap.width * pixelMap.height) { index ->
                    pixelMap[index % pixelMap.width, index / pixelMap.width].toArgb()
                },
        )
    }

    /** Mounts a full-width production timeline row and waits for initial layout to settle. */
    fun ComposeContentTestRule.mountTtsTimelineRow(
        record: AppMessageRecordFfi,
        controller: ConversationController,
        appState: WhiteNoiseAppState,
    ) {
        setContent {
            val item = timelineMessage(record)
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth()) {
                    key(item.record.messageIdHex) {
                        TtsHighlightTimelineRow(item, controller, appState)
                    }
                }
            }
        }
        waitForIdle()
    }

    /** Projects [record] into a speakable entry using [document] as its parsed Markdown tree. */
    fun projectSpeakableEntry(
        record: AppMessageRecordFfi,
        document: MarkdownDocumentFfi = record.contentTokens,
    ): TtsSpeakableEntry =
        runBlocking {
            projectTtsSpeakableEntry(
                message = record,
                editedText = null,
                senderDisplayName = SENDER_NAME,
                parseMarkdown = { document },
            )!!
        }

    fun timelineMessage(record: AppMessageRecordFfi): TimelineMessage =
        TimelineMessage(
            id = "msg:${record.messageIdHex}",
            record = record,
            status = MessageStatus.Received,
        )

    /** Builds a received message record whose plaintext and markdown document can be spoken. */
    fun speakableRecord(
        plaintext: String,
        document: MarkdownDocumentFfi = plainTextDocument(plaintext),
        messageIdHex: String = MESSAGE_ID,
    ) = AppMessageRecordFfi(
        messageIdHex = messageIdHex,
        invalidated = false,
        direction = "received",
        groupIdHex = GROUP_ID,
        sender = SENDER_ID,
        plaintext = plaintext,
        contentTokens = document,
        kind = 9uL,
        tags = emptyList(),
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        recordedAt = 1uL,
        receivedAt = 1uL,
        sticker = null,
    )

    fun plainTextDocument(text: String) =
        MarkdownDocumentFfi(
            truncated = false,
            blankLinesBefore = byteArrayOf(),
            blocks = listOf(MarkdownBlockFfi.Paragraph(inlines = listOf(MarkdownInlineFfi.Text(text)))),
        )

    /**
     * Mirrors the shapes a tester actually reads aloud: a heading, emphasis,
     * inline code, a link, a list, and a quote. Each rendered leaf must still
     * align with the projected speech text for the highlight to survive.
     */
    fun richDocument() =
        MarkdownDocumentFfi(
            truncated = false,
            blankLinesBefore = byteArrayOf(0, 0, 0, 0),
            blocks =
                listOf(
                    MarkdownBlockFfi.Heading(
                        level = 1u,
                        inlines = listOf(MarkdownInlineFfi.Text("Release notes")),
                    ),
                    MarkdownBlockFfi.Paragraph(
                        inlines =
                            listOf(
                                MarkdownInlineFfi.Text("Important "),
                                MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("bright"))),
                                MarkdownInlineFfi.Text(" details with "),
                                MarkdownInlineFfi.Code("code"),
                                MarkdownInlineFfi.Text(" and "),
                                MarkdownInlineFfi.Link(
                                    dest = "https://example.com/docs",
                                    title = null,
                                    children = listOf(MarkdownInlineFfi.Text("a link")),
                                    classification = MarkdownLinkDestinationKindFfi.WEB,
                                    verdict =
                                        MarkdownLinkVerdictFfi.External(
                                            "https://example.com/docs",
                                            null,
                                            emptyList(),
                                        ),
                                ),
                                MarkdownInlineFfi.Text("."),
                            ),
                    ),
                    MarkdownBlockFfi.ListBlock(
                        kind = MarkdownListKindFfi.Bullet("-"),
                        tight = true,
                        items =
                            listOf(
                                MarkdownListItemFfi(
                                    blocks =
                                        listOf(
                                            MarkdownBlockFfi.Paragraph(
                                                inlines = listOf(MarkdownInlineFfi.Text("First item.")),
                                            ),
                                        ),
                                    checked = null,
                                    blankLinesBefore = byteArrayOf(0),
                                ),
                            ),
                    ),
                    MarkdownBlockFfi.BlockQuote(
                        blocks =
                            listOf(
                                MarkdownBlockFfi.Paragraph(
                                    inlines = listOf(MarkdownInlineFfi.Text("A quoted line.")),
                                ),
                            ),
                        blankLinesBefore = byteArrayOf(0),
                    ),
                ),
        )

    /** Keeps the selected second sentence in a styled Markdown leaf between plain siblings. */
    fun markdownSentenceDocument() =
        MarkdownDocumentFfi(
            truncated = false,
            blankLinesBefore = byteArrayOf(),
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        inlines =
                            listOf(
                                MarkdownInlineFfi.Text("$FIRST_SENTENCE "),
                                MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text(SECOND_SENTENCE))),
                                MarkdownInlineFfi.Text(" $THIRD_SENTENCE"),
                            ),
                    ),
                ),
        )

    /** Builds an app state with one running local-signing account for TTS highlight tests. */
    fun appState(context: Context) =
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

    fun group(name: String = "Read-aloud placement group") =
        AppGroupRecordFfi(
            groupIdHex = GROUP_ID,
            protocolProfile = AppProtocolProfileFfi.LEGACY,
            endpoint = "wss://relay.example",
            profilePresent = true,
            name = name,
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
            reinitialized = false,
            successorGroupIdHex = null,
            successorStatus = null,
            welcomerAccountIdHex = null,
            viaWelcomeMessageIdHex = null,
        )

    private class EmptyDraftPersistence : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    class ReplayEngine : TtsSpeechEngine {
        val submitted = mutableListOf<String>()
        private val spoken = mutableListOf<String>()
        private var current = 0
        private var rangeCallback: ((String?, Int, Int, Int) -> Unit)? = null
        private var startCallback: ((String?) -> Unit)? = null
        private var doneCallback: ((String?) -> Unit)? = null

        override fun setLanguage(locale: Locale): Int = TextToSpeech.LANG_AVAILABLE

        override fun setSpeechRate(rate: Float) = Unit

        override fun setCallbacks(
            onStart: (String?) -> Unit,
            onDone: (String?) -> Unit,
            onError: (String?, Int) -> Unit,
            onRangeStart: (String?, Int, Int, Int) -> Unit,
            onStop: (String?, Boolean) -> Unit,
        ) {
            startCallback = onStart
            doneCallback = onDone
            rangeCallback = onRangeStart
        }

        override fun clearCallbacks() {
            rangeCallback = null
            startCallback = null
            doneCallback = null
        }

        /** Completes utterances until [chunkIndex] is the one being spoken. */
        fun advanceTo(chunkIndex: Int) {
            while (current < chunkIndex) {
                doneCallback?.invoke(spoken[current])
                current++
                startCallback?.invoke(spoken[current])
            }
        }

        override fun speak(
            text: String,
            utteranceId: String,
        ): Int {
            spoken += utteranceId
            submitted += text
            return TextToSpeech.SUCCESS
        }

        override fun stop() = Unit

        fun start(chunkIndex: Int) {
            startCallback?.invoke(spoken[chunkIndex])
        }

        fun done(chunkIndex: Int) {
            doneCallback?.invoke(spoken[chunkIndex])
        }

        /**
         * The queue submits every chunk up front, so the utterance being spoken
         * is not the last one submitted. Addressing the wrong one is silently
         * rejected as stale, which looks exactly like a passing test.
         */
        fun range(
            chunkIndex: Int,
            start: Int,
            end: Int,
        ) {
            rangeCallback?.invoke(spoken[chunkIndex], start, end, 0)
        }
    }

    const val SENDER_NAME = "Alice"
    const val PREFIX = "$SENDER_NAME: "
    const val ACCOUNT_REF = "personal"
    val ACCOUNT_ID = "01" + "00".repeat(31)
    val SENDER_ID = "02" + "00".repeat(31)
    val GROUP_ID = "04" + "00".repeat(31)
    val MESSAGE_ID = "09" + "00".repeat(31)

    const val RICH_BODY =
        "# Release notes\n\nImportant **bright** details with `code` and " +
            "[a link](https://example.com/docs).\n\n- First item.\n\n> A quoted line."

    const val BODY = "Hello bright world of steady careful reading."
    val WORDS = listOf("Hello", "bright", "world", "steady", "careful", "reading")

    const val FIRST_SENTENCE = "The first sentence sits here."
    const val SECOND_SENTENCE = "The second one follows it."
    const val TWO_SENTENCES = "$FIRST_SENTENCE $SECOND_SENTENCE"
    const val THIRD_SENTENCE = "The third sentence stays clear."
    const val THREE_SENTENCES = "$FIRST_SENTENCE $SECOND_SENTENCE $THIRD_SENTENCE"
    val SECOND_SENTENCE_START = THREE_SENTENCES.indexOf(SECOND_SENTENCE)
    const val MIN_WRAP_WIDTH = 120
    const val MAX_WRAP_WIDTH = 480
    const val WRAP_WIDTH_STEP_DP = 4
    const val TEST_LOG_TAG = "WnTtsPlacement"
    const val RTL_FIRST_SENTENCE = "המשפט הראשון כאן."
    const val RTL_SECOND_SENTENCE = "המשפט השני מודגש."
    const val RTL_THIRD_SENTENCE = "המשפט השלישי נשאר נקי."
    const val RTL_THREE_SENTENCES = "$RTL_FIRST_SENTENCE $RTL_SECOND_SENTENCE $RTL_THIRD_SENTENCE"
}

/** Renders the production timeline message bubble with inert chrome callbacks for TTS tests. */
@Composable
internal fun TtsHighlightTimelineRow(
    item: TimelineMessage,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    collapseLongMessages: Boolean = false,
) {
    TimelineRowMessageBubble(
        messageIdHex = item.record.messageIdHex,
        item = item,
        controller = controller,
        appState = appState,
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
        onQuickReactionsSave = {},
        onReplyPreviewClick = {},
        showSenderName = false,
        showSenderAvatar = false,
        collapseLongMessages = collapseLongMessages,
        readOnly = false,
        parseMarkdown = { item.record.contentTokens },
    )
}
