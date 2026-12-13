package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ConversationMarkdownTranscript
import dev.ipf.whitenoise.android.core.ConversationTranscriptTimelineReader
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.MarkdownTranscriptRangeChangedException
import dev.ipf.whitenoise.android.state.MarkdownTranscriptScope
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.captureMarkdownVisibilitySnapshot
import dev.ipf.whitenoise.android.state.exportConversationMarkdownTranscriptFile
import dev.ipf.whitenoise.android.state.markdownExportTitle
import dev.ipf.whitenoise.android.state.prepareMarkdownTranscriptScope
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** Verifies Markdown confirmation disclosure, cancellation, denied writes, and account-switch fencing (#5161). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MarkdownTranscriptSaveTest {
    @get:Rule
    val composeRule = createComposeRule()

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun confirmationDialogShowsRangeAndUnencryptedWarningAndGatesPicker() {
        val resources = RuntimeEnvironment.getApplication().resources
        var confirmed = 0
        var dismissed = 0
        val ownerKey = mutableStateOf("owner-1")
        composeRule.setContent {
            WhiteNoiseTheme {
                MarkdownTranscriptConfirmDialog(
                    ownerKey = ownerKey.value,
                    scope = MarkdownTranscriptScope("2023-11-14", "2023-11-16"),
                    confirmEnabled = true,
                    onConfirm = { confirmed++ },
                    onDismiss = { dismissed++ },
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.waitForIdle()

        val expectedMessage =
            resources.getString(R.string.save_markdown_transcript_confirm_range, "2023-11-14", "2023-11-16")
        composeRule.onNodeWithText(expectedMessage).assertIsDisplayed()
        assertTrue(expectedMessage.contains("unencrypted", ignoreCase = true))

        composeRule.onNodeWithText(resources.getString(R.string.cancel)).performClick()
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.waitForIdle()
        assertEquals(0, confirmed)
        assertEquals(1, dismissed)

        ownerKey.value = "owner-2"
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(resources.getString(R.string.save_markdown_transcript_confirm)).performClick()
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.waitForIdle()
        assertEquals(1, confirmed)
    }

    @Test
    fun deniedStorageWriteDiscardsIncompleteOutputAndRemovesTemporaryFile() =
        runTest {
            var discarded = false
            val owner =
                TranscriptSaveOwner(
                    current = { true },
                    export = { dir -> File(dir, "transcript.md").apply { writeText("# Chat\n\nHello\n") } },
                )
            val failingOutput =
                object : OutputStream() {
                    override fun write(b: Int): Unit = throw IOException("storage write denied")

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Unit = throw IOException("storage write denied")
                }

            var caught: Throwable? = null
            try {
                saveConversationTranscript(
                    cacheDir = temporary.root,
                    accountRef = "account-a",
                    owner = owner,
                    openOutput = { failingOutput },
                    discardOutput = { discarded = true },
                )
            } catch (error: IOException) {
                caught = error
            }

            assertTrue(caught is IOException)
            assertTrue("denied write must discard incomplete SAF destination", discarded)
            assertNoTemporaryFiles()
        }

    @Test
    fun switchingAccountWhilePreparingNeverWritesDestinationAndCleansTempFile() =
        runTest {
            var activeAccount = "account-a"
            var destinationOpened = false
            var discarded = false
            val owner =
                TranscriptSaveOwner(
                    current = { activeAccount == "account-a" },
                    export = { dir ->
                        val staged = File(dir, "transcript.md").apply { writeText("# Secret Chat\n") }
                        activeAccount = "account-b"
                        staged
                    },
                )

            var caught: Throwable? = null
            try {
                saveConversationTranscript(
                    cacheDir = temporary.root,
                    accountRef = "account-a",
                    owner = owner,
                    openOutput = {
                        destinationOpened = true
                        ByteArrayOutputStream()
                    },
                    discardOutput = { discarded = true },
                )
            } catch (cancelled: CancellationException) {
                caught = cancelled
            }

            assertTrue(caught is CancellationException)
            assertFalse("account switch during preparation must never open destination", destinationOpened)
            assertTrue("interrupted destination must be discarded", discarded)
            assertNoTemporaryFiles()
        }

    @Test
    fun cancellationWhilePreparingCleansStagedMarkdownDirectory() =
        runTest {
            val staged = CompletableDeferred<Unit>()
            val owner =
                TranscriptSaveOwner(
                    current = { true },
                    export = { dir ->
                        File(dir, "transcript.md").writeText("# Partial\n")
                        staged.complete(Unit)
                        awaitCancellation()
                    },
                )
            val job =
                launch {
                    saveConversationTranscript(
                        cacheDir = temporary.root,
                        accountRef = "account-a",
                        owner = owner,
                        openOutput = { error("Must not open destination after cancel") },
                        discardOutput = {},
                    )
                }
            staged.await()
            job.cancelAndJoin()
            assertNoTemporaryFiles()
        }

    @Test
    fun scopeDerivesFullPagedHistoryAndExportRejectsChangedRangeForReconfirmation() =
        runTest {
            val appState = controllerAppState()
            val controller = directMessageController(appState)
            val olderMessage = timelineRecord("11".repeat(32), "Older stored page", 1_700_000_000uL) // 2023-11-14
            val recentMessage = timelineRecord("22".repeat(32), "Loaded window", 1_700_092_800uL) // 2023-11-16
            var extraNewerMessage: TimelineMessageRecordFfi? = null
            val pagedReader =
                object : ConversationTranscriptTimelineReader {
                    override suspend fun timelineMessages(
                        accountRef: String,
                        query: TimelineMessageQueryFfi,
                    ): TimelinePageFfi =
                        if (query.before == null) {
                            TimelinePageFfi(
                                messages = listOfNotNull(extraNewerMessage, recentMessage),
                                hasMoreBefore = true,
                                hasMoreAfter = false,
                            )
                        } else {
                            TimelinePageFfi(
                                messages = listOf(olderMessage),
                                hasMoreBefore = false,
                                hasMoreAfter = false,
                            )
                        }
                }

            val scope =
                controller.prepareMarkdownTranscriptScope(
                    zoneId = ZoneOffset.UTC,
                    timelineReader = pagedReader,
                    mainDispatcher = Dispatchers.Unconfined,
                )
            assertEquals("2023-11-14", scope?.oldestDateLabel)
            assertEquals("2023-11-16", scope?.newestDateLabel)

            // A message arriving before saving must abort writing, discard the destination,
            // and return the updated range for reconfirmation.
            extraNewerMessage = timelineRecord("33".repeat(32), "New message", 1_700_179_200uL) // 2023-11-17
            var discarded = false
            var opened = false
            var caught: MarkdownTranscriptRangeChangedException? = null
            val owner =
                TranscriptSaveOwner(
                    current = { true },
                    export = { dir ->
                        controller.exportConversationMarkdownTranscriptFile(
                            cacheDir = dir,
                            expectedScope = scope,
                            exportedAt = Instant.parse("2023-11-17T12:00:00Z"),
                            zoneId = ZoneOffset.UTC,
                            timelineReader = pagedReader,
                            mainDispatcher = Dispatchers.Unconfined,
                        )
                    },
                )
            try {
                saveConversationTranscript(
                    cacheDir = temporary.root,
                    accountRef = ACCOUNT_REF,
                    owner = owner,
                    openOutput = {
                        opened = true
                        ByteArrayOutputStream()
                    },
                    discardOutput = { discarded = true },
                )
            } catch (changed: MarkdownTranscriptRangeChangedException) {
                caught = changed
            }

            assertNotNull("Range change before saving must request reconfirmation", caught)
            assertEquals("2023-11-14", caught?.updatedScope?.oldestDateLabel)
            assertEquals("2023-11-17", caught?.updatedScope?.newestDateLabel)
            assertFalse("Range change must not write output before reconfirmation", opened)
            assertTrue("Range change must discard the created destination", discarded)
            assertNoTemporaryFiles()
        }

    @Test
    fun sameDayMessageArrivingWhilePickerIsOpenStillWritesTranscriptToAcceptedDestination() =
        runTest {
            val appState = controllerAppState()
            val controller = directMessageController(appState)
            val olderMessage = timelineRecord("11".repeat(32), "Older stored page", 1_700_000_000uL) // 2023-11-14
            val recentMessage = timelineRecord("22".repeat(32), "Loaded window", 1_700_092_800uL) // 2023-11-16 00:00Z
            var sameDayArrival: TimelineMessageRecordFfi? = null
            val pagedReader =
                object : ConversationTranscriptTimelineReader {
                    override suspend fun timelineMessages(
                        accountRef: String,
                        query: TimelineMessageQueryFfi,
                    ): TimelinePageFfi =
                        if (query.before == null) {
                            TimelinePageFfi(
                                messages = listOfNotNull(sameDayArrival, recentMessage),
                                hasMoreBefore = true,
                                hasMoreAfter = false,
                            )
                        } else {
                            TimelinePageFfi(
                                messages = listOf(olderMessage),
                                hasMoreBefore = false,
                                hasMoreAfter = false,
                            )
                        }
                }

            val scope =
                controller.prepareMarkdownTranscriptScope(
                    zoneId = ZoneOffset.UTC,
                    timelineReader = pagedReader,
                    mainDispatcher = Dispatchers.Unconfined,
                )
            assertEquals(MarkdownTranscriptScope("2023-11-14", "2023-11-16"), scope)

            // Deliver a newer message on the same calendar day (2023-11-16 12:00Z) while the picker is open.
            sameDayArrival = timelineRecord("33".repeat(32), "Same-day update", 1_700_136_000uL)
            var discarded = false
            val destination = ByteArrayOutputStream()
            val owner =
                TranscriptSaveOwner(
                    current = { true },
                    export = { dir ->
                        controller.exportConversationMarkdownTranscriptFile(
                            cacheDir = dir,
                            expectedScope = scope,
                            exportedAt = Instant.parse("2023-11-16T12:05:00Z"),
                            zoneId = ZoneOffset.UTC,
                            timelineReader = pagedReader,
                            mainDispatcher = Dispatchers.Unconfined,
                        )
                    },
                )

            saveConversationTranscript(
                cacheDir = temporary.root,
                accountRef = ACCOUNT_REF,
                owner = owner,
                openOutput = { destination },
                discardOutput = { discarded = true },
            )

            assertFalse("Same-day message must not discard the accepted destination", discarded)
            val savedMarkdown = destination.toString(Charsets.UTF_8.name())
            assertTrue(savedMarkdown.contains("Older stored page"))
            assertTrue(savedMarkdown.contains("Loaded window"))
            assertTrue(savedMarkdown.contains("Same-day update"))
            assertNoTemporaryFiles()
        }

    @Test
    fun unnamedDirectChatExportOmitsPrivateContactNicknameFromHeadingAndFilename() =
        runTest {
            val appState = controllerAppState()
            appState.setContactNickname(PEER_ID, "Private Dentist")
            appState.profiles.seedPresentationForTest(PEER_ID, ProfilePresentation("Alex Public", avatarUrl = null))
            val controller = directMessageController(appState)

            val exportTitle = controller.markdownExportTitle(GroupTitleCopy.Default)
            val suggestedName = ConversationMarkdownTranscript.suggestedFileName(controller.group, exportTitle)
            assertEquals("Alex Public", exportTitle)
            assertEquals("white-noise-transcript-alex-public.md", suggestedName)
            assertFalse(suggestedName.contains("dentist", ignoreCase = true))

            val reader =
                object : ConversationTranscriptTimelineReader {
                    override suspend fun timelineMessages(
                        accountRef: String,
                        query: TimelineMessageQueryFfi,
                    ): TimelinePageFfi =
                        TimelinePageFfi(
                            messages = listOf(timelineRecord("44".repeat(32), "Hello", 1_700_000_000uL)),
                            hasMoreBefore = false,
                            hasMoreAfter = false,
                        )
                }
            val exported =
                controller.exportConversationMarkdownTranscriptFile(
                    cacheDir = temporary.root,
                    conversationTitle = exportTitle,
                    exportedAt = Instant.parse("2023-11-15T12:00:00Z"),
                    zoneId = ZoneOffset.UTC,
                    timelineReader = reader,
                    mainDispatcher = Dispatchers.Unconfined,
                )
            val markdown = requireNotNull(exported).readText()
            assertTrue(markdown.startsWith("# Alex Public\n"))
            assertFalse(markdown.contains("Private Dentist"))
        }

    @Test
    fun visibilitySnapshotCapturesReadAnchorsOnControllerMainDispatcher() =
        runTest {
            val appState = controllerAppState()
            val controller = directMessageController(appState)
            val capturedThread = AtomicReference<String>()
            val mainExecutor =
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "controller-main-test")
                }
            val baseMainDispatcher = mainExecutor.asCoroutineDispatcher()
            val recordingMainDispatcher =
                object : kotlinx.coroutines.CoroutineDispatcher() {
                    override fun dispatch(
                        context: kotlin.coroutines.CoroutineContext,
                        block: Runnable,
                    ) {
                        baseMainDispatcher.dispatch(context) {
                            capturedThread.set(Thread.currentThread().name)
                            block.run()
                        }
                    }
                }
            try {
                val mutator =
                    launch(baseMainDispatcher) {
                        repeat(200) { index ->
                            controller.readAnchoredAtSeconds["msg-$index"] = index.toULong()
                            if (index > 0) controller.readAnchoredAtSeconds.remove("msg-${index - 1}")
                        }
                    }
                val snapshot =
                    withContext(Dispatchers.IO) {
                        controller.captureMarkdownVisibilitySnapshot(mainDispatcher = recordingMainDispatcher)
                    }
                mutator.join()
                assertNotNull(snapshot)
                assertEquals("controller-main-test", capturedThread.get())
            } finally {
                mainExecutor.shutdownNow()
            }
        }

    private fun controllerAppState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = RuntimeEnvironment.getApplication(),
            draftStore = DraftStore(NoOpDraftPersistence),
            accountIdHexResolver = { ACCOUNT_ID },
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

    private fun directMessageController(appState: WhiteNoiseAppState): ConversationController =
        ConversationController(
            appState = appState,
            initialGroup =
                AppGroupRecordFfi(
                    groupIdHex = GROUP_ID,
                    protocolProfile = AppProtocolProfileFfi.LEGACY,
                    endpoint = "wss://relay.example",
                    profilePresent = true,
                    name = "",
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
                ),
            initialMemberSnapshot =
                GroupMemberSnapshot(
                    listOf(
                        AppGroupMemberRecordFfi(memberIdHex = ACCOUNT_ID, account = ACCOUNT_ID, local = true),
                        AppGroupMemberRecordFfi(memberIdHex = PEER_ID, account = null, local = false),
                    ),
                ),
        )

    private fun timelineRecord(
        id: String,
        plaintext: String,
        timelineAt: ULong,
    ) = TimelineMessageRecordFfi(
        agentItem = null,
        agentItemFirstEventMissing = false,
        clientToken = null,
        messageIdHex = id,
        sourceMessageIdHex = null,
        direction = "received",
        groupIdHex = GROUP_ID,
        sender = PEER_ID,
        plaintext = plaintext,
        contentTokens = MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0)),
        kind = 9uL,
        tags = emptyList(),
        timelineAt = timelineAt,
        receivedAt = timelineAt,
        replyToMessageIdHex = null,
        replyPreview = null,
        mediaJson = null,
        media = emptyList(),
        thread = null,
        poll = null,
        groupSystem = null,
        hasReports = false,
        edit = null,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        deletedByMessageIdHex = null,
        invalidationStatus = null,
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        sticker = null,
        importedFrom = null,
        recipientConfirmed = false,
        historyImportProvenance = null,
    )

    private fun assertNoTemporaryFiles() {
        val dir = File(temporary.root, MediaCacheDirs.TRANSCRIPT_SAVES)
        assertTrue(!dir.exists() || dir.listFiles().orEmpty().isEmpty())
    }

    private companion object {
        const val ACCOUNT_REF = "personal"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val PEER_ID = "02" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
    }
}
