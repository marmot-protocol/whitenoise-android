package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.ui.conversation.canSubmitBatchForward
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerOwner
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.media.rememberMediaViewerForwardNativeCache
import dev.ipf.whitenoise.android.ui.conversation.messages.overlayState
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
                "probe must never trigger network download, demand or payload reads: $allMethods",
                allMethods.none {
                    it in
                        setOf(
                            "downloadMedia",
                            "readAttachmentAsset",
                            "requestExplicitAttachment",
                            "requestAutomaticAttachment",
                            "downloadAttachmentAgain",
                            "requestAttachmentTransfer",
                        )
                },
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

    /** Mounts bubble forward availability, viewer actions, and batch selection observer over [conversation]. */
    private fun mountForwardSurfaces(conversation: ConversationController): MountedForwardSurfaces =
        composeRule.mountForwardFixture(
            conversation = conversation,
        )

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
            val availability = requireNotNull(mounted.bubbleAvailability)
            val eligible = availability.eligibility.value as? ForwardEligibility.Eligible
            assertNotNull("bubble eligibility must stay Eligible during same-owner native re-probe", eligible)
            val overlay =
                availability.overlayState(
                    isActionMenuOpen = false,
                    forwardSheetOpen = true,
                    forwardSnapshot = eligible?.payload,
                    deleted = false,
                )
            assertTrue("open bubble picker must remain visible during re-probe", overlay.pickerVisible)
            assertFalse("confirmation must be disabled while re-probe is pending", overlay.confirmEnabled)
            assertFalse("submission must be rejected while re-probe is pending", overlay.canConfirm())
        }
        gate.set(null)
        started.set(null)
        pauseBubble.complete(Unit)
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            val availability = requireNotNull(mounted.bubbleAvailability)
            val eligible = availability.eligibility.value as ForwardEligibility.Eligible
            val overlay =
                availability.overlayState(
                    isActionMenuOpen = false,
                    forwardSheetOpen = true,
                    forwardSnapshot = eligible.payload,
                    deleted = false,
                )
            assertTrue("confirmation re-enables once re-probe settles", overlay.confirmEnabled)
            assertTrue("submission succeeds once re-probe settles", overlay.canConfirm())
        }
    }

    /** Transient native probe errors fail closed without poisoning retries when the viewer reopens. */
    @Test
    fun transientNativeProbeErrorRetriesWhenViewerReopens() {
        val failNext = AtomicReference(true)
        val firstFailureRan = CompletableDeferred<Unit>()
        val conversation =
            createController { targets ->
                if (failNext.get()) {
                    firstFailureRan.complete(Unit)
                    error("transient native error")
                }
                targets.map { localAssetFixture("recovered-${it.attachmentIndex}", 512uL) }
            }
        val mounted = mountForwardSurfaces(conversation)
        val blocked = ForwardEligibility.Blocked(ForwardBlockedReason.UnavailableAttachment)
        composeRule.waitUntil(5_000) {
            firstFailureRan.isCompleted && mounted.viewerEligibility.value == blocked
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            failNext.set(false)
            mounted.viewerOpen.value = false
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            mounted.viewerOpen.value = true
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { mounted.viewerEligibility.value is ForwardEligibility.Eligible }
    }

    /** Batch submission blocks while a replacement probe is pending or after a live cache bump or payload edit. */
    @Test
    fun batchSubmissionGatesPendingProbeAndStalePayloads() {
        val gate = AtomicReference<CompletableDeferred<Unit>?>(null)
        val started = AtomicReference<CompletableDeferred<Unit>?>(null)
        val conversation =
            createController { targets ->
                started.get()?.complete(Unit)
                gate.get()?.let { withTimeout(5_000) { it.await() } }
                targets.map { localAssetFixture("retained-${it.attachmentIndex}", 512uL) }
            }
        val mounted = mountForwardSurfaces(conversation)
        composeRule.runOnIdle {
            mounted.selectedMessages[MEDIA_ID] =
                requireNotNull(projectSelectableMessages(conversation.timeline, conversation, 10uL)[MEDIA_ID])
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { mounted.selectedMessages[MEDIA_ID]?.action?.forwardPayload != null }
        val payload = requireNotNull(mounted.selectedMessages[MEDIA_ID]?.action?.forwardPayload)
        assertTrue(
            canSubmitBatchForward(listOf(payload), conversation, mounted.selectedMessages, mounted.batchActionStates),
        )

        val pause = CompletableDeferred<Unit>()
        val probeStarted = CompletableDeferred<Unit>()
        gate.set(pause)
        started.set(probeStarted)
        composeRule.runOnIdle { conversation.appState.cacheMediaPlaintext("unrelated-batch-key", byteArrayOf(1)) }
        composeRule.waitUntil(5_000) {
            probeStarted.isCompleted && mounted.batchActionStates.forwardProbeInFlight.value
        }
        assertFalse(
            "batch submission must fail while replacement probe is unresolved",
            canSubmitBatchForward(listOf(payload), conversation, mounted.selectedMessages, mounted.batchActionStates),
        )
        val staleCaption = (payload as ForwardMessagePayload.Media).copy(caption = "stale")
        gate.set(null)
        started.set(null)
        pause.complete(Unit)
        composeRule.waitUntil(5_000) { !mounted.batchActionStates.forwardProbeInFlight.value }
        assertTrue(
            canSubmitBatchForward(listOf(payload), conversation, mounted.selectedMessages, mounted.batchActionStates),
        )
        assertFalse(
            "batch submission must reject a snapshot whose caption no longer matches live selection",
            canSubmitBatchForward(
                listOf(staleCaption),
                conversation,
                mounted.selectedMessages,
                mounted.batchActionStates,
            ),
        )
    }

    /** Editing a caption while a batch replacement probe suspends updates the selected snapshot synchronously. */
    @Test
    fun batchSelectionReprojectsCaptionEditSynchronouslyWhileProbeSuspends() {
        val gate = AtomicReference<CompletableDeferred<Unit>?>(null)
        val conversation =
            createController { targets ->
                gate.get()?.let { withTimeout(5_000) { it.await() } }
                targets.map { localAssetFixture("retained-${it.attachmentIndex}", 512uL) }
            }
        val mounted = mountForwardSurfaces(conversation)
        composeRule.runOnIdle {
            mounted.selectedMessages[MEDIA_ID] =
                requireNotNull(projectSelectableMessages(conversation.timeline, conversation, 10uL)[MEDIA_ID])
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { mounted.selectedMessages[MEDIA_ID]?.action?.forwardPayload != null }

        val pause = CompletableDeferred<Unit>()
        gate.set(pause)
        composeRule.runOnIdle {
            conversation.editsByTarget = mapOf(MEDIA_ID to EditState("updated caption", 1, emptyList()))
            conversation.appState.cacheMediaPlaintext("caption-edit-bump", byteArrayOf(1))
        }
        composeRule.waitUntil(5_000) {
            val payload = mounted.selectedMessages[MEDIA_ID]?.action?.forwardPayload as? ForwardMessagePayload.Media
            payload?.caption == "updated caption" && mounted.batchActionStates.forwardProbeInFlight.value
        }
        gate.set(null)
        pause.complete(Unit)
    }

    /** An open viewer request discards immediately when prospective source validity changes mid-probe. */
    @Test
    fun viewerRequestHostDiscardsImmediatelyOnSourceChangeWhileProbeSuspends() {
        val pause = CompletableDeferred<Unit>()
        val probeStarted = CompletableDeferred<Unit>()
        val conversation =
            createController { targets ->
                probeStarted.complete(Unit)
                withTimeout(5_000) { pause.await() }
                targets.map { localAssetFixture("retained-${it.attachmentIndex}", 512uL) }
            }
        val mediaItem = conversation.timeline.single { it.record.messageIdHex == MEDIA_ID }
        val payload =
            ForwardMessagePayload.Media(
                sourceGroupIdHex = conversation.group.groupIdHex,
                sourceMessageIdHex = MEDIA_ID,
                caption = null,
                attachments = listOf(ForwardAttachmentSource(0, LOCATORLESS_PHOTO)),
            )
        val request =
            PendingForwardRequest(
                requestId = "viewer-req-1",
                sourceAccountRef = requireNotNull(conversation.boundAccountRef),
                originGroupIdHex = conversation.group.groupIdHex,
                payloads = listOf(payload),
                destinationAccountRef = null,
                selectedGroupIds = emptyList(),
            )
        val prospective = mutableStateOf<ForwardEligibility?>(ForwardEligibility.Eligible(payload))
        val discarded = AtomicReference(false)
        val owner =
            ConversationMediaViewerOwner(
                conversation.boundAccountRef,
                conversation.group.groupIdHex,
                conversation.appState.runtimeGeneration,
            )
        composeRule.setContent {
            val nativeCache = rememberMediaViewerForwardNativeCache(conversation)
            MediaViewerForwardRequestHost(
                appState = conversation.appState,
                owner = owner,
                activeRequest = if (discarded.get()) null else request,
                requestedItem = mediaItem,
                settledEligibility = ForwardEligibility.Blocked(ForwardBlockedReason.UnavailableAttachment),
                prospectiveEligibility = prospective.value,
                nativeCache = nativeCache,
                revision = 0L,
                canSubmit = { false },
                onDiscard = { discarded.set(true) },
            )
        }
        composeRule.waitUntil(5_000) { probeStarted.isCompleted }
        composeRule.runOnIdle { assertFalse("picker must stay open while prospective matches", discarded.get()) }
        composeRule.runOnIdle {
            prospective.value = null
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { discarded.get() }
        pause.complete(Unit)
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
    ): ConversationController =
        createForwardLocalProbeController(
            controllers = controllers,
            allMethods = allMethods,
            sourceMessageIdHex = sourceMessageIdHex,
            onLocalAssets = onLocalAssets,
        )

    /** Advances [appState]'s runtime generation counter as occurs when the Marmot runtime is replaced. */
    private fun bumpRuntimeGeneration(appState: WhiteNoiseAppState) = bumpForwardTestRuntimeGeneration(appState)

    private companion object {
        val MEDIA_ID = FORWARD_TEST_MEDIA_ID
        val SOURCE_MEDIA_ID = FORWARD_TEST_SOURCE_MEDIA_ID
        val LOCATORLESS_PHOTO = FORWARD_TEST_LOCATORLESS_PHOTO
    }
}
