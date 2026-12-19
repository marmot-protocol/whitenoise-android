package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineSelectionIndex
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerForwardActions
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerPage
import dev.ipf.whitenoise.android.ui.conversation.media.rememberMediaViewerForwardActions
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.spec.SecretKeySpec

/** Verifies locator-less forward eligibility probes MarmotKit retention without downloads or returning bytes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardLocalAttachmentAvailabilityCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()

    /** Releases any started controller subscriptions and background jobs after each test. */
    @After
    fun tearDown() {
        controllers.forEach(ConversationController::onCleared)
        controllers.clear()
    }

    /** Host cache hits resolve immediately without touching MarmotKit. */
    @Test
    fun hostCacheHitSkipsNativeAssetProbe() =
        runBlocking {
            val probeCalls = CopyOnWriteArrayList<List<AttachmentLocalTargetFfi>>()
            val conversation =
                createController { targets ->
                    probeCalls += targets
                    targets.map { localAssetFixture("native-ref", 128uL) }
                }
            val key =
                mediaCacheKey(
                    requireNotNull(conversation.boundAccountRef),
                    conversation.group.groupIdHex,
                    MEDIA_ID,
                    0,
                )
            conversation.appState.cacheMediaPlaintext(key, byteArrayOf(1, 2, 3))
            val result = conversation.resolveLocalForwardAttachmentIndices(MEDIA_ID, listOf(0))
            assertEquals(setOf(0), result)
            assertTrue("host hits must not query MarmotKit", probeCalls.isEmpty())
        }

    /** Dropping host in-memory bytes still resolves verified native-retained copies without acquisition. */
    @Test
    fun trimmedHostMemoryStillResolvesVerifiedNativeAssetWithoutAcquisition() =
        runBlocking {
            val allMethods = CopyOnWriteArrayList<String>()
            val probeCalls = CopyOnWriteArrayList<List<AttachmentLocalTargetFfi>>()
            val conversation =
                createController(allMethods = allMethods) { targets ->
                    probeCalls += targets
                    targets.map { target ->
                        if (target.attachmentIndex == 0u) {
                            localAssetFixture("native-ref-0", 256uL)
                        } else {
                            localAssetFixture("native-ref-1", 256uL, verification = null)
                        }
                    }
                }
            val result = conversation.resolveLocalForwardAttachmentIndices(MEDIA_ID, listOf(0, 1))
            assertEquals("only verified retained assets are eligible", setOf(0), result)
            assertEquals(1, probeCalls.size)
            assertEquals(2, probeCalls.single().size)
            assertTrue(
                "probe must never trigger network download or payload reads: $allMethods",
                allMethods.none { it in setOf("downloadMedia", "readAttachmentAsset", "requestAttachmentTransfer") },
            )
        }

    /** Batched probes respect the 64-target native FFI cap across large selections. */
    @Test
    fun batchedProbesChunkAtNativeTargetLimit() =
        runBlocking {
            val chunkSizes = CopyOnWriteArrayList<Int>()
            val conversation =
                createController { targets ->
                    chunkSizes += targets.size
                    targets.map { localAssetFixture("ref-${it.attachmentIndex}", 64uL) }
                }
            val slots = (0 until 70).map { ForwardLocalAttachmentSlot(MEDIA_ID, it) }
            val result = conversation.resolveLocalForwardAttachmentSlots(slots)
            assertEquals(70, result.size)
            assertEquals(listOf(NATIVE_ATTACHMENT_TARGET_LIMIT, 6), chunkSizes.toList())
        }

    /** Native errors, mismatched cardinality, account switches and runtime replacements fail closed. */
    @Test
    fun nativeErrorsCardinalityMismatchAndOwnerChangesFailClosed() =
        runBlocking {
            val failing = createController { error("native unavailable") }
            assertEquals(emptySet<Int>(), failing.resolveLocalForwardAttachmentIndices(MEDIA_ID, listOf(0)))

            val mismatched =
                createController { _ ->
                    // Return fewer assets than targets requested.
                    listOf(localAssetFixture("short-ref", 64uL))
                }
            assertEquals(emptySet<Int>(), mismatched.resolveLocalForwardAttachmentIndices(MEDIA_ID, listOf(0, 1)))

            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val switching =
                createController { targets ->
                    started.complete(Unit)
                    withTimeout(5_000) { gate.await() }
                    targets.map { localAssetFixture("late-ref", 64uL) }
                }
            val pending = async { switching.resolveLocalForwardAttachmentIndices(MEDIA_ID, listOf(0)) }
            try {
                withTimeout(5_000) { started.await() }
                switching.appState.switchMediaSessionForTest("other-account")
            } finally {
                gate.complete(Unit)
            }
            assertEquals(emptySet<Int>(), pending.await())

            val genGate = CompletableDeferred<Unit>()
            val genStarted = CompletableDeferred<Unit>()
            val replaced =
                createController { targets ->
                    genStarted.complete(Unit)
                    withTimeout(5_000) { genGate.await() }
                    targets.map { localAssetFixture("gen-ref", 64uL) }
                }
            val pendingGen = async { replaced.resolveLocalForwardAttachmentIndices(MEDIA_ID, listOf(0)) }
            try {
                withTimeout(5_000) { genStarted.await() }
                bumpRuntimeGeneration(replaced.appState)
            } finally {
                genGate.complete(Unit)
            }
            assertEquals(emptySet<Int>(), pendingGen.await())

            val cancelled = createController { throw CancellationException("cancelled") }
            val caught =
                runCatching { cancelled.resolveLocalForwardAttachmentIndices(MEDIA_ID, listOf(0)) }.exceptionOrNull()
            assertTrue("CancellationException must not be swallowed", caught is CancellationException)
        }

    /** Edited messages resolve MarmotKit retained copies through their underlying source message id. */
    @Test
    fun distinctSourceMessageIdIsForwardedToNativeProbe() =
        runBlocking {
            val probedTargets = CopyOnWriteArrayList<AttachmentLocalTargetFfi>()
            val conversation =
                createController(sourceMessageIdHex = SOURCE_MEDIA_ID) { targets ->
                    probedTargets += targets
                    targets.map { localAssetFixture("source-ref", 64uL) }
                }
            val result = conversation.resolveLocalForwardAttachmentIndices(MEDIA_ID, listOf(0))
            assertEquals(setOf(0), result)
            assertEquals(MEDIA_ID, probedTargets.single().messageIdHex)
            assertEquals(SOURCE_MEDIA_ID, probedTargets.single().sourceMessageIdHex)
        }

    /** Holds references to the three mounted production forward surfaces under test. */
    private class MountedForwardSurfaces(
        val selectedMessages: androidx.compose.runtime.snapshots.SnapshotStateMap<String, BatchMessageSelection>,
        val viewerPage: MediaViewerPage,
        val viewerEligibility: MutableState<ForwardEligibility?> = mutableStateOf(null),
        val pendingRemovedIds: MutableState<Set<String>> = mutableStateOf(emptySet()),
        var bubbleAvailability: MessageBubbleForwardAvailability? = null,
        var viewerActions: MediaViewerForwardActions? = null,
    )

    /** Mounts bubble forward availability, viewer actions, and batch selection observer over [conversation]. */
    private fun mountForwardSurfaces(conversation: ConversationController): MountedForwardSurfaces {
        val mediaItem = conversation.timeline.single { it.record.messageIdHex == MEDIA_ID }
        val attachments = MessageAttachmentSet(conversation.attachmentsFor(mediaItem), emptyList())
        val mounted =
            MountedForwardSurfaces(
                selectedMessages = mutableStateMapOf(),
                viewerPage =
                    MediaViewerPage(
                        messageIdHex = MEDIA_ID,
                        attachmentIndex = 0,
                        reference = LOCATORLESS_PHOTO,
                        mine = false,
                        sender = mediaItem.record.sender,
                        recordedAt = mediaItem.record.recordedAt,
                        groupIdHex = conversation.group.groupIdHex,
                    ),
            )
        composeRule.setContent {
            mounted.bubbleAvailability =
                rememberMessageBubbleForwardAvailability(
                    item = mediaItem,
                    editState = null,
                    deleted = false,
                    invalidated = false,
                    persistedFailure = false,
                    attachments = attachments,
                    controller = conversation,
                    appState = conversation.appState,
                )
            val actions = rememberMediaViewerForwardActions(conversation, conversation.appState)
            mounted.viewerActions = actions
            mounted.viewerEligibility.value = actions.eligibility(mounted.viewerPage)
            val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
            val selectable =
                projectSelectableMessages(conversation.timeline, conversation, eligibilityNowSeconds = 10uL)
            val index = ConversationTimelineSelectionIndex(conversation.timeline, lazyOf(selectable))
            val removed = mounted.pendingRemovedIds.value
            LaunchedEffect(conversation, removed) {
                observeBatchSelectionCache(
                    controller = conversation,
                    selectedMessages = mounted.selectedMessages,
                    timeline = index,
                    pendingTimelineRemovedMessageIds = removed,
                    eligibilityNowSeconds = 10uL,
                    mediaCacheRevisionState = revisionState,
                )
            }
        }
        return mounted
    }

    /** Bubble menu, swipe payload resolver, viewer actions, and batch selection stay forwardable via native probe. */
    @Test
    fun allThreeForwardSurfacesStayEligibleAfterHostMemoryTrimAndRevokeWhenNativeDrops() {
        val nativeRetained = AtomicReference(true)
        val conversation =
            createController { targets ->
                targets.map {
                    if (nativeRetained.get()) {
                        localAssetFixture("retained-${it.attachmentIndex}", 512uL)
                    } else {
                        localAssetFixture(null, 0uL)
                    }
                }
            }
        val mounted = mountForwardSurfaces(conversation)
        val key =
            mediaCacheKey(
                requireNotNull(conversation.boundAccountRef),
                conversation.group.groupIdHex,
                MEDIA_ID,
                0,
            )
        composeRule.runOnIdle {
            conversation.appState.cacheMediaPlaintext(key, byteArrayOf(7, 8, 9))
            conversation.appState.removeMediaMemoryCacheEntry(key)
            mounted.selectedMessages[MEDIA_ID] =
                requireNotNull(projectSelectableMessages(conversation.timeline, conversation, 10uL)[MEDIA_ID])
        }
        composeRule.waitUntil(5_000) {
            mounted.bubbleAvailability?.eligibility?.value is ForwardEligibility.Eligible &&
                mounted.bubbleAvailability?.resolvePayload?.invoke() != null &&
                mounted.viewerEligibility.value is ForwardEligibility.Eligible &&
                mounted.selectedMessages[MEDIA_ID]?.action?.forwardPayload != null
        }
        assertNotNull(mounted.bubbleAvailability?.resolvePayload?.invoke())

        // Synchronous eviction before recomposition must fail closed on a captured viewer forward callback.
        composeRule.runOnIdle {
            nativeRetained.set(false)
            conversation.appState.removeMediaMemoryCacheEntry(key)
            assertFalse(
                "captured viewer forward callback must fail closed synchronously after cache revision bump",
                mounted.viewerActions?.forward?.invoke(mounted.viewerPage) == true,
            )
        }
        val blocked = ForwardEligibility.Blocked(ForwardBlockedReason.UnavailableAttachment)
        composeRule.waitUntil(5_000) {
            mounted.bubbleAvailability?.eligibility?.value == blocked &&
                mounted.bubbleAvailability?.resolvePayload?.invoke() == null &&
                mounted.viewerEligibility.value == blocked &&
                mounted.selectedMessages[MEDIA_ID]?.action?.forwardBlockedReason ==
                ForwardBlockedReason.UnavailableAttachment
        }
        assertNull(mounted.bubbleAvailability?.resolvePayload?.invoke())
    }

    /** Unrelated cache bumps must not drop bubble eligibility while a same-owner native re-probe is in flight. */
    @Test
    fun bubbleEligibilityStaysStableDuringSameOwnerNativeReprobe() {
        val gate = AtomicReference<CompletableDeferred<Unit>?>(null)
        val started = AtomicReference<CompletableDeferred<Unit>?>(null)
        val conversation =
            createController { targets ->
                started.get()?.complete(Unit)
                gate.get()?.let { withTimeout(5_000) { it.await() } }
                targets.map { localAssetFixture("retained-${it.attachmentIndex}", 512uL) }
            }
        val mounted = mountForwardSurfaces(conversation)
        composeRule.waitUntil(5_000) {
            mounted.bubbleAvailability?.eligibility?.value is ForwardEligibility.Eligible
        }
        val pauseBubble = CompletableDeferred<Unit>()
        val bubbleStarted = CompletableDeferred<Unit>()
        gate.set(pauseBubble)
        started.set(bubbleStarted)
        composeRule.runOnIdle {
            conversation.appState.cacheMediaPlaintext("unrelated-key", byteArrayOf(1))
        }
        composeRule.waitUntil(5_000) { bubbleStarted.isCompleted }
        composeRule.runOnIdle {
            assertTrue(
                "bubble eligibility must not drop to Blocked while same-owner native re-probe is pending",
                mounted.bubbleAvailability?.eligibility?.value is ForwardEligibility.Eligible,
            )
        }
        gate.set(null)
        started.set(null)
        pauseBubble.complete(Unit)
        composeRule.waitForIdle()
    }

    /** Batch selection probes once per update, never resurrects deselection, and removes deleted rows synchronously. */
    @Test
    fun batchSelectionAvoidsDoubleProbeDeselectionResurrectionAndDelayedRemoval() {
        val callCount = AtomicInteger(0)
        val gate = AtomicReference<CompletableDeferred<Unit>?>(null)
        val started = AtomicReference<CompletableDeferred<Unit>?>(null)
        val conversation =
            createController { targets ->
                callCount.incrementAndGet()
                started.get()?.complete(Unit)
                gate.get()?.let { withTimeout(5_000) { it.await() } }
                targets.map { localAssetFixture("retained-${it.attachmentIndex}", 512uL) }
            }
        val mounted = mountForwardSurfaces(conversation)
        composeRule.waitUntil(5_000) {
            mounted.bubbleAvailability?.eligibility?.value is ForwardEligibility.Eligible &&
                mounted.viewerEligibility.value is ForwardEligibility.Eligible
        }
        composeRule.waitForIdle()
        val callsBeforeSelect = callCount.get()
        composeRule.runOnIdle {
            mounted.selectedMessages[MEDIA_ID] =
                requireNotNull(projectSelectableMessages(conversation.timeline, conversation, 10uL)[MEDIA_ID])
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { mounted.selectedMessages[MEDIA_ID]?.action?.forwardPayload != null }
        composeRule.waitForIdle()
        assertEquals("batch update must not trigger a second probe", callsBeforeSelect + 1, callCount.get())

        val pauseDeselect = CompletableDeferred<Unit>()
        val deselectStarted = CompletableDeferred<Unit>()
        gate.set(pauseDeselect)
        started.set(deselectStarted)
        composeRule.runOnIdle { conversation.appState.cacheMediaPlaintext("another-unrelated-key", byteArrayOf(1)) }
        composeRule.waitUntil(5_000) { deselectStarted.isCompleted }
        composeRule.runOnIdle {
            mounted.selectedMessages.remove(MEDIA_ID)
            Snapshot.sendApplyNotifications()
        }
        gate.set(null)
        started.set(null)
        pauseDeselect.complete(Unit)
        composeRule.waitForIdle()
        assertNull("deselected message must never be resurrected by a late probe", mounted.selectedMessages[MEDIA_ID])

        val pauseRemove = CompletableDeferred<Unit>()
        gate.set(pauseRemove)
        composeRule.runOnIdle {
            mounted.selectedMessages[MEDIA_ID] =
                requireNotNull(projectSelectableMessages(conversation.timeline, conversation, 10uL)[MEDIA_ID])
            mounted.pendingRemovedIds.value = setOf(MEDIA_ID)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { mounted.selectedMessages[MEDIA_ID] == null }
        gate.set(null)
        pauseRemove.complete(Unit)
    }

    /** Creates a conversation controller backed by a clean disk cache and a proxy MarmotInterface. */
    private fun createController(
        allMethods: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        sourceMessageIdHex: String? = null,
        onLocalAssets: suspend (List<AttachmentLocalTargetFfi>) -> List<AttachmentLocalAssetFfi>,
    ): ConversationController {
        val group = conversationTimelineTestGroup()
        val base = timelineRecord(MEDIA_ID, 2uL, plaintext = "")
        val mediaRecord =
            base.copy(
                media = MessageAttachments.acceptedOutcomes(listOf(LOCATORLESS_PHOTO)),
                sourceEpoch = LOCATORLESS_PHOTO.sourceEpoch,
                sourceMessageIdHex = sourceMessageIdHex ?: base.sourceMessageIdHex,
            )
        val subscription = ScriptedConversationTimelineSubscription(timelinePage(mediaRecord))
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        val appState = conversationTimelineTestAppState(scripted.subscriptions)
        val disk =
            DiskByteCache(
                Files.createTempDirectory("forward-local-probe").toFile(),
                maxBytes = 1024 * 1024,
                keyProvider = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { 9 }, "AES") },
            )
        WhiteNoiseAppState::class.java
            .getDeclaredField("diskMediaCache")
            .apply { isAccessible = true }
            .set(appState, disk)
        val boundary =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                val name = method.name.substringBefore('-')
                allMethods += name
                when (name) {
                    "displayName" -> "Fixture"
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "attachmentLocalAssets" -> {
                        @Suppress("UNCHECKED_CAST")
                        val targets = args[2] as List<AttachmentLocalTargetFfi>
                        runBlocking { onLocalAssets(targets) }
                    }
                    else -> error("Unexpected native call: $name")
                }
            } as MarmotInterface
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(appState, AppMarmotRuntime("forward-local-probe-test", boundary))
        val created =
            ConversationController(
                appState = appState,
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        controllers += created
        awaitConversationCondition { created.timeline.size == 1 }
        return created
    }

    /** Advances [appState]'s runtime generation counter as occurs when the Marmot runtime is replaced. */
    private fun bumpRuntimeGeneration(appState: WhiteNoiseAppState) {
        val field = WhiteNoiseAppState::class.java.getDeclaredField("runtimeGeneration\$delegate")
        field.isAccessible = true
        val state = field.get(appState) as androidx.compose.runtime.MutableIntState
        state.intValue += 1
    }

    private companion object {
        val MEDIA_ID = "b4".repeat(32)
        val SOURCE_MEDIA_ID = "c5".repeat(32)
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
    }
}
