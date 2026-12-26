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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.resume

/**
 * Adding one profile to several groups asks about each group MDK holds back (#3289). Choosing Wait for one group must
 * skip only that group and keep its result visible. Cancelling stops the remaining groups.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileGroupInviteWaitTest {
    private val invites = Collections.synchronizedList(mutableListOf<String>())
    private val groupBInviteAccounts = Collections.synchronizedList(mutableListOf<String>())
    private val groupBAcknowledged = AtomicBoolean()
    private val initialAdminInvites = Collections.synchronizedList(mutableListOf<Pair<String, List<*>>>())
    private val promotions = Collections.synchronizedList(mutableListOf<String>())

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

    /** The confirmed retry spends its acknowledgement for the original account and progress stops at the switch. */
    @Test
    fun backgroundInviteSettlesOnlyAdmittedGroupWhenAccountChanges() =
        runBlocking {
            val acknowledgement = CompletableDeferred<Continuation<Boolean>>()
            val state = appState(acknowledgement = acknowledgement)
            val resumeAcknowledgement = startAdmittedInvite(state, acknowledgement)
            val owner = state.profileGroupInvites
            val oldSnapshot = checkNotNull(owner.state.value)
            try {
                state.switchMediaSessionForTest("other-account")
                assertFalse(owner.isVisible(oldSnapshot.id))
            } finally {
                resumeAcknowledgement.resume(true)
            }
            val retrySettled = start { state.withGroupCommitLock(ConversationTimelineTestIds.ACCOUNT_REF, GROUP_B) {} }
            awaitWithMainLooper { retrySettled.isCompleted && owner.state.value == null }
            retrySettled.await()
            assertEquals(listOf(GROUP_A, GROUP_B, GROUP_B), invites)
            assertEquals(List(2) { ConversationTimelineTestIds.ACCOUNT_REF }, groupBInviteAccounts)
            assertFalse(groupBAcknowledged.get())
        }

    /** A confirmed retry can settle after Cancel while the same account and runtime own the invite. */
    @Test
    fun backgroundInviteCancelLetsAdmittedRetryFinishForTheSameAccount() =
        runBlocking {
            val acknowledgement = CompletableDeferred<Continuation<Boolean>>()
            val state = appState(acknowledgement = acknowledgement)
            val resumeAcknowledgement = startAdmittedInvite(state, acknowledgement)
            val owner = state.profileGroupInvites
            try {
                assertTrue(owner.cancel())
            } finally {
                resumeAcknowledgement.resume(true)
            }
            awaitWithMainLooper { owner.state.value?.isTerminal == true }
            assertEquals(listOf(GROUP_A, GROUP_B, GROUP_B), invites)
            assertFalse(groupBAcknowledged.get())
            val results = checkNotNull(owner.state.value).groups.map { it.result }
            val accepted = ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING)
            assertEquals(listOf(accepted, accepted, ProfileGroupInviteResult.Cancelled), results)
        }

    /** Holds the acknowledgement between the user confirming and native invite dispatch. */
    private suspend fun startAdmittedInvite(
        state: WhiteNoiseAppState,
        acknowledgement: CompletableDeferred<Continuation<Boolean>>,
    ): Continuation<Boolean> {
        assertTrue(state.startProfileGroupInvites(INVITEE, "Alex", REVIEWED_TARGETS))
        awaitWithMainLooper { state.groupChangeConfirmations.pending != null }
        checkNotNull(state.groupChangeConfirmations.pending).answer(proceed = true)
        awaitWithMainLooper { acknowledgement.isCompleted }
        return acknowledgement.await()
    }

    /** A cancellation requested during the final dispatched invite still reports its accepted result. */
    @Test
    fun backgroundInviteKeepsTheFinalCommitThatSettlesDuringCancellation() =
        runBlocking {
            val owner = appState().profileGroupInvites
            val inFlight = CompletableDeferred<ProfileGroupInviteResult>()
            val accepted = ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING)
            assertTrue(
                owner.start("account", INVITEE, "Alex", REVIEWED_TARGETS.take(1), stillOwned = { true }) { _, _ ->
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
                owner.start("account", INVITEE, "Alex", REVIEWED_TARGETS.take(1), stillOwned = { true }) { _, _ ->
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

    @Test
    fun terminalInviteDoesNotSurviveAnAbortedAccountSwitch() =
        runBlocking {
            val state = appState()
            val account = state.activeAccountRef
            val terminal = finishFailedInvite(state.profileGroupInvites)
            val switch = state.accountSwitchHandoff.beginRequest("other-account")
            state.accountSwitchHandoff.finishRequest(switch)
            assertEquals(account, state.activeAccountRef)
            assertNull(state.profileGroupInvites.state.value)
            assertFalse(state.profileGroupInvites.retry(terminal.id))
        }

    @Test
    fun clearingAccountCachesDropsTerminalInviteState() =
        runBlocking {
            val state = appState()
            val terminal = finishFailedInvite(state.profileGroupInvites)
            state.clearCrossAccountCachesForTest()
            assertNull(state.profileGroupInvites.state.value)
            assertFalse(state.profileGroupInvites.retry(terminal.id))
        }

    @Test
    fun retryOnStaleOwnershipClearsTerminalInviteState() =
        runBlocking {
            val owner = appState().profileGroupInvites
            var owned = true
            val terminal = finishFailedInvite(owner, stillOwned = { owned })
            owned = false
            assertFalse(owner.retry(terminal.id + 1))
            assertEquals(terminal, owner.state.value)
            assertFalse(owner.retry(terminal.id))
            assertNull(owner.state.value)
        }

    private suspend fun finishFailedInvite(
        owner: ProfileGroupInvites,
        stillOwned: () -> Boolean = { true },
    ): ProfileGroupInviteSnapshot {
        val failed = ProfileGroupInviteResult.Failed(ErrorPresentation(AppText.Plain("fail"), "report"))
        assertTrue(owner.start("account", INVITEE, "Alex", REVIEWED_TARGETS.take(1), stillOwned) { _, _ -> failed })
        awaitWithMainLooper { owner.state.value?.isTerminal == true }
        return checkNotNull(owner.state.value)
    }

    /** A deferred Dismiss from an earlier attempt cannot clear a retry result that terminated with the same ID. */
    @Test
    fun deferredDismissFromPriorAttemptCannotClearRetryResult() =
        runBlocking {
            val owner = appState().profileGroupInvites
            val failed = ProfileGroupInviteResult.Failed(ErrorPresentation(AppText.Plain("fail"), "report"))
            assertTrue(
                owner.start("account", INVITEE, "Alex", REVIEWED_TARGETS.take(1), { true }) { _, _ -> failed },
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
        acknowledgement: CompletableDeferred<Continuation<Boolean>>? = null,
    ) = WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext(),
        draftStore = DraftStore(StateBNoDrafts),
        accountIdHexResolver = { ConversationTimelineTestIds.ACCOUNT_ID },
        accounts =
            listOf(stateBAccount(ConversationTimelineTestIds.ACCOUNT_REF, ConversationTimelineTestIds.ACCOUNT_ID)),
        activeAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
        initialMarmotRuntime = AppMarmotRuntime("test", runtime(queued, failFirstAttempt, acknowledgement)),
    )

    /** Records native invites and promotions, including initial admins, and lets individual groups refuse or queue. */
    private fun runtime(
        queued: Set<String>,
        failFirstAttempt: Set<String>,
        acknowledgement: CompletableDeferred<Continuation<Boolean>>?,
    ): MarmotInterface =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            _,
            method,
            arguments,
            ->
            when (val name = method.name.substringBefore('-')) {
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "groupCommitDelivery" -> null
                "acknowledgeGroupCatchingUp" -> acknowledgeGroupB(acknowledgement, arguments)
                "inviteMembersDetailed", "inviteMembersDetailedWithInitialAdmins" -> {
                    val args = checkNotNull(arguments)
                    val group = args[1] as String
                    val shouldFail = group in failFirstAttempt && group !in invites
                    if (name == "inviteMembersDetailedWithInitialAdmins") {
                        initialAdminInvites += group to (args[3] as List<*>)
                    }
                    invites += group
                    if (group == GROUP_B) groupBInviteAccounts += args[0] as String
                    if (group == GROUP_B && !groupBAcknowledged.getAndSet(false)) {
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

    /** Records a one-attempt acknowledgement and optionally pauses until the test switches accounts or cancels. */
    private fun acknowledgeGroupB(
        acknowledgement: CompletableDeferred<Continuation<Boolean>>?,
        arguments: Array<out Any?>?,
    ): Any {
        check(groupBAcknowledged.compareAndSet(false, true))
        if (acknowledgement == null) return true
        @Suppress("UNCHECKED_CAST")
        val continuation = arguments?.last() as Continuation<Boolean>
        check(acknowledgement.complete(continuation.intercepted()))
        return COROUTINE_SUSPENDED
    }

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
