package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.localAssetFixture
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.removeMediaMemoryCacheEntry
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewer
import dev.ipf.whitenoise.android.ui.conversation.media.FullScreenMediaViewer
import dev.ipf.whitenoise.android.ui.conversation.media.rememberMediaViewerForwardActions
import dev.ipf.whitenoise.android.ui.conversation.messages.KEPT_MESSAGE_CARD_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.messageAction
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.medialibrary.buildVisibleSharedMediaTiles
import dev.ipf.whitenoise.android.ui.medialibrary.toConversationViewerPages
import dev.ipf.whitenoise.android.ui.medialibrary.toGalleryViewerPages
import dev.ipf.whitenoise.android.ui.share.applyLocalDirectChat
import dev.ipf.whitenoise.android.ui.share.completeRetainedChatList
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Media cache changes refresh selections, cards and viewer actions without invalidating the root. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationMediaCacheSelectionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var controller: ConversationController? = null

    /** Removes the counting tracer and releases the conversation's jobs. */
    @After
    @OptIn(InternalComposeTracingApi::class)
    fun releaseFixture() {
        Composer.setTracer(null)
        controller?.onCleared()
    }

    /** Downloads and evictions elsewhere in the app do not recompose the screen while nothing is selected. */
    @Test
    fun cacheChangesWhileReadingDoNotRecomposeTheScreen() {
        val conversation = mountScreen(ConversationSurfaceState())
        composeRule.mainClock.autoAdvance = false
        settleCompositions(SCREEN_SOURCE)
        val neutralTraceCounts = mutableMapOf<String, Int>()
        val cacheTraceCounts = mutableMapOf<String, Int>()
        val neutralRuns =
            countCompositions(SCREEN_SOURCE, neutralTraceCounts) {
                repeat(3) {
                    composeRule.runOnIdle { }
                    composeRule.mainClock.advanceTimeByFrame()
                    composeRule.waitForIdle()
                }
            }
        val screenRuns =
            countCompositions(SCREEN_SOURCE, cacheTraceCounts) {
                repeat(3) { index ->
                    composeRule.runOnIdle {
                        conversation.appState.cacheMediaPlaintext("other|chat|$index|0", byteArrayOf(index.toByte()))
                    }
                    composeRule.mainClock.advanceTimeByFrame()
                    composeRule.waitForIdle()
                }
            }
        val traceDetails = "neutral=$neutralTraceCounts; cache=$cacheTraceCounts"
        assertEquals("ConversationScreen.kt scopes re-ran without cache changes: $traceDetails", 0, neutralRuns)
        assertEquals("ConversationScreen.kt scopes re-ran for unrelated cache changes: $traceDetails", 0, screenRuns)
    }

    /** Cached bytes refresh the selected actions while leaving the transcript's row highlights idle. */
    @Test
    fun selectedMediaMessageBecomesForwardableWhenItsBytesAreCached() {
        val surface = ConversationSurfaceState()
        lateinit var conversation: ConversationController
        val mountCounts = mutableMapOf<String, Int>()
        countCompositions(SCREEN_SOURCE, mountCounts, ROW_SOURCE) { conversation = mountScreen(surface) }
        for (source in listOf(SCREEN_SOURCE, ROW_SOURCE)) {
            assertTrue("the tracer must see $source while mounting", mountCounts.keys.any { source in it })
        }
        selectMediaThroughItsActions()
        composeRule.waitUntil(5_000) {
            surface.selectedMessages[MEDIA_ID]?.action?.forwardBlockedReason ==
                ForwardBlockedReason.UnavailableAttachment
        }
        composeRule.mainClock.autoAdvance = false
        settleCompositions(SCREEN_SOURCE)
        settleCompositions(ROW_SOURCE)
        composeRule.mainClock.autoAdvance = true
        val updateCounts = mutableMapOf<String, Int>()
        val transcriptRuns =
            countCompositions(SCREEN_SOURCE, updateCounts, ROW_SOURCE) {
                composeRule.runOnIdle { cacheMediaBytes(conversation) }
                composeRule.waitUntil(5_000) { surface.selectedMessages[MEDIA_ID]?.action?.forwardPayload != null }
                composeRule.waitForIdle()
            }
        assertEquals("forward eligibility invalidated transcript scopes: $updateCounts", 0, transcriptRuns)
        assertNull(surface.selectedMessages[MEDIA_ID]?.action?.forwardBlockedReason)
    }

    /** A download that lands while nothing is selected still counts when the message is selected afterwards. */
    @Test
    fun selectingAfterABackgroundDownloadUsesTheCurrentCache() {
        val surface = ConversationSurfaceState()
        val conversation = mountScreen(surface)
        composeRule.runOnIdle { cacheMediaBytes(conversation) }
        composeRule.waitForIdle()
        selectMediaThroughItsActions()
        composeRule.waitUntil(5_000) { surface.selectedMessages[MEDIA_ID]?.action?.forwardPayload != null }
        assertNull(surface.selectedMessages[MEDIA_ID]?.action?.forwardBlockedReason)
    }

    /** The album menu and selection bar explain the same unavailable attachment as the viewer. */
    @Test
    fun menuAndSelectionExplainTheMissingAlbumFile() {
        val surface = ConversationSurfaceState()
        val conversation = mountScreen(surface, ALBUM)
        composeRule.runOnIdle { cacheMediaBytes(conversation) }
        composeRule.onNodeWithTag(messageBubbleRowTestTag(MEDIA_ID)).performTouchInput { longClick() }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val reason = context.getString(R.string.forward_blocked_unavailable)
        val forward = context.getString(R.string.forward)
        awaitMediaActions(forward, context.getString(R.string.more_message_actions))
        composeRule.messageAction(forward).performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithText(reason).assertIsDisplayed()
        composeRule.messageAction(context.getString(R.string.select)).performScrollTo().performClick()
        val selectionReason = context.getString(R.string.forward_blocked_selection, reason)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(selectionReason).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(selectionReason).assertIsDisplayed()
    }

    /** Exercise both production page projections and the picker that outlives the viewer. */
    @Test fun conversationViewerForwardsTheWholeAlbumAfterDownload() = verifyAlbumViewer(library = false)

    /** The shared media entry point forwards the same album once its missing file arrives. */
    @Test fun sharedMediaViewerForwardsTheWholeAlbumAfterDownload() = verifyAlbumViewer(library = true)

    /** Checks the explanation before download and the resulting picker payload after download. */
    private fun verifyAlbumViewer(library: Boolean) {
        val conversation = mountAlbumViewer(library)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val reason = context.getString(R.string.forward_blocked_unavailable)
        val forward = composeRule.onNodeWithTag(VIEWER_FORWARD)
        composeRule.onNodeWithText(reason).assertDoesNotExist()
        forward.assertIsDisplayed().assert(hasStateDescription(reason)).performClick()
        composeRule.onNodeWithText(reason).assertIsDisplayed()
        composeRule.onNodeWithTag("forward.title").assertDoesNotExist()
        composeRule.runOnIdle { cacheMediaBytes(conversation, 1) }
        awaitForwardEnabled()
        composeRule.onNodeWithText(reason).assertDoesNotExist()
        val firstPageActionId = forward.fetchSemanticsNode().id
        val first = context.getString(R.string.media_viewer_page_position, 1, 2)
        val second = context.getString(R.string.media_viewer_page_position, 2, 2)
        composeRule.onNode(hasStateDescription(first)).performTouchInput { swipeLeft() }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasStateDescription(second)).fetchSemanticsNodes().isNotEmpty()
        }
        // A page change must retire the previous accessibility action. Compose cannot click a detached node.
        assertNotEquals(firstPageActionId, forward.fetchSemanticsNode().id)
        composeRule.onNodeWithTag("forward.title").assertDoesNotExist()
        val beforeEviction = requireNotNull(forward.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        composeRule.runOnIdle {
            conversation.appState.removeMediaMemoryCacheEntry(cacheKey(conversation, 0))
            beforeEviction()
        }
        composeRule.waitUntil(5_000) {
            val blocked = hasTestTag(VIEWER_FORWARD) and hasStateDescription(reason)
            composeRule.onAllNodes(blocked).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(reason).assertDoesNotExist()
        composeRule.onNodeWithTag("forward.title").assertDoesNotExist()
        composeRule.runOnIdle { cacheMediaBytes(conversation) }
        awaitForwardEnabled()
        forward.assertIsEnabled().performClick()
        composeRule.onNodeWithTag("forward.title").assertIsDisplayed()
        val attachments = context.resources.getQuantityString(R.plurals.forward_attachment_count, 2, 2)
        composeRule.onNodeWithText(attachments, substring = true).assertIsDisplayed()
        composeRule.runOnIdle { conversation.appState.removeMediaMemoryCacheEntry(cacheKey(conversation, 0)) }
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag("forward.title").fetchSemanticsNodes().isEmpty() }
    }

    /** A callback captured while enabled cannot open another account's picker. */
    @Test
    fun changedAccountRetiresViewerForward() {
        val conversation = mountAlbumViewer(library = true)
        composeRule.runOnIdle { cacheMediaBytes(conversation, 1) }
        awaitForwardEnabled()
        val forward = composeRule.onNodeWithTag(VIEWER_FORWARD)
        val click = requireNotNull(forward.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        composeRule.runOnIdle {
            conversation.appState.switchMediaSessionForTest("another-account")
            click()
        }
        composeRule.onNodeWithTag("forward.title").assertDoesNotExist()
        forward.assertDoesNotExist()
    }

    /**
     * A transient native probe failure after cache eviction transitions an enabled viewer forward
     * confirm button to disabled while keeping the open picker mounted, then recovers automatically
     * once native availability succeeds again without any cache revision bump.
     */
    @Test
    fun transientNativeProbeErrorKeepsViewerForwardPickerMounted() {
        val probeAttempts = AtomicInteger(0)
        val shouldFail = AtomicBoolean(true)
        val conversation =
            mountAlbumViewer(library = false, freshnessIntervalMs = 50L) { targets ->
                probeAttempts.incrementAndGet()
                if (shouldFail.get()) throw IOException("transient storage busy")
                targets.map { localAssetFixture("recovered-${it.attachmentIndex}", 256uL) }
            }
        val accountRef = requireNotNull(conversation.boundAccountRef)
        conversation.appState.liveSubscriptionOverrides.chatList = completeRetainedChatList()
        conversation.appState.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(revision = 0uL, users = emptyList()),
            accountRef,
        )
        val chats = ChatsController(conversation.appState, accountRef) { _, _ -> emptyList() }
        chats.applyLocalDirectChat("dest-group", ConversationTimelineTestIds.ACCOUNT_ID, "22".repeat(32))
        conversation.appState.attachChatsController(chats)
        conversation.appState.accountListLoaded = true
        try {
            composeRule.runOnIdle { cacheMediaBytes(conversation, 1) }
            awaitForwardEnabled()
            composeRule.onNodeWithTag(VIEWER_FORWARD).assertIsEnabled().performClick()
            composeRule.onNodeWithTag("forward.title").assertIsDisplayed()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag("chat.row.dest-group").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("chat.row.dest-group").performClick()
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()

            val attemptsBeforeEviction = probeAttempts.get()
            composeRule.runOnIdle { conversation.appState.removeMediaMemoryCacheEntry(cacheKey(conversation, 0)) }
            composeRule.waitUntil(5_000) { probeAttempts.get() >= attemptsBeforeEviction + 3 }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("forward.title").assertIsDisplayed()
            composeRule.onNodeWithTag("forward.confirm").assertIsNotEnabled()

            val revisionBeforeRecovery = conversation.appState.mediaCacheRevision.value
            shouldFail.set(false)
            composeRule.waitUntil(5_000) {
                runCatching {
                    composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
                    true
                }.getOrDefault(false)
            }
            assertEquals(revisionBeforeRecovery, conversation.appState.mediaCacheRevision.value)
        } finally {
            conversation.appState.attachChatsController(null)
            chats.onCleared()
        }
    }

    /** Waits for the viewer to observe the new cache entry and enable Forward. */
    private fun awaitForwardEnabled() {
        composeRule.waitUntil(5_000) {
            val ready = isEnabled() and SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
            composeRule.onAllNodes(hasTestTag(VIEWER_FORWARD) and ready).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Hold image decoding apart from cache admission so only explicit downloads change eligibility. */
    private fun mountAlbumViewer(
        library: Boolean,
        freshnessIntervalMs: Long = 60_000L,
        nativeLocalAssets: (List<AttachmentLocalTargetFfi>) -> List<AttachmentLocalAssetFfi> = { targets ->
            targets.map { localAssetFixture(null, 0uL) }
        },
    ): ConversationController {
        val conversation = testChat(ALBUM, nativeLocalAssets)
        composeRule.runOnIdle { cacheMediaBytes(conversation) }
        val tiles =
            buildVisibleSharedMediaTiles(
                conversation.timeline,
                conversation.boundAccountIdHex,
                emptySet(),
                emptySet(),
                100uL,
            ).visuals
        val pages = if (library) tiles.toGalleryViewerPages() else tiles.toConversationViewerPages()
        var open by mutableStateOf(true)
        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides freshnessIntervalMs) {
                WhiteNoiseTheme {
                    val actions = rememberMediaViewerForwardActions(conversation, conversation.appState)
                    if (open && library) {
                        FullScreenMediaViewer(
                            controller = conversation,
                            appState = conversation.appState,
                            pages = pages,
                            startIndex = 0,
                            onDismiss = { open = false },
                            forwardActions = actions,
                            imageBytes = { kotlinx.coroutines.awaitCancellation() },
                        )
                    } else if (open) {
                        ConversationMediaViewer(
                            controller = conversation,
                            appState = conversation.appState,
                            conversationVisualPages = pages,
                            messageIdHex = MEDIA_ID,
                            attachments = ALBUM.withIndex().toList(),
                            tappedAttachmentIndex = 0,
                            sender = pages.first().sender,
                            recordedAt = pages.first().recordedAt,
                            mine = false,
                            onDismiss = { open = false },
                            forwardActions = actions,
                            imageBytes = { kotlinx.coroutines.awaitCancellation() },
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        return conversation
    }

    /** Long-presses the media message and chooses Select, as a reader starts a batch selection. */
    private fun selectMediaThroughItsActions() {
        composeRule.onNodeWithTag(messageBubbleRowTestTag(MEDIA_ID)).performTouchInput { longClick() }
        val select = ApplicationProvider.getApplicationContext<Context>().getString(R.string.select)
        val more = ApplicationProvider.getApplicationContext<Context>().getString(R.string.more_message_actions)
        awaitMediaActions(select, more)
        composeRule
            .messageAction(select)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()
    }

    /** A kept media card still observes cache changes, so its attachment state refreshes while it is shown. */
    @Test
    fun keptMediaCardStillObservesCacheChanges() {
        val conversation = mountScreen(ConversationSurfaceState())
        composeRule.onNodeWithTag(messageBubbleRowTestTag(MEDIA_ID)).performTouchInput { longClick() }
        val keep = ApplicationProvider.getApplicationContext<Context>().getString(R.string.floating_keep)
        val more = ApplicationProvider.getApplicationContext<Context>().getString(R.string.more_message_actions)
        awaitMediaActions(more)
        composeRule.messageAction(keep).performScrollTo().performClick()
        // Keep runs after the overlay finishes returning the message to the transcript.
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(KEPT_MESSAGE_CARD_TAG).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.mainClock.autoAdvance = false
        settleCompositions(KEPT_ATTACHMENT_SOURCE)
        val keptRuns =
            countCompositions(KEPT_ATTACHMENT_SOURCE) {
                composeRule.runOnIdle {
                    cacheMediaBytes(conversation)
                    Snapshot.sendApplyNotifications()
                }
                composeRule.mainClock.advanceTimeByFrame()
                composeRule.waitForIdle()
            }
        assertTrue("the kept card's attachment did not re-run for its own download", keptRuns > 0)
    }

    /** Draws the natural media and, if the capture succeeds, its compact preview before using the menu. */
    private fun awaitMediaActions(vararg labels: String) {
        val row = composeRule.onNodeWithTag(messageBubbleRowTestTag(MEDIA_ID))
        composeRule.waitUntil(5_000) {
            row.captureToImage()
            labels.any { label ->
                composeRule
                    .onAllNodesWithText(label)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
        }
    }

    /** Identifies one album item in the active conversation’s media cache. */
    private fun cacheKey(
        conversation: ConversationController,
        index: Int,
    ) = mediaCacheKey(requireNotNull(conversation.boundAccountRef), conversation.group.groupIdHex, MEDIA_ID, index)

    /** Makes one attachment available without starting a network download. */
    private fun cacheMediaBytes(
        conversation: ConversationController,
        index: Int = 0,
    ) {
        assertTrue(conversation.appState.cacheMediaPlaintext(cacheKey(conversation, index), byteArrayOf(1, 2, 3)))
    }

    /** Starts a conversation over two text messages around one locator-less media message. */
    private fun testChat(
        refs: List<MediaAttachmentReferenceFfi> = listOf(LOCATORLESS_PHOTO),
        nativeLocalAssets: (List<AttachmentLocalTargetFfi>) -> List<AttachmentLocalAssetFfi> = { targets ->
            targets.map { localAssetFixture(null, 0uL) }
        },
    ): ConversationController {
        val group = conversationTimelineTestGroup()
        val records =
            listOf(
                timelineRecord("a1".repeat(32), 1uL, "First message"),
                timelineRecord(MEDIA_ID, 2uL, plaintext = "").copy(
                    media = MessageAttachments.acceptedOutcomes(refs),
                    sourceEpoch = LOCATORLESS_PHOTO.sourceEpoch,
                ),
                timelineRecord("a3".repeat(32), 3uL, "Last message"),
            )
        val subscription = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        val boundary =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                when (method.name.substringBefore('-')) {
                    "displayName" -> "Fixture"
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "attachmentLocalAssets" -> {
                        @Suppress("UNCHECKED_CAST")
                        nativeLocalAssets(args[2] as List<AttachmentLocalTargetFfi>)
                    }
                    else -> error("Unexpected native call: ${method.name}")
                }
            } as MarmotInterface
        val appState =
            conversationTimelineTestAppState(
                scripted.subscriptions,
                marmotRuntime = AppMarmotRuntime("media-cache-selection-test", boundary),
            )
        val conversation =
            ConversationController(
                appState = appState,
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        controller = conversation
        awaitConversationCondition { conversation.timeline.size == records.size }
        return conversation
    }

    /** Mounts the production conversation route with a test-owned surface state. */
    private fun mountScreen(
        surface: ConversationSurfaceState,
        photos: List<MediaAttachmentReferenceFfi> = listOf(LOCATORLESS_PHOTO),
    ): ConversationController {
        val conversation = testChat(photos)
        val group = conversationTimelineTestGroup()
        val members = conversationTimelineMemberSnapshot()
        val latest = conversation.timeline.last().record
        val projection =
            dev.ipf.whitenoise.android.state.chatRow(group.groupIdHex).copy(
                groupName = group.name,
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = latest.messageIdHex,
                lastReadTimelineAt = latest.recordedAt,
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                ConversationScreen(
                    appState = conversation.appState,
                    chat =
                        ChatListItem(
                            group,
                            null,
                            null,
                            1,
                            memberSnapshot = members,
                            projection = projection,
                        ),
                    controller = conversation,
                    onBack = {},
                    surfaceState = surface,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodesWithTag("performance.conversation_transcript_visible")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        return conversation
    }

    /**
     * Advances until [QUIET_FRAMES] frames in a row recompose nothing in [source]. Mount starts loads off the main
     * thread that can land after `waitForIdle`; the short real pause lets them land before counting starts (#3886).
     */
    private fun settleCompositions(source: String) {
        var quiet = 0
        repeat(MAX_SETTLE_FRAMES) {
            Thread.sleep(SETTLE_PAUSE_MS)
            val runs =
                countCompositions(source) {
                    composeRule.runOnIdle { }
                    composeRule.mainClock.advanceTimeByFrame()
                    composeRule.waitForIdle()
                }
            quiet = if (runs == 0) quiet + 1 else 0
            if (quiet == QUIET_FRAMES) return
        }
        fail("$source never stopped recomposing after the screen was mounted")
    }

    /** Counts runs of composable bodies and lambdas whose source location contains [source] during [block]. */
    @OptIn(InternalComposeTracingApi::class)
    private fun countCompositions(
        source: String,
        traceCounts: MutableMap<String, Int>? = null,
        alsoSource: String? = null,
        block: () -> Unit,
    ): Int {
        var runs = 0
        Composer.setTracer(
            object : CompositionTracer {
                /** Traces every body while installed. */
                override fun isTraceInProgress() = true

                /** Counts a body declared in the requested source file. */
                override fun traceEventStart(
                    key: Int,
                    dirty1: Int,
                    dirty2: Int,
                    info: String,
                ) {
                    if (source in info || alsoSource?.let { it in info } == true) {
                        runs++
                        traceCounts?.let { it[info] = it.getOrDefault(info, 0) + 1 }
                    }
                }

                /** Body ends need no bookkeeping for a count. */
                override fun traceEventEnd() = Unit
            },
        )
        try {
            block()
        } finally {
            Composer.setTracer(null)
        }
        return runs
    }

    private companion object {
        const val SCREEN_SOURCE = "(ConversationScreen.kt:"
        const val ROW_SOURCE = "(ConversationTimelineItem.kt:"
        const val QUIET_FRAMES = 4
        const val MAX_SETTLE_FRAMES = 80
        const val SETTLE_PAUSE_MS = 25L
        const val KEPT_ATTACHMENT_SOURCE = "(KeptAttachmentPresentations.kt:"
        val MEDIA_ID = "a2".repeat(32)
        const val VIEWER_FORWARD = "conversation.media.viewer.forward"

        /** A received photo with no remote locator, so only cached plaintext makes it forwardable. */
        val LOCATORLESS_PHOTO =
            MediaAttachmentReferenceFfi(
                locators = emptyList(),
                ciphertextSha256 = "e1".repeat(32),
                plaintextSha256 = "e2".repeat(32),
                nonceHex = "e3".repeat(12),
                fileName = "photo.png",
                mediaType = "image/png",
                version = EncryptedMediaVersionFfi.V1,
                sourceEpoch = 1uL,
                dim = null,
                thumbhash = null,
            )

        val ALBUM =
            listOf(
                LOCATORLESS_PHOTO,
                LOCATORLESS_PHOTO.copy(
                    fileName = "second.png",
                    ciphertextSha256 = "f1".repeat(32),
                    plaintextSha256 = "f2".repeat(32),
                ),
            )
    }
}
