package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.isEphemeralPlaybackFileName
import dev.ipf.whitenoise.android.media.purgeMessagePlaybackPlaintext
import dev.ipf.whitenoise.android.media.setEphemeralPlaybackAppBackgrounded
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.removeMediaMemoryCacheEntry
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/** Device proof that ephemeral video playback files delete on exit/close and replay seamlessly from local cache. */
@RunWith(AndroidJUnit4::class)
class EphemeralVideoReplayAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val targetContext = ApplicationProvider.getApplicationContext<Context>()
    private val reference = videoReference()
    private val cacheKey = mediaCacheKey(ACCOUNT_REF, GROUP_ID, MESSAGE_ID, ATTACHMENT_INDEX)
    private lateinit var fixtureBytes: ByteArray
    private lateinit var appState: WhiteNoiseAppState
    private lateinit var controller: ConversationController
    private lateinit var viewerSessionState: ConversationMediaViewerSessionState
    private var activePlayer: Player? = null
    private var activeSessionId: Long? = null

    /** Creates a local-availability-seeded controller and verified video fixture. */
    @Before
    fun setUp() {
        setEphemeralPlaybackAppBackgrounded(false)
        appState = localAppState(targetContext)
        controller =
            ConversationController(
                appState = appState,
                initialGroup = mediaGroup(),
                accountRefOverride = ACCOUNT_REF,
            )
        purgeMessagePlaybackPlaintext(targetContext.cacheDir, setOf(MESSAGE_ID))
        fixtureBytes = readVerifiedVideoFixture()
        runOnMain { appState.cacheMediaPlaintext(cacheKey, fixtureBytes) }
    }

    /** Clears seeded cache state and any ephemeral playback artifacts created by the test. */
    @After
    fun tearDown() {
        runOnMain { appState.removeMediaMemoryCacheEntry(cacheKey) }
        try {
            if (::controller.isInitialized) controller.onCleared()
        } finally {
            setEphemeralPlaybackAppBackgrounded(false)
            purgeMessagePlaybackPlaintext(targetContext.cacheDir, setOf(MESSAGE_ID))
        }
    }

    /** Leaving a video bubble deletes its ephemeral plaintext file, and re-entering rematerializes a fresh one. */
    @Test
    fun ephemeralVideoIsDeletedOnScreenExitAndRematerializedOnReturn() {
        var sourceCalls = 0
        var viewerOpens = 0
        var showBubble by mutableStateOf(true)
        val firstFile =
            runBlocking {
                materializeVideoAttachment(targetContext, MESSAGE_ID, ATTACHMENT_INDEX, reference) {
                    sourceCalls++
                    fixtureBytes
                }
            }
        assertTrue(isEphemeralPlaybackFileName(firstFile.name))
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                if (showBubble) {
                    MediaVideoBubble(
                        item = videoTimelineMessage(),
                        attachmentIndex = ATTACHMENT_INDEX,
                        reference = reference,
                        controller = controller,
                        appState = appState,
                        onOpenConversationMedia = { viewerOpens++ },
                        mine = true,
                        videoFileResolver = countingResolver { sourceCalls++ },
                    )
                } else {
                    Text("other screen")
                }
            }
        }
        awaitLocalPlayAffordance()
        clickVideoOpenTag()
        composeRule.waitUntil(PLAYER_TIMEOUT_MS) { viewerOpens == 1 }
        composeRule.runOnIdle { showBubble = false }
        composeRule.waitUntil(PLAYER_TIMEOUT_MS) { !firstFile.exists() }
        composeRule.runOnIdle { showBubble = true }
        awaitLocalPlayAffordance()
        clickVideoOpenTag()
        composeRule.waitUntil(PLAYER_TIMEOUT_MS) { viewerOpens == 2 }
        assertEquals("re-entering after ephemeral retirement must rematerialize", 2, sourceCalls)
        val secondFile = cachedVideoAttachmentFile(targetContext, MESSAGE_ID, ATTACHMENT_INDEX, reference)
        assertNotNull(secondFile)
        assertTrue(isEphemeralPlaybackFileName(requireNotNull(secondFile).name))
        assertTrue(secondFile.name != firstFile.name)
    }

    /**
     * Keeping the originating bubble mounted across real viewer dismissal deletes the ephemeral playback file on close
     * and replays from local availability on the very next single tap without requiring an extra tap.
     */
    @Test
    fun ephemeralVideoReplaysInOneTapWhileOriginBubbleStaysMounted() {
        var sourceCalls = 0
        val resolver = countingResolver { sourceCalls++ }
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) { MountedOriginAndViewerHost(resolver) }
        }
        awaitLocalPlayAffordance()
        val firstFile =
            requireNotNull(cachedVideoAttachmentFile(targetContext, MESSAGE_ID, ATTACHMENT_INDEX, reference))
        assertTrue(isEphemeralPlaybackFileName(firstFile.name))
        clickVideoOpenTag()
        awaitPlayerReady()
        val firstSession = requireNotNull(activeSessionId)

        dismissViewerAndAwaitDeleted(firstFile)
        clickVideoOpenTag()
        composeRule.waitUntil(PLAYER_TIMEOUT_MS) { activeSessionId != null && activeSessionId != firstSession }
        awaitPlayerReady()
        assertEquals("replaying after dismissal must rematerialize once", 2, sourceCalls)
        val secondFile =
            requireNotNull(cachedVideoAttachmentFile(targetContext, MESSAGE_ID, ATTACHMENT_INDEX, reference))
        assertTrue(isEphemeralPlaybackFileName(secondFile.name))
        assertTrue(secondFile.name != firstFile.name)

        dismissViewerAndAwaitDeleted(secondFile)
    }

    /** Mounts the originating video bubble alongside the real viewer session host. */
    @Suppress("FunctionNaming")
    @Composable
    private fun MountedOriginAndViewerHost(resolver: VideoViewerFileResolver) {
        val sessionState =
            rememberConversationMediaViewerSessionState(
                ConversationMediaViewerOwner(ACCOUNT_REF, GROUP_ID, runtimeGeneration = appState.runtimeGeneration),
            ).also { viewerSessionState = it }
        Box(Modifier.fillMaxSize()) {
            MediaVideoBubble(
                item = videoTimelineMessage(),
                attachmentIndex = ATTACHMENT_INDEX,
                reference = reference,
                controller = controller,
                appState = appState,
                onOpenConversationMedia = { request -> sessionState.open(request) },
                mine = true,
                videoFileResolver = resolver,
            )
            ConversationMediaViewerSessionHost(sessionState) { active ->
                activeSessionId = active.sessionId
                val request = active.request
                ConversationMediaViewer(
                    controller = controller,
                    appState = appState,
                    conversationVisualPages = emptyList(),
                    messageIdHex = request.messageIdHex,
                    attachments = request.attachments,
                    tappedAttachmentIndex = request.tappedAttachmentIndex,
                    sender = request.sender,
                    recordedAt = request.recordedAt,
                    mine = request.mine,
                    onDismiss = { sessionState.dismiss(active.sessionId) },
                    selectedAttachment = active.selectedAttachment,
                    onSelectedAttachmentChange = { selected -> sessionState.selectPage(active.sessionId, selected) },
                    onVideoPlayerChanged = { activePlayer = it },
                    videoFileResolver = resolver,
                )
            }
        }
    }

    /** Returns a resolver that counts materialization calls and serves [fixtureBytes]. */
    private fun countingResolver(onCall: () -> Unit): VideoViewerFileResolver =
        { context, _, messageId, index, resolvedReference, _, _ ->
            materializeVideoAttachment(context, messageId, index, resolvedReference) {
                onCall()
                fixtureBytes
            }
        }

    /** Clicks the video bubble open affordance for the test attachment. */
    private fun clickVideoOpenTag() {
        composeRule
            .onNodeWithTag(videoAttachmentOpenTestTag(MESSAGE_ID, ATTACHMENT_INDEX), useUnmergedTree = true)
            .performClick()
    }

    /** Dismisses the open viewer and waits until [file] is deleted from disk. */
    private fun dismissViewerAndAwaitDeleted(file: java.io.File) {
        composeRule.onNodeWithContentDescription(targetContext.getString(R.string.close)).performClick()
        composeRule.waitUntil(PLAYER_TIMEOUT_MS) { viewerSessionState.active == null && !file.exists() }
    }

    /** Waits until the local video Play affordance is rendered on the bubble. */
    private fun awaitLocalPlayAffordance() {
        val playLabel = targetContext.getString(R.string.reply_media_video)
        composeRule.waitUntil(PLAYER_TIMEOUT_MS) {
            composeRule.onAllNodesWithContentDescription(playLabel).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Waits until the active viewer Media3 player reaches `STATE_READY`. */
    private fun awaitPlayerReady() {
        composeRule.waitUntil(PLAYER_TIMEOUT_MS) {
            var ready = false
            composeRule.runOnIdle { ready = activePlayer?.playbackState == Player.STATE_READY }
            ready
        }
    }

    /** Runs [block] synchronously on the instrumentation main thread. */
    private fun runOnMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    /** Decodes and SHA-256-verifies the bundled local MP4 test asset. */
    private fun readVerifiedVideoFixture(): ByteArray {
        val encoded =
            InstrumentationRegistry
                .getInstrumentation()
                .context.assets
                .open(VIDEO_FIXTURE_ASSET)
                .bufferedReader()
                .use { it.readText() }
        val decoded = Base64.decode(encoded, Base64.DEFAULT)
        val digest =
            MessageDigest
                .getInstance("SHA-256")
                .digest(decoded)
                .joinToString(separator = "") { byte ->
                    (byte.toInt() and 0xff).toString(radix = 16).padStart(length = 2, padChar = '0')
                }
        assertEquals(VIDEO_FIXTURE_SHA256, digest)
        return decoded
    }

    /** Builds a signed-in local app state matching the controller's active account. */
    private fun localAppState(context: Context) =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(NoOpDraftPersistence),
            accountIdHexResolver = { SENDER_ID },
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = ACCOUNT_REF,
                        accountIdHex = SENDER_ID,
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            activeAccountRef = ACCOUNT_REF,
        )

    /** Builds the synthetic encrypted video reference for this test. */
    private fun videoReference() =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = "aa".repeat(32),
            plaintextSha256 = "bb".repeat(32),
            nonceHex = "cc".repeat(12),
            fileName = "silent-black-10s.mp4",
            mediaType = "video/mp4",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 1uL,
            dim = "320x180",
            thumbhash = null,
        )

    /** Builds the sent timeline row carrying the test video attachment. */
    private fun videoTimelineMessage() =
        TimelineMessage(
            id = "msg:$MESSAGE_ID",
            record =
                AppMessageRecordFfi(
                    messageIdHex = MESSAGE_ID,
                    invalidated = false,
                    direction = "sent",
                    groupIdHex = GROUP_ID,
                    sender = SENDER_ID,
                    plaintext = "",
                    contentTokens =
                        MarkdownDocumentFfi(
                            truncated = false,
                            blankLinesBefore = byteArrayOf(),
                            blocks = emptyList(),
                        ),
                    kind = 9uL,
                    tags = emptyList(),
                    sourceEpoch = reference.sourceEpoch,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                    recordedAt = 1uL,
                    receivedAt = 1uL,
                    sticker = null,
                ),
            status = MessageStatus.Sent,
        )

    /** Builds the local encrypted-media-capable group record for this test. */
    private fun mediaGroup() =
        AppGroupRecordFfi(
            groupIdHex = GROUP_ID,
            protocolProfile = AppProtocolProfileFfi.LEGACY,
            endpoint = "wss://relay.example",
            profilePresent = true,
            name = "Ephemeral video replay test",
            description = "",
            admins = emptyList(),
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
                    allowedLocatorKinds = emptyList(),
                    defaultBlobEndpoints = emptyList(),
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

    private companion object {
        const val ACCOUNT_REF = "personal"
        val MESSAGE_ID = "57".repeat(32)
        val GROUP_ID = "58".repeat(32)
        val SENDER_ID = "59".repeat(32)
        const val ATTACHMENT_INDEX = 0
        const val VIDEO_FIXTURE_ASSET = "silent-black-10s.mp4.b64"
        const val VIDEO_FIXTURE_SHA256 = "83fbcd994ece32535285a0ea6505c681cb96c471736308316eabda90cced9f51"
        const val PLAYER_TIMEOUT_MS = 15_000L
    }
}

private object NoOpDraftPersistence : DraftPersistence {
    /** Returns an empty draft map for local UI tests. */
    override fun read(): Map<String, String> = emptyMap()

    /** Ignores draft persistence writes in local UI tests. */
    override fun write(
        key: String,
        value: String?,
    ) = Unit
}
