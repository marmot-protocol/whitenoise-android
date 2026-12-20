package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.Collections

/**
 * Adding one profile to several groups asks about each group MDK holds back (#3289). Choosing Wait for one group must
 * skip only that group: the groups after it are still invited and the result says some groups wait, while a genuine
 * cancellation still stops the whole fan-out.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileGroupInviteWaitTest {
    private val invites = Collections.synchronizedList(mutableListOf<String>())
    private val initialAdminInvites = Collections.synchronizedList(mutableListOf<Pair<String, List<*>>>())
    private val promotions = Collections.synchronizedList(mutableListOf<String>())

    /** A is invited, the user waits on B, and C is still invited, with a toast that says the rest wait. */
    @Test
    fun waitingOnOneGroupStillInvitesTheRest() =
        runBlocking {
            val state = appState()
            val invite = start { state.inviteProfileToGroups(INVITEE, listOf(GROUP_A, GROUP_B, GROUP_C)) }
            try {
                awaitWithMainLooper { state.groupChangeConfirmations.pending != null }
                checkNotNull(state.groupChangeConfirmations.pending).answer(proceed = false)
                awaitWithMainLooper { invite.isCompleted }
            } finally {
                state.groupChangeConfirmations.pending?.answer(proceed = false)
            }
            assertFalse("waiting escaped the fan-out as a cancellation", invite.isCancelled)
            assertFalse("a waited group cannot count as complete success", invite.await())
            assertEquals(listOf(GROUP_A, GROUP_B, GROUP_C), invites)
            assertEquals(
                AppText.Resource(R.string.toast_invitations_started_some_groups_waited),
                state.currentPartialNotice()?.title,
            )
            assertNull("published invites need no weaker-acceptance note", state.currentPartialNotice()?.detail)
            assertNull("waiting is not an error", state.toast)
        }

    /** Cancelling while B's question is open stops the fan-out: C is never invited and nothing is reported. */
    @Test
    fun cancellationStillStopsTheFanOut() =
        runBlocking {
            val state = appState()
            val invite = start { state.inviteProfileToGroups(INVITEE, listOf(GROUP_A, GROUP_B, GROUP_C)) }
            try {
                awaitWithMainLooper { state.groupChangeConfirmations.pending != null }
                invite.cancel()
                awaitWithMainLooper { invite.isCompleted }
            } finally {
                state.groupChangeConfirmations.pending?.answer(proceed = false)
            }
            assertTrue(invite.isCancelled)
            assertEquals(listOf(GROUP_A, GROUP_B), invites)
            assertNull(state.groupChangeConfirmations.pending)
            assertNull(state.toast)
            assertNull(state.transientNotice)
            assertNull(state.currentPartialNotice())
        }

    /** A group whose invite MDK only queued keeps that acceptance in the fan-out's result beside a published one. */
    @Test
    fun queuedGroupAcceptanceReachesTheFanOutResult() =
        runBlocking {
            val state = appState(queued = setOf(GROUP_A))
            val invite = start { state.inviteProfileToGroups(INVITEE, listOf(GROUP_A, GROUP_C)) }
            awaitWithMainLooper { invite.isCompleted }
            assertTrue(invite.await())
            assertEquals(listOf(GROUP_A, GROUP_C), invites)
            assertEquals(AppText.Resource(R.string.toast_invitations_started_for_groups), state.transientNotice?.title)
            assertEquals(AppText.Resource(R.string.invite_note_some_queued), state.transientNotice?.detail)
        }

    /** A background add keeps native acceptance and Wait distinct, with the selected admin role on retry. */
    @Test
    fun backgroundInviteRetriesOnlyFailedGroupsWithTheirReviewedRole() =
        runBlocking {
            val state = appState(queued = setOf(GROUP_A), failFirstAttempt = setOf(GROUP_C))
            val invitesOwner = state.profileGroupInvites
            assertTrue(state.startProfileGroupInvites(INVITEE, "Alex", REVIEWED_TARGETS))
            assertTrue(invites.isEmpty())
            assertEquals(
                REVIEWED_TARGETS,
                invitesOwner.state.value
                    ?.groups
                    ?.map { it.target },
            )
            try {
                awaitWithMainLooper { state.groupChangeConfirmations.pending != null }
                assertFalse(state.startProfileGroupInvites(INVITEE, "Alex", REVIEWED_TARGETS))
                checkNotNull(state.groupChangeConfirmations.pending).answer(proceed = false)
                awaitWithMainLooper { invitesOwner.state.value?.isTerminal == true }
            } finally {
                state.groupChangeConfirmations.pending?.answer(proceed = false)
            }
            val queued = ProfileGroupInviteResult.Accepted(InviteAcceptance.QUEUED)
            val results = checkNotNull(invitesOwner.state.value).groups.map { it.result }
            assertEquals(listOf(queued, ProfileGroupInviteResult.Waited), results.take(2))
            val failure = (results.last() as ProfileGroupInviteResult.Failed).error
            assertEquals(AppText.Resource(R.string.error_try_again), failure.message)
            assertTrue("PROFILE_GROUP_INVITE" in failure.report)
            assertEquals(listOf(GROUP_A, GROUP_B, GROUP_C), invites)
            assertTrue(invitesOwner.retry())
            awaitWithMainLooper { invitesOwner.state.value?.isTerminal == true }
            assertEquals(listOf(GROUP_A, GROUP_B, GROUP_C, GROUP_C), invites)
            assertEquals(listOf(GROUP_C to listOf(INVITEE), GROUP_C to listOf(INVITEE)), initialAdminInvites)
            val sending = ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING)
            assertEquals(
                listOf(queued, ProfileGroupInviteResult.Waited, sending),
                invitesOwner.state.value
                    ?.groups
                    ?.map { it.result },
            )
            assertFalse(invitesOwner.retry())
            assertTrue(invitesOwner.dismiss())
            assertNull(invitesOwner.state.value)
            assertNull(state.transientNotice)
        }

    /** Cancel withdraws the current question and skips later groups while keeping earlier acceptance visible. */
    @Test
    fun backgroundInviteCancelWithdrawsQuestionAndStopsFurtherGroups() =
        runBlocking {
            val state = appState()
            val invitesOwner = state.profileGroupInvites
            assertTrue(state.startProfileGroupInvites(INVITEE, "Alex", REVIEWED_TARGETS))
            try {
                awaitWithMainLooper { state.groupChangeConfirmations.pending != null }
                assertTrue(invitesOwner.cancel())
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
                awaitWithMainLooper { invitesOwner.state.value?.isTerminal == true }
            } finally {
                state.groupChangeConfirmations.pending?.answer(proceed = false)
            }
            assertNull(state.groupChangeConfirmations.pending)
            assertEquals(listOf(GROUP_A, GROUP_B), invites)
            assertEquals(ProfileGroupInvitePhase.Cancelled, invitesOwner.state.value?.phase)
            assertEquals(
                listOf(
                    ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING),
                    ProfileGroupInviteResult.Cancelled,
                    ProfileGroupInviteResult.Cancelled,
                ),
                invitesOwner.state.value
                    ?.groups
                    ?.map { it.result },
            )
            assertFalse(invitesOwner.retry())
        }

    /** A cancellation requested during the final dispatched invite still reports its accepted result. */
    @Test
    fun backgroundInviteKeepsTheFinalCommitThatSettlesDuringCancellation() =
        runBlocking {
            val owner = appState().profileGroupInvites
            val inFlight = CompletableDeferred<ProfileGroupInviteResult>()
            val accepted = ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING)
            assertTrue(
                owner.start("account", "Alex", REVIEWED_TARGETS.take(1), stillOwned = { true }) { _, _ ->
                    inFlight.await()
                },
            )
            try {
                awaitWithMainLooper {
                    owner.state.value
                        ?.groups
                        ?.single()
                        ?.result == ProfileGroupInviteResult.Adding
                }
                assertTrue(owner.cancel())
                assertEquals(ProfileGroupInvitePhase.Cancelling, owner.state.value?.phase)
                inFlight.complete(accepted)
                awaitWithMainLooper { owner.state.value?.isTerminal == true }
                assertEquals(ProfileGroupInvitePhase.Finished, owner.state.value?.phase)
                assertEquals(
                    accepted,
                    owner.state.value
                        ?.groups
                        ?.single()
                        ?.result,
                )
            } finally {
                inFlight.complete(accepted)
            }
        }

    /** Switching accounts hides the old operation immediately and prevents dispatch after its group lock opens. */
    @Test
    fun backgroundInviteDoesNotDispatchOrReportAfterAccountSwitch() =
        runBlocking {
            val state = appState()
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val invitesOwner = state.profileGroupInvites
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder =
                start {
                    state.withGroupCommitLock(account, GROUP_A) {
                        lockHeld.complete(Unit)
                        releaseLock.await()
                    }
                }
            try {
                lockHeld.await()
                assertTrue(state.startProfileGroupInvites(INVITEE, "Alex", REVIEWED_TARGETS))
                awaitWithMainLooper {
                    invitesOwner.state.value
                        ?.groups
                        ?.first()
                        ?.result == ProfileGroupInviteResult.Adding
                }
                val oldSnapshot = checkNotNull(invitesOwner.state.value)
                state.switchMediaSessionForTest("other-account")
                assertFalse(invitesOwner.isVisible(oldSnapshot.id))
                releaseLock.complete(Unit)
                awaitWithMainLooper { holder.isCompleted && invitesOwner.state.value == null }
            } finally {
                releaseLock.complete(Unit)
            }
            assertTrue(invites.isEmpty())
            assertNull(state.transientNotice)
        }

    /** Replacing the runtime mid-run hides and clears the background invite without dispatching stale groups. */
    @Test
    fun backgroundInviteDoesNotDispatchOrReportAfterRuntimeReplacement() =
        runBlocking {
            val state = appState()
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val invitesOwner = state.profileGroupInvites
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder =
                start {
                    state.withGroupCommitLock(account, GROUP_A) {
                        lockHeld.complete(Unit)
                        releaseLock.await()
                    }
                }
            try {
                lockHeld.await()
                assertTrue(state.startProfileGroupInvites(INVITEE, "Alex", REVIEWED_TARGETS))
                awaitWithMainLooper {
                    invitesOwner.state.value
                        ?.groups
                        ?.first()
                        ?.result == ProfileGroupInviteResult.Adding
                }
                val oldSnapshot = checkNotNull(invitesOwner.state.value)
                val nextRuntimeState =
                    DestructiveAccountWipeRuntimeState(
                        activeAccountRef = account,
                        activeConversationAccountRef = null,
                        activeConversationGroupIdHex = null,
                        runtimeGeneration = state.runtimeGeneration + 1,
                    )
                WhiteNoiseAppState::class.java
                    .getDeclaredMethod(
                        "applyDestructiveWipeRuntimeState",
                        DestructiveAccountWipeRuntimeState::class.java,
                    ).apply { isAccessible = true }
                    .invoke(state, nextRuntimeState)
                assertFalse(invitesOwner.isVisible(oldSnapshot.id))
                releaseLock.complete(Unit)
                awaitWithMainLooper { holder.isCompleted && invitesOwner.state.value == null }
            } finally {
                releaseLock.complete(Unit)
            }
            assertTrue(invites.isEmpty())
            assertNull(state.transientNotice)
        }

    /** A stale operation ID from an earlier snapshot cannot cancel, retry, or dismiss the current operation. */
    @Test
    fun staleOperationIdCannotControlCurrentBackgroundInvite() =
        runBlocking {
            val owner = appState().profileGroupInvites
            val inFlight = CompletableDeferred<ProfileGroupInviteResult>()
            val failed = ProfileGroupInviteResult.Failed(ErrorPresentation(AppText.Plain("fail"), "report"))
            assertTrue(
                owner.start("account", "Alex", REVIEWED_TARGETS.take(1), stillOwned = { true }) { _, _ ->
                    inFlight.await()
                },
            )
            try {
                val id = checkNotNull(owner.state.value).id
                assertFalse(owner.cancel(expectedId = id + 1))
                inFlight.complete(failed)
                awaitWithMainLooper { owner.state.value?.isTerminal == true }
                assertFalse(owner.retry(expectedId = id + 1))
                assertFalse(owner.dismiss(expectedId = id + 1))
                assertTrue(owner.dismiss(expectedId = id))
                assertNull(owner.state.value)
            } finally {
                inFlight.complete(failed)
            }
        }

    /** A deferred Dismiss from an earlier attempt cannot clear a retry result that terminated with the same ID. */
    @Test
    fun deferredDismissFromPriorAttemptCannotClearRetryResult() =
        runBlocking {
            val owner = appState().profileGroupInvites
            val failed = ProfileGroupInviteResult.Failed(ErrorPresentation(AppText.Plain("fail"), "report"))
            assertTrue(
                owner.start("account", "Alex", REVIEWED_TARGETS.take(1), stillOwned = { true }) { _, _ -> failed },
            )
            awaitWithMainLooper { owner.state.value?.isTerminal == true }
            val first = checkNotNull(owner.state.value)
            assertEquals(1L, first.attempt)
            assertTrue(owner.retry(first.id))
            awaitWithMainLooper { owner.state.value?.let { it.attempt == 2L && it.isTerminal } == true }
            val second = checkNotNull(owner.state.value)
            assertEquals(first.id, second.id)
            assertFalse(owner.dismiss(expectedId = first.id, expectedAttempt = first.attempt))
            assertEquals(second, owner.state.value)
            assertTrue(owner.dismiss(expectedId = second.id, expectedAttempt = second.attempt))
            assertNull(owner.state.value)
        }

    /** A profile-sheet admin promotion confirms inside the promoted group's conversation, not app-wide. */
    @Test
    fun adminPromotionConfirmationIsScopedToTheMutatedConversation() =
        runBlocking {
            val state = appState()
            state.presentTransient("Probe")
            val probeId = checkNotNull(state.transientNotice).id
            state.clearTransientNotice()
            val promotion = start { state.promoteProfileInGroup(INVITEE, GROUP_A) }
            awaitWithMainLooper { promotion.isCompleted }
            val notice = checkNotNull(promotion.await())
            assertEquals(AppText.Resource(R.string.toast_admin_added), notice.title)
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            assertTrue("the promoting account's group", notice.isForConversation(account, GROUP_A))
            assertFalse("another group", notice.isForConversation(account, GROUP_B))
            assertEquals("promotion publishes exactly one notice", probeId + 1, notice.id)
            assertSame("the confirmation must not escape to the app-global host", notice, state.transientNotice)
            assertEquals(listOf(GROUP_A), promotions)
            assertNull(state.toast)
        }

    /** Switching accounts while waiting for the group commit lock prevents stale promotion dispatch and feedback. */
    @Test
    fun adminPromotionSkipsDispatchAndFeedbackWhenAccountSwitchesWhileWaitingForCommitLock() =
        runBlocking {
            val state = appState()
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder =
                start {
                    state.withGroupCommitLock(account, GROUP_A) {
                        lockHeld.complete(Unit)
                        releaseLock.await()
                    }
                }
            lockHeld.await()
            val promotion = start { state.promoteProfileInGroup(INVITEE, GROUP_A) }
            try {
                state.switchMediaSessionForTest("other-account")
                releaseLock.complete(Unit)
                awaitWithMainLooper { holder.isCompleted && promotion.isCompleted }
            } finally {
                releaseLock.complete(Unit)
            }
            assertNull(promotion.await())
            assertTrue("stale promotion must not call native promoteAdminDetailed", promotions.isEmpty())
            assertNull(state.transientNotice)
            assertNull(state.toast)
        }

    /** Replacing the runtime while waiting for the group commit lock prevents stale promotion dispatch and feedback. */
    @Test
    fun adminPromotionSkipsDispatchAndFeedbackWhenRuntimeChangesWhileWaitingForCommitLock() =
        runBlocking {
            val state = appState()
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder =
                start {
                    state.withGroupCommitLock(account, GROUP_A) {
                        lockHeld.complete(Unit)
                        releaseLock.await()
                    }
                }
            lockHeld.await()
            val promotion = start { state.promoteProfileInGroup(INVITEE, GROUP_A) }
            try {
                val nextRuntimeState =
                    DestructiveAccountWipeRuntimeState(
                        activeAccountRef = account,
                        activeConversationAccountRef = null,
                        activeConversationGroupIdHex = null,
                        runtimeGeneration = state.runtimeGeneration + 1,
                    )
                WhiteNoiseAppState::class.java
                    .getDeclaredMethod(
                        "applyDestructiveWipeRuntimeState",
                        DestructiveAccountWipeRuntimeState::class.java,
                    ).apply { isAccessible = true }
                    .invoke(state, nextRuntimeState)
                releaseLock.complete(Unit)
                awaitWithMainLooper { holder.isCompleted && promotion.isCompleted }
            } finally {
                releaseLock.complete(Unit)
            }
            assertNull(promotion.await())
            assertTrue("stale runtime promotion must not call native promoteAdminDetailed", promotions.isEmpty())
            assertNull(state.transientNotice)
            assertNull(state.toast)
        }

    /** Starts [block] outside runBlocking's children, so a fan-out that ignores cancellation fails, not hangs. */
    private fun <T> start(block: suspend () -> T): Deferred<T> {
        val scope = CoroutineScope(Job())
        return scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
    }

    /** The test thread is Robolectric's main thread, so its looper runs between polls for main-thread steps. */
    private suspend fun awaitWithMainLooper(done: () -> Boolean) {
        withTimeout(TIMEOUT_MILLIS) {
            while (!done()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(POLL_MILLIS)
            }
        }
    }

    /** One signed-in admin whose runtime invites to every group except B, which it holds back as catching up. */
    private fun appState(
        queued: Set<String> = emptySet(),
        failFirstAttempt: Set<String> = emptySet(),
    ) = WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext(),
        draftStore = DraftStore(StateBNoDrafts),
        accountIdHexResolver = { ConversationTimelineTestIds.ACCOUNT_ID },
        accounts =
            listOf(stateBAccount(ConversationTimelineTestIds.ACCOUNT_REF, ConversationTimelineTestIds.ACCOUNT_ID)),
        activeAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
        initialMarmotRuntime = AppMarmotRuntime("test", runtime(queued, failFirstAttempt)),
    )

    /** Records native invites and promotions, including initial admins, and lets individual groups refuse or queue. */
    private fun runtime(
        queued: Set<String>,
        failFirstAttempt: Set<String>,
    ): MarmotInterface =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            _,
            method,
            arguments,
            ->
            when (val name = method.name.substringBefore('-')) {
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "groupCommitDelivery" -> null
                "inviteMembersDetailed", "inviteMembersDetailedWithInitialAdmins" -> {
                    val group = arguments?.get(1) as String
                    val shouldFail = group in failFirstAttempt && group !in invites
                    if (name == "inviteMembersDetailedWithInitialAdmins") {
                        initialAdminInvites += group to (checkNotNull(arguments)[3] as List<*>)
                    }
                    invites += group
                    if (group == GROUP_B) {
                        failSuspendedNativeCall(arguments, MarmotKitException.GroupCatchingUp(group))
                    } else if (shouldFail) {
                        failSuspendedNativeCall(arguments, IllegalStateException("test invite failure"))
                    } else {
                        val members = listOf(ConversationTimelineTestIds.ACCOUNT_ID, INVITEE)
                        val result = testGroupMutationResult(members, MEMBERS_ADMINS)
                        val summary =
                            result.summary.takeUnless { group in queued }
                                ?: result.summary.copy(acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING)
                        result.copy(summary = summary).asTestInviteResult(listOf(INVITEE))
                    }
                }
                "promoteAdminDetailed" -> {
                    promotions += arguments?.get(1) as String
                    testGroupMutationResult(
                        listOf(ConversationTimelineTestIds.ACCOUNT_ID, INVITEE),
                        MEMBERS_ADMINS + INVITEE,
                    )
                }
                else -> error("Unexpected native call: $name")
            }
        } as MarmotInterface

    private companion object {
        val INVITEE = "e3".repeat(32)
        val GROUP_A = "a1".repeat(32)
        val GROUP_B = "b1".repeat(32)
        val GROUP_C = "c1".repeat(32)
        val REVIEWED_TARGETS =
            listOf(
                ProfileGroupInviteTarget(GROUP_A, "Group A"),
                ProfileGroupInviteTarget(GROUP_B, "Group B"),
                ProfileGroupInviteTarget(GROUP_C, "Group C", makeAdmin = true),
            )
        val MEMBERS_ADMINS = listOf(ConversationTimelineTestIds.ACCOUNT_ID)
        const val TIMEOUT_MILLIS = 5_000L
        const val POLL_MILLIS = 10L
    }
}
