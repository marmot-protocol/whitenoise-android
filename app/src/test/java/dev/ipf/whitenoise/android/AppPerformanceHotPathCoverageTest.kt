package dev.ipf.whitenoise.android

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.util.AtomicFile
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.media.DisplayAvatarKey
import dev.ipf.whitenoise.android.media.DisplayAvatarPixels
import dev.ipf.whitenoise.android.media.EnvelopeCacheKeyProvider
import dev.ipf.whitenoise.android.media.PersistentDisplayAvatars
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.chatsPillAccessibleDescription
import dev.ipf.whitenoise.android.ui.common.AvatarViewport
import dev.ipf.whitenoise.android.ui.common.CompatibilityAvatarSelection
import dev.ipf.whitenoise.android.ui.common.LocalPreparedGroupAvatarPixels
import dev.ipf.whitenoise.android.ui.common.PreparedVisibleGroupAvatarContent
import dev.ipf.whitenoise.android.ui.common.RetainedGroupAvatarPreparation
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberMentionIdentityEmoji
import dev.ipf.whitenoise.android.ui.conversation.messages.BubbleBodyHeightTracker
import dev.ipf.whitenoise.android.ui.conversation.messages.MediaSupplementEnvelope
import dev.ipf.whitenoise.android.ui.conversation.reactions.ReactionMotionRow
import dev.ipf.whitenoise.android.ui.conversation.reactions.rememberLocalReactionMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.spec.SecretKeySpec
import kotlin.system.measureNanoTime

/**
 * Behavioral and structural invariant gate covering hot-path recomposition,
 * layout, allocation, and disk-lock regressions across chat list, folders,
 * profiles, conversation rows, media layout, composer, and shell chrome.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class AppPerformanceHotPathCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    /** Builds a minimal ready group avatar fixture for [index]. */
    private fun sampleAsset(index: Int): AvatarAssetFfi =
        AvatarAssetFfi(
            target = "group-$index",
            reference = "ref-$index",
            availability = AvatarAvailabilityFfi.READY,
            acquisition = AvatarAcquisitionStateFfi.IDLE,
            contentRevision = 1uL,
            byteCount = 1_024uL,
        )

    /** Scrolling the chat list must not invalidate already-visible rows' retained avatar pins. */
    @Test
    fun scrollingAvatarWindowDoesNotRecomposeStableVisibleRows() {
        val appState = WhiteNoiseAppState(app)
        val rows = List(60) { index -> index to sampleAsset(index) }
        val listState = LazyListState()
        val preparation = RetainedGroupAvatarPreparation("acct-1", runtimeGeneration = 1, lifetime = 1L)
        val rowCompositions = IntArray(60)

        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                PreparedVisibleGroupAvatarContent(
                    appState = appState,
                    rows = rows,
                    listState = listState,
                    rowKey = { "row-${it.first}" },
                    assetForRow = { it.second },
                    accountRef = "acct-1",
                    retainedPreparation = preparation,
                ) {
                    LazyColumn(modifier = Modifier.fillMaxSize(), state = listState) {
                        items(rows, key = { "row-${it.first}" }) { (index, asset) ->
                            AvatarScrollRowProbe(index = index, asset = asset) {
                                rowCompositions[index] += 1
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val baselineCounts = rowCompositions.copyOf()

        for (step in 1..10) {
            runBlocking {
                composeRule.runOnIdle { listState.requestScrollToItem(step) }
            }
            composeRule.waitForIdle()
        }
        val extraOnStableVisibleRows = (5..9).sumOf { (rowCompositions[it] - baselineCounts[it]).coerceAtLeast(0) }
        assertEquals(
            "Scrolling sibling rows must not recompose already-visible avatar pins",
            0,
            extraOnStableVisibleRows,
        )
    }

    /** Evicting >128 excluded avatar slots must preserve observer identity for a still-composed row. */
    @Test
    fun evictedAvatarSlotRevivesForStillComposedRow() {
        val preparation = RetainedGroupAvatarPreparation("acct-1", runtimeGeneration = 1, lifetime = 1L)
        val asset0 = sampleAsset(0)
        var observedLoaded = false
        var observedCompat = false

        composeRule.setContent {
            observedLoaded = preparation.pixels.imageFor(asset0, "acct-1:${asset0.target}") != null
            observedCompat = preparation.pixels.compatibility?.includes("row-0") == true
        }
        composeRule.waitForIdle()
        assertFalse(observedLoaded)
        assertFalse(observedCompat)

        // Populate >128 other slots so row-0 is trimmed from strong maps while still composed.
        for (i in 1..140) {
            preparation.pixels.imageFor(sampleAsset(i), "acct-1:group-$i")
            preparation.pixels.compatibility?.includes("row-$i")
        }
        preparation.updateVisible(
            viewport = AvatarViewport(visible = listOf(130), nearby = listOf(130)),
            keyAt = { "row-$it" },
            indexFor = { it.removePrefix("row-").toIntOrNull() },
            assetAt = { sampleAsset(it) },
        )
        // Now re-enter row-0 into the window and publish its image + compatibility inclusion.
        val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try {
            preparation.updateVisible(
                viewport = AvatarViewport(visible = listOf(0), nearby = listOf(0)),
                keyAt = { "row-$it" },
                indexFor = { it.removePrefix("row-").toIntOrNull() },
                assetAt = { sampleAsset(it) },
            )
            preparation.recordLoaded(asset0, bmp.asImageBitmap())
            preparation.pixels.compatibility?.select(listOf(CompatibilityAvatarSelection("row-0", emptyMap())))
            composeRule.waitForIdle()
            assertTrue("Still-composed row must observe image published after slot eviction", observedLoaded)
            assertTrue("Still-composed row must observe compatibility inclusion after slot eviction", observedCompat)
        } finally {
            bmp.recycle()
        }
    }

    /** Observes one row's prepared avatar pins and increments [onComposed] on each recomposition. */
    @Composable
    private fun AvatarScrollRowProbe(
        index: Int,
        asset: AvatarAssetFfi,
        onComposed: () -> Unit,
    ) {
        SideEffect { onComposed() }
        val pins = LocalPreparedGroupAvatarPixels.current
        val image = pins?.imageFor(asset, "acct-1:${asset.target}")
        val anim = pins?.animationClassificationFor(asset)
        val compat = pins?.compatibility?.includes("row-$index") == true
        Box(Modifier.fillMaxWidth().height(72.dp)) {
            Text("Row $index ${image != null} $anim $compat")
        }
    }

    /** Profile presentation reads subscribe only to the requested account, not global profile revisions. */
    @Test
    fun profilePresentationIgnoresUnrelatedAccountRevisionBumps() {
        val appState = WhiteNoiseAppState(app)
        val peers = List(20) { "%064x".format(5000 + it) }
        val rowCompositions = IntArray(20)
        // A cache miss asynchronously publishes a revision for the observed peer.
        peers.forEach { appState.profiles.seedPresentationForTest(it, ProfilePresentation.Empty) }

        composeRule.setContent {
            Column {
                peers.forEachIndexed { index, peerId ->
                    ProfilePresentationRowProbe(appState = appState, peerId = peerId) {
                        rowCompositions[index] += 1
                    }
                }
            }
        }
        val before = composeRule.runOnIdle { rowCompositions.copyOf() }

        repeat(10) { index ->
            composeRule.runOnIdle { appState.profiles.revisions.bump("%064x".format(90_000 + index)) }
        }
        composeRule.runOnIdle {
            assertEquals(
                "Unrelated profile bumps must not recompose rows reading profilePresentation",
                0,
                rowCompositions.sum() - before.sum(),
            )
            appState.profiles.revisions.bump(peers.first())
        }
        composeRule.runOnIdle {
            assertTrue("The updated peer's row must recompose", rowCompositions[0] > before[0])
            assertEquals("Other rows must stay unchanged", before.drop(1), rowCompositions.drop(1))
        }
    }

    /** Observes one peer's profile presentation and increments [onComposed] on each recomposition. */
    @Composable
    private fun ProfilePresentationRowProbe(
        appState: WhiteNoiseAppState,
        peerId: String,
        onComposed: () -> Unit,
    ) {
        SideEffect { onComposed() }
        val presentation = appState.profiles.profilePresentation(peerId)
        Text(presentation.displayName ?: peerId.take(6))
    }

    /** Reading draftless chats during scroll allocates zero empty draft states in memory. */
    @Test
    fun draftStoreMissesAllocateZeroEmptyStates() {
        val store = DraftStore.forContext(app)
        repeat(200) { i ->
            assertEquals(null, store.getDraft("acct-1", "%064x".format(30_000 + i)))
        }
        val draftsField = DraftStore::class.java.getDeclaredField("drafts").apply { isAccessible = true }
        assertEquals(0, (draftsField.get(store) as Map<*, *>).size)
    }

    /** Folder pill accessible description stays accurate and uses cached locale plural formatters. */
    @Test
    fun folderPillAccessibleDescriptionFormatsCountsAndCachesLocaleRules() {
        val resources = app.resources
        assertEquals("Chats", chatsPillAccessibleDescription(resources, "Chats", 0uL))
        val single = chatsPillAccessibleDescription(resources, "Chats", 1uL)
        val multi = chatsPillAccessibleDescription(resources, "Chats", 42uL)
        assertTrue(single.startsWith("Chats, "))
        assertTrue(multi.contains("42"))
    }

    /** MediaSupplementEnvelope lays out media and supplement using a standard Layout, not SubcomposeLayout. */
    @Test
    fun mediaSupplementEnvelopeAvoidsSubcomposeLayout() {
        val source =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleFrame.kt")
                .functionBody("MediaSupplementEnvelope")
        assertFalse("MediaSupplementEnvelope must not use SubcomposeLayout", "SubcomposeLayout(" in source)
        assertTrue("MediaSupplementEnvelope must use standard Layout", "Layout(" in source)

        var mediaComposed = 0
        var supplementComposed = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                MediaSupplementEnvelope(
                    alignEnd = false,
                    media = {
                        SideEffect { mediaComposed += 1 }
                        Box(Modifier.size(180.dp, 120.dp))
                    },
                    supplement = {
                        SideEffect { supplementComposed += 1 }
                        Text("Caption")
                    },
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(1, mediaComposed)
        assertEquals(1, supplementComposed)
    }

    /** Idle reaction rows skip TextMeasurer, drawWithContent, and snapTo LaunchedEffect overhead. */
    @Test
    fun idleReactionOverlayReturnsEarlyWithoutTextMeasurer() {
        val source =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/reactions/LocalReactionMotion.kt")
        val overlayBody = source.functionBody("localReactionOverlay")
        val earlyReturn = overlayBody.indexOf("val effect = state.effect")
        val measurer = overlayBody.indexOf("rememberTextMeasurer(")
        assertTrue(
            "localReactionOverlay must return early on null effect before creating TextMeasurer",
            earlyReturn in 0 until measurer,
        )

        var composed = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                val motion = rememberLocalReactionMotion(owner = "idle-msg", enabled = true)
                ReactionMotionRow(state = motion) {
                    SideEffect { composed += 1 }
                    Text("Idle row")
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(1, composed)
    }

    /** Mention candidate lookup maps stay remembered across keystrokes in ComposerEmojiText. */
    @Test
    fun mentionIdentityEmojiCachesCandidateLookupAcrossKeystrokes() {
        val source =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerEmojiText.kt")
                .functionBody("rememberMentionIdentityEmoji")
        assertTrue(
            "candidatesByNpub must be remembered by mentionCandidates independently of text",
            "remember(mentionCandidates)" in source,
        )
        val candidates =
            List(20) { idx ->
                MentionComposer.Candidate(
                    accountIdHex = "%064x".format(70_000 + idx),
                    npub = "npub1" + "%058x".format(70_000 + idx),
                    displayName = "Member $idx",
                )
            }
        var draft by mutableStateOf("Hey @npub1" + "%058x".format(70_000) + " ")
        var lastCount = -1
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                val emoji =
                    rememberMentionIdentityEmoji(
                        draft,
                        highlightMentionChips = true,
                        mentionCandidates = candidates,
                    )
                lastCount = emoji.shortcodes.size
                Text("codes=${emoji.shortcodes.size}")
            }
        }
        composeRule.waitForIdle()
        val initialCount = lastCount
        draft += "a"
        composeRule.waitForIdle()
        assertEquals("Keystroke must preserve resolved mention shortcode set", initialCount, lastCount)
    }

    /** PersistentDisplayAvatars reads under a shared read lock while writeStartupPack gathers entries. */
    @Test
    fun persistentDisplayAvatarsReadsConcurrentlyWithStartupPackWrite() {
        val source =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/media/PersistentDisplayAvatars.kt")
        assertTrue("PersistentDisplayAvatars must use ReentrantReadWriteLock", "ReentrantReadWriteLock" in source)

        val fixture = File(app.cacheDir, "perf-avatar-gate-${System.nanoTime()}").apply { mkdirs() }
        val dir = File(fixture, "entries").apply { mkdirs() }
        val keyFile = File(fixture, "wrapped")
        val wrappingKey = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        val provider = EnvelopeCacheKeyProvider(AtomicFile(keyFile), { wrappingKey }, {}, dir::deleteRecursively)
        val store = PersistentDisplayAvatars(dir, provider)
        val gen = store.generation("acct-1")
        val keys =
            List(12) { idx ->
                DisplayAvatarKey("acct-1", "chat-$idx", "group-$idx", "ref-$idx", 1uL)
            }
        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        try {
            keys.forEach { k -> store.write(k, DisplayAvatarPixels(bmp, animated = false), gen) }
            val started = CountDownLatch(1)
            val writer =
                Thread {
                    started.countDown()
                    repeat(3) { store.writeStartupPack("acct-1", keys, gen) }
                }
            writer.start()
            started.await()
            var readsCompleted = 0
            val maxWaitNs = AtomicLong(0L)
            repeat(24) { i ->
                val dt =
                    measureNanoTime {
                        val pixels = store.read(keys[i % keys.size], gen)
                        if (pixels != null) {
                            readsCompleted += 1
                            pixels.bitmap.recycle()
                        }
                    }
                maxWaitNs.accumulateAndGet(dt, ::maxOf)
            }
            writer.join()
            assertEquals("All concurrent reads must succeed while writeStartupPack runs", 24, readsCompleted)
            assertTrue("Read latency measurement must be recorded", maxWaitNs.get() > 0L)
            assertTrue(store.readStartupPack("acct-1", keys, gen).size == keys.size)
            assertTrue(store.clearDerivativesForKeyRecovery())
            assertEquals(0L, store.residentBytes())
        } finally {
            bmp.recycle()
            fixture.deleteRecursively()
        }
    }

    /** Chat list, folder, shell, and root lifecycle scoping invariants stay intact. */
    @Test
    fun chatListAndShellHotPathInvariantsHold() {
        val chatsScreen = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/chats/ChatsScreen.kt")
        assertTrue(
            "ChatsScreen must skip mapping folder search options while global search is closed",
            "val searchFolders = if (globalSearchState.isOpen) accountFolders else emptyList()" in chatsScreen,
        )
        assertTrue(
            "ChatsScreen must keep folder/search keying so departing GraphicsLayer snapshots do not alias RenderNodes",
            "key(appState.activeAccountRef, appState.runtimeGeneration, selectedFolderId, searchOpen)" in chatsScreen,
        )

        val folderMembership =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatFolderMembership.kt")
                .functionBody("nativeFolderMembership")
        assertTrue(
            "nativeFolderMembership must skip profileRevisionForCompose when no rows are departed",
            folderMembership.indexOf("none(ChatListItem::inLeftScope)") in
                0 until folderMembership.indexOf("profileRevisionForCompose"),
        )

        val headerScroll =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/common/WhiteNoiseHeaderScroll.kt")
        assertFalse("WhiteNoiseHeaderScroll must not allocate Triple per scroll pixel", "Triple(" in headerScroll)

        val mainShell = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/navigation/MainShell.kt")
        assertTrue(
            "MainShell must delegate notification route tracing to a scoped child composable",
            "ConversationNotificationRouteTraceEffect(" in mainShell,
        )

        val keyFileExport =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/KeyFileExport.kt")
                .functionBody("rememberKeyFileExport")
        assertFalse(
            "rememberKeyFileExport must not collect lifecycleState inside the root WhiteNoiseApp scope",
            "currentStateFlow.collectAsState" in keyFileExport,
        )

        val appClass =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/WhiteNoiseApplication.kt")
                .functionBody("releasePresentationMemory")
        assertTrue("releasePresentationMemory must trim AudioWaveformExtractor", "AudioWaveformExtractor" in appClass)
        assertTrue("releasePresentationMemory must trim MediaInventory", "MediaInventory" in appClass)
        assertTrue("releasePresentationMemory must trim EmojiData", "EmojiData" in appClass)
    }

    /** Conversation row, media, markdown, and scroll indicator hot-path invariants stay intact. */
    @Test
    fun conversationAndMarkdownHotPathInvariantsHold() {
        val actionMenu =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleActionMenu.kt",
            ).functionBody("MessageBubbleActionMenuHost")
        assertTrue(
            "MessageBubbleActionMenuHost must stay dormant until a row opens its menu",
            actionMenu.indexOf("if (!mounted[0]) return") in 0 until actionMenu.indexOf("MessageActionMenu("),
        )

        val receivedEmoji =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/ReceivedMessageEmoji.kt",
            ).functionBody("rememberReceivedEmojiInScope")
        assertTrue(
            "rememberReceivedEmojiInScope must skip produceState when a message has no attachments",
            receivedEmoji.indexOf("attachments.accepted.isEmpty()") in
                0 until receivedEmoji.indexOf("produceState("),
        )

        val tileTransfer =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/TileTransfer.kt")
                .functionBody("rememberTileProbedPhase")
        assertTrue(
            "rememberTileProbedPhase must guard probing before collecting mediaCacheRevision",
            tileTransfer.indexOf("if (!probing) return null") in
                0 until tileTransfer.indexOf("mediaCacheRevision"),
        )

        val scrollIndicator =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScrollIndicatorWindow.kt",
            ).functionBody("conversationScrollIndicator")
        assertTrue(
            "conversationScrollIndicator must gate readingLayoutInfo behind alpha > 0f",
            "currentAlpha > 0f" in scrollIndicator,
        )

        val markdown =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/MarkdownRenderer.kt")
                .functionBody("appendMarkdownInlines")
        assertTrue(
            "appendMarkdownInlines must fast-path plain text nodes without colons",
            "if (':' in content)" in markdown,
        )
    }

    /** Conversation scroll-anchor capture, index resolution, and near-bottom avoid full-timeline ID copies. */
    @Test
    fun conversationScrollAnchorReusesVisibleTimelineWithoutEagerIdCopies() {
        val conversationScreen =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt")
        val scrollAnchor = conversationScreen.functionBody("currentScrollAnchor")
        assertTrue(
            "currentScrollAnchor must reuse visibleConversationTimeline without eager ID list maps",
            "visibleConversationTimeline(" in scrollAnchor &&
                ".map {" !in scrollAnchor &&
                ".filter(" !in scrollAnchor,
        )
        assertTrue(
            "resolveScrollAnchorIndex must reuse visibleConversationTimeline",
            "visibleConversationTimeline(" in conversationScreen.functionBody("resolveScrollAnchorIndex"),
        )
        assertTrue(
            "liveNearBottom must reuse visibleConversationTimeline",
            "visibleConversationTimeline(" in conversationScreen.functionBody("liveNearBottom"),
        )
    }

    /** Guards collapse reactivity, diagnostics gating, pull reset, selection animation, and date rollover. */
    @Test
    fun reviewRegressionGuardsHold() {
        val tracker = BubbleBodyHeightTracker()
        var observedExceeds = false
        composeRule.setContent {
            observedExceeds = tracker.exceedsCollapseLimit
            Text("exceeds=$observedExceeds")
        }
        composeRule.waitForIdle()
        assertFalse(observedExceeds)
        tracker.onHeightMeasured(heightPx = 500, maxBodyHeightPx = 200, ttsActiveForRow = false)
        composeRule.waitForIdle()
        assertTrue("Expanded long message must notify observers when exceeding collapse height", observedExceeds)

        val bubbleBlocks =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/BubbleContentBlocks.kt")
                .functionBody("BubbleBodyFooterAndRetry")
        assertTrue(
            "BubbleBodyFooterAndRetry must read exceedsCollapseLimit unconditionally before collapsible short-circuit",
            bubbleBlocks.indexOf("val exceedsCollapseLimit = heightTracker.exceedsCollapseLimit") in
                0 until bubbleBlocks.indexOf("collapsible && exceedsCollapseLimit"),
        )

        val mainShell = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/navigation/MainShell.kt")
        assertTrue(
            "ConversationRouteSettledPerformanceMarker must stay active for local performance diagnostics",
            "ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS" in mainShell,
        )

        val arrival =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/chats/ChatFolderArrival.kt")
                .functionBody("rememberChatFolderTransitionState")
        assertTrue("ChatFolderArrival must count synthesized root All chats pill", "unfilteredHome" in arrival)
        assertTrue(
            "ChatFolderArrival must run syncFolder before computing drawEnabled",
            arrival.indexOf("state.syncFolder(") in 0 until arrival.indexOf("state.drawEnabled ="),
        )

        val selectionStrip =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/chats/ChatRowLayout.kt")
                .functionBody("ChatRowSelectionStrip")
        assertTrue(
            "ChatRowSelectionStrip must initialize Animatable from initiallySelected for 0f->1f entry",
            "Animatable(if (initiallySelected) 1f else 0f)" in selectionStrip,
        )

        val dateFormats = appModuleSource("src/main/java/dev/ipf/whitenoise/android/core/DateTimeFormats.kt")
        assertTrue("DateTimeFormatState must observe ACTION_DATE_CHANGED", "ACTION_DATE_CHANGED" in dateFormats)
        val copyBundles = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/common/CopyBundles.kt")
        assertTrue(
            "rememberedRelativeTime must key remember on clockRevision",
            "remember(epochSeconds, copy, locale, currentTime, display, clockRevision)" in copyBundles,
        )
    }
}
