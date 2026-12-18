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
    private fun appState(queued: Set<String> = emptySet()) =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { ConversationTimelineTestIds.ACCOUNT_ID },
            accounts =
                listOf(stateBAccount(ConversationTimelineTestIds.ACCOUNT_REF, ConversationTimelineTestIds.ACCOUNT_ID)),
            activeAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
            initialMarmotRuntime = AppMarmotRuntime("test", runtime(queued)),
        )

    /** Records invites and promotions by group, refuses B as catching up and reports [queued] commits as queued. */
    private fun runtime(queued: Set<String>): MarmotInterface =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            _,
            method,
            arguments,
            ->
            when (val name = method.name.substringBefore('-')) {
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "groupCommitDelivery" -> null
                "inviteMembersDetailed" -> {
                    val group = arguments?.get(1) as String
                    invites += group
                    if (group == GROUP_B) {
                        failSuspendedNativeCall(arguments, MarmotKitException.GroupCatchingUp(group))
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
        val MEMBERS_ADMINS = listOf(ConversationTimelineTestIds.ACCOUNT_ID)
        const val TIMEOUT_MILLIS = 5_000L
        const val POLL_MILLIS = 10L
    }
}
