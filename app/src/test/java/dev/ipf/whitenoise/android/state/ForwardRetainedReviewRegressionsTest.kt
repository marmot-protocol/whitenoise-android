package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.media.UnverifiedForwardException
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.validatePendingRestoredSources
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import dev.ipf.whitenoise.android.ui.conversation.updateRetainedBatchMediaForVisibleRow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regressions covering adversarial review findings on PR #5736:
 * - Preserving authoritative misses on newly selected rejected local-only batch rows
 * - Threading carried `nativeSourceMessageIdHex` to skip history scans on off-window local-only probes
 * - Rejecting delete-for-me hidden messages during off-window restoration validation
 * - Recovering mounted bubbles from an initial authoritative miss when late native retention arrives
 * - Self-enforcing local-only verification inside [ForwardPlaintext.prepareLocalOnly]
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardRetainedReviewRegressionsTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()

    /** Releases any started controller subscriptions and temp state after each test. */
    @After
    fun tearDown() {
        controllers.forEach { controller ->
            controller.onCleared()
            cleanupForwardProbeTempDir(controller)
        }
        controllers.clear()
    }

    /** Newly selected rejected local-only row retains its authoritative miss verdict across reconciliation. */
    @Test
    fun newlySelectedRejectedBatchRowPreservesAuthoritativeMissVerdict() {
        val record =
            timelineRecord(FORWARD_TEST_MEDIA_ID, 3uL, plaintext = "Legacy").copy(
                sourceMessageIdHex = "4c".repeat(32),
                tags = emptyList(),
                media =
                    listOf(
                        MediaAttachmentOutcomeFfi.Rejected(
                            0u,
                            MediaAttachmentRejectionFfi(MediaAttachmentRejectionKindFfi.MISSING_FIELD, "no locator"),
                        ),
                    ),
            )
        val conversation =
            createForwardLocalProbeController(controllers, overrideRecords = listOf(record)) { targets ->
                targets.map { AttachmentLocalAssetFfi(null, 0uL, null) }
            }
        val item = conversation.timeline.single()
        val projected = projectSelectableMessages(listOf(item), conversation, 100uL)
        val selection = requireNotNull(projected[FORWARD_TEST_MEDIA_ID])
        val slot = ForwardLocalAttachmentSlot(FORWARD_TEST_MEDIA_ID, 0)
        val probeState = ConversationBatchActionStates()
        val account = requireNotNull(conversation.boundAccountRef)
        val generation = conversation.appState.runtimeGeneration
        val revision = conversation.appState.mediaCacheRevision.value
        probeState.settledNativeSlots[slot] =
            ForwardNativeSlotVerdict(account, generation, revision, available = false, authoritative = true)

        updateRetainedBatchMediaForVisibleRow(
            id = FORWARD_TEST_MEDIA_ID,
            refreshed = selection,
            controller = conversation,
            eligibilityNowSeconds = 100uL,
            probeState = probeState,
        )
        assertTrue(
            "authoritative miss on newly selected rejected row must not be wiped",
            probeState.isAuthoritativeMiss(slot, account to generation, revision),
        )
    }

    /** Off-window local-only probes use carried nativeSourceMessageIdHex directly without scanning history. */
    @Test
    fun offWindowLocalOnlyProbeUsesCarriedNativeSourceIdWithoutHistoryScan() =
        runBlocking {
            val allMethods = CopyOnWriteArrayList<String>()
            val observedTargets = CopyOnWriteArrayList<AttachmentLocalTargetFfi>()
            val offWindowId = "7a".repeat(32)
            val offWindowSourceId = "8b".repeat(32)
            val conversation =
                createForwardLocalProbeController(
                    controllers = controllers,
                    allMethods = allMethods,
                    overrideRecords = emptyList(),
                ) { targets ->
                    observedTargets += targets
                    targets.map {
                        AttachmentLocalAssetFfi(
                            reference = "retained-ref",
                            byteCount = 128uL,
                            verification = descriptorlessPhotoVerification(),
                        )
                    }
                }
            val payload =
                ForwardMessagePayload.Media(
                    sourceGroupIdHex = conversation.group.groupIdHex,
                    sourceMessageIdHex = offWindowId,
                    caption = null,
                    attachments = listOf(ForwardAttachmentSource(0, reference = null, offWindowSourceId)),
                )
            val slot = ForwardLocalAttachmentSlot(offWindowId, 0)
            val outcome =
                conversation.resolveLocalForwardAttachmentSlotsWithStatus(
                    slots = listOf(slot),
                    nativeOnlySlots = setOf(slot),
                    sourceMessageIdByMessage = listOf(payload).nativeSourceMessageIdsByMessage(),
                )
            assertTrue("direct native target probe must settle authoritatively", outcome.authoritative)
            assertEquals(setOf(slot), outcome.available)
            assertEquals(offWindowSourceId, observedTargets.single().sourceMessageIdHex)
            assertFalse("carried sourceMessageId must skip history scans", "attachmentHistoryPage" in allMethods)
        }

    /** Delete-for-me hidden messages are rejected instead of reapproved via off-window MDK lookup. */
    @Test
    fun deleteForMeHiddenMessageIsRejectedOnOffWindowValidation() =
        runBlocking {
            val hiddenId = "9c".repeat(32)
            val record =
                timelineRecord(hiddenId, 3uL, plaintext = "Hidden").copy(
                    sourceMessageIdHex = hiddenId,
                    tags = emptyList(),
                    media = listOf(MediaAttachmentOutcomeFfi.Accepted(0u, FORWARD_TEST_LOCATORLESS_PHOTO)),
                )
            val conversation =
                createForwardLocalProbeController(
                    controllers = controllers,
                    overrideRecords = emptyList(),
                    onOpenMessageWindow = { record },
                ) { targets ->
                    targets.map { localAssetFixture("retained", 128uL) }
                }
            val account = requireNotNull(conversation.boundAccountRef)
            val groupId = conversation.group.groupIdHex
            val payload =
                ForwardMessagePayload.Media(
                    sourceGroupIdHex = groupId,
                    sourceMessageIdHex = hiddenId,
                    caption = "Hidden",
                    attachments = listOf(ForwardAttachmentSource(0, FORWARD_TEST_LOCATORLESS_PHOTO)),
                )
            assertEquals(
                ForwardOffWindowSourceOutcome.Valid,
                conversation.validateOffWindowMediaForwardPayload(payload, nowSeconds = 100uL),
            )

            assertTrue(conversation.appState.hideMessageForMe(account, groupId, hiddenId))
            assertEquals(
                ForwardMediaSourceState.Invalid,
                conversation.validateLiveMediaForwardPayload(
                    payload,
                    allowOffWindowRetained = false,
                    nowSeconds = 100uL,
                ),
            )
            assertEquals(
                ForwardOffWindowSourceOutcome.Invalid,
                conversation.validateOffWindowMediaForwardPayload(payload, nowSeconds = 100uL),
            )
        }

    /** Mounted bubble recovers from an initial authoritative miss when late retention arrives without revision bump. */
    @Test
    fun mountedBubbleRecoversFromAuthoritativeMissWhenLateNativeRetentionArrives() {
        val retained = AtomicBoolean(false)
        val probes = AtomicInteger(0)
        val record =
            timelineRecord(FORWARD_TEST_MEDIA_ID, 3uL, plaintext = "Deferred").copy(
                sourceMessageIdHex = "5d".repeat(32),
                tags = emptyList(),
                media =
                    listOf(
                        MediaAttachmentOutcomeFfi.Rejected(
                            0u,
                            MediaAttachmentRejectionFfi(MediaAttachmentRejectionKindFfi.MISSING_FIELD, "no locator"),
                        ),
                    ),
            )
        val conversation =
            createForwardLocalProbeController(controllers, overrideRecords = listOf(record)) { targets ->
                probes.incrementAndGet()
                targets.map {
                    if (retained.get()) {
                        AttachmentLocalAssetFfi("late-ref", 256uL, descriptorlessPhotoVerification())
                    } else {
                        AttachmentLocalAssetFfi(null, 0uL, null)
                    }
                }
            }
        val item = conversation.timeline.single()
        val attachments = conversation.attachmentSetFor(item)
        val revisionBefore = conversation.appState.mediaCacheRevision.value
        lateinit var availability: MessageBubbleForwardAvailability
        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 40L) {
                availability =
                    rememberMessageBubbleForwardAvailability(
                        item = item,
                        editState = null,
                        deleted = false,
                        invalidated = false,
                        persistedFailure = false,
                        attachments = attachments,
                        controller = conversation,
                        appState = conversation.appState,
                    )
            }
        }
        composeRule.waitUntil(5_000L) { probes.get() >= 1 && !availability.isReprobing.value }
        assertTrue(availability.eligibility.value is ForwardEligibility.Blocked)

        retained.set(true)
        composeRule.waitUntil(5_000L) { availability.eligibility.value is ForwardEligibility.Eligible }
        assertEquals(
            "recovery must not require a host cache revision bump",
            revisionBefore,
            conversation.appState.mediaCacheRevision.value,
        )
    }

    /** [ForwardPlaintext.prepareLocalOnly] itself refuses unsafe verification verdicts even without a caller guard. */
    @Test
    fun prepareLocalOnlyEnforcesVerificationBoundaryDirectly() {
        val executable =
            AttachmentVerificationFfi(
                kind = AttachmentKindFfi.EXECUTABLE,
                declaredMediaType = "",
                declaredMatch = AttachmentDeclaredMatchFfi.UNRECOGNIZED,
                openClass = AttachmentOpenClassFfi.RUNS_CODE,
                fileName = "payload.apk",
            )
        val failure =
            runCatching { ForwardPlaintext(byteArrayOf(1, 2, 3), executable).prepareLocalOnly() }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure is UnverifiedForwardException)
    }

    /** Synchronized off-window retries re-validate sibling A when B fails transiently and A is edited before retry. */
    @Test
    fun synchronizedOffWindowRetryCatchesSiblingEditDuringRetry() =
        runBlocking {
            val idA = "aa".repeat(32)
            val idB = "bb".repeat(32)
            val aAttempts = AtomicInteger(0)
            val bAttempts = AtomicInteger(0)
            val aEdited = AtomicBoolean(false)
            val aFirstAttemptDone = java.util.concurrent.CountDownLatch(1)
            val conversation =
                createForwardLocalProbeController(
                    controllers = controllers,
                    overrideRecords = emptyList(),
                    onOpenMessageWindow = { requestedId ->
                        when (requestedId) {
                            idA -> {
                                val caption = if (aEdited.get()) "Edited A" else "Original A"
                                if (aAttempts.incrementAndGet() == 1) aFirstAttemptDone.countDown()
                                acceptedPhotoRecord(idA, 3uL, caption)
                            }
                            idB -> {
                                if (bAttempts.incrementAndGet() == 1) {
                                    assertTrue(aFirstAttemptDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
                                    aEdited.set(true)
                                    throw java.io.IOException("transient B busy")
                                }
                                acceptedPhotoRecord(idB, 4uL, "Original B")
                            }
                            else -> null
                        }
                    },
                ) { targets -> targets.map { localAssetFixture("retained", 128uL) } }
            val groupId = conversation.group.groupIdHex
            val verdict =
                requireNotNull(
                    validatePendingRestoredSources(
                        appState = conversation.appState,
                        controller = conversation,
                        account = conversation.boundAccountRef,
                        generation = conversation.appState.runtimeGeneration,
                        pendingPayloads =
                            listOf(
                                acceptedPhotoPayload(groupId, idA, "Original A"),
                                acceptedPhotoPayload(groupId, idB, "Original B"),
                            ),
                    ),
                )
            assertEquals(2, aAttempts.get())
            assertEquals(2, bAttempts.get())
            assertEquals(ForwardOffWindowSourceOutcome.Invalid, verdict.outcomesByMessageId[idA])
            assertEquals(ForwardOffWindowSourceOutcome.Valid, verdict.outcomesByMessageId[idB])
        }

    /** Unreadable hidden-message storage fails closed as Indeterminate instead of approving an off-window restore. */
    @Test
    fun unreadableHiddenMessageStoreFailsClosedAsIndeterminate() =
        runBlocking {
            val messageId = "cc".repeat(32)
            val record = acceptedPhotoRecord(messageId, 3uL, "Keep")
            val conversation =
                createForwardLocalProbeController(
                    controllers = controllers,
                    overrideRecords = emptyList(),
                    onOpenMessageWindow = { record },
                ) { targets -> targets.map { localAssetFixture("retained", 128uL) } }
            val account = requireNotNull(conversation.boundAccountRef)
            val groupId = conversation.group.groupIdHex
            val securePrefs =
                conversation.appState.appContext.getSharedPreferences(
                    MessageHideSecureStore.SECURE_PREFERENCES_NAME,
                    android.content.Context.MODE_PRIVATE,
                )
            // Write a truncated sealed payload so KeystoreSecureStore.readAll throws GeneralSecurityException.
            securePrefs.edit().putString("payload", "AAAA").commit()
            try {
                assertEquals(null, conversation.appState.hiddenMessageIdsInGroupOrNull(account, groupId))
                val payload = acceptedPhotoPayload(groupId, messageId, "Keep")
                assertEquals(
                    ForwardMediaSourceState.Pending,
                    conversation.validateLiveMediaForwardPayload(
                        payload,
                        allowOffWindowRetained = true,
                        nowSeconds = 100uL,
                    ),
                )
                assertEquals(
                    ForwardOffWindowSourceOutcome.Indeterminate,
                    conversation.validateOffWindowMediaForwardPayload(payload, nowSeconds = 100uL),
                )
            } finally {
                securePrefs.edit().remove("payload").commit()
            }
        }

    /** Builds an accepted locator-less photo timeline record for synchronized retry and hide-store regressions. */
    private fun acceptedPhotoRecord(
        id: String,
        createdAt: ULong,
        plaintext: String,
    ) = timelineRecord(id, createdAt, plaintext = plaintext).copy(
        sourceMessageIdHex = id,
        tags = emptyList(),
        media = listOf(MediaAttachmentOutcomeFfi.Accepted(0u, FORWARD_TEST_LOCATORLESS_PHOTO)),
    )

    /** Builds the matching media forward payload for [acceptedPhotoRecord]. */
    private fun acceptedPhotoPayload(
        groupId: String,
        id: String,
        caption: String,
    ) = ForwardMessagePayload.Media(
        sourceGroupIdHex = groupId,
        sourceMessageIdHex = id,
        caption = caption,
        attachments = listOf(ForwardAttachmentSource(0, FORWARD_TEST_LOCATORLESS_PHOTO)),
    )

    /** Returns MDK's descriptor-less verification verdict for a retained JPEG photo. */
    private fun descriptorlessPhotoVerification(): AttachmentVerificationFfi =
        AttachmentVerificationFfi(
            kind = AttachmentKindFfi.JPEG,
            declaredMediaType = "",
            declaredMatch = AttachmentDeclaredMatchFfi.UNRECOGNIZED,
            openClass = AttachmentOpenClassFfi.MEDIA,
            fileName = "attachment.jpg",
        )
}
