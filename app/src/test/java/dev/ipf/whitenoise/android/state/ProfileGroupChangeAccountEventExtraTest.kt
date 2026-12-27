package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Additional profile member-change coverage for hidden failure queue ordering and pending-removal conflict. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileGroupChangeAccountEventExtraTest {
    /** A promotion queued before switching accounts can start and fail after the user returns. */
    @Test
    fun aPromotionThatStartsAfterReturningReportsItsFailure() =
        runBlocking {
            val waiting = ProfileGroupChangeWaiting(ProfileGroupChangeKind.Promote, IllegalStateException("synthetic"))
            try {
                withTimeout(PROFILE_CHANGE_BODY_TIMEOUT_MILLIS) {
                    waiting.start()
                    waiting.state.switchTo(PROFILE_CHANGE_OTHER)
                    waiting.state.switchTo(PROFILE_CHANGE_ACCOUNT)
                    waiting.finish()
                    assertEquals(waiting.allSent, waiting.sent.toList())
                    assertEquals(AppText.Resource(R.string.toast_couldnt_update_admin), waiting.state.toast?.title)
                    assertNull(waiting.state.transientNotice)
                }
            } finally {
                waiting.release.complete(Unit)
                waiting.close()
            }
        }

    /** Returning to the same account cannot revive the Contacts visit that started the promotion. */
    @Test
    fun returningBeforePromotionFailsNamesTheAccountAndGroup() {
        assertPromotionFailureAfterSwitch(returnToAccount = true) { hold -> onSent = hold }
    }

    /** An unknown outcome after a round trip needs a named warning, never confirmation or another send. */
    @Test
    fun returningBeforeAnUnknownPromotionNamesTheAccountAndGroup() {
        assertPromotionFailureAfterSwitch(returnToAccount = true) { hold ->
            failure = null
            disposition = SendAcceptDispositionFfi.COMPLETION_UNKNOWN
            onSent = hold
        }
    }

    /** Switching during the recovery read must still name the original account and group exactly once. */
    @Test
    fun switchingDuringPromotionReadbackReportsTheHiddenFailure() {
        assertPromotionFailureAfterSwitch(returnToAccount = false) { hold -> onReadback = hold }
    }

    /** Holds the native call or recovery read until the original visit ends. */
    private fun assertPromotionFailureAfterSwitch(
        returnToAccount: Boolean,
        installGate: ProfileGroupChangeWaiting.(() -> Unit) -> Unit,
    ) = runBlocking {
        val waiting = ProfileGroupChangeWaiting(ProfileGroupChangeKind.Promote, IllegalStateException("synthetic"))
        val entered = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        try {
            withTimeout(PROFILE_CHANGE_BODY_TIMEOUT_MILLIS) {
                waiting.installGate {
                    entered.complete(Unit)
                    check(resume.await(PROFILE_CHANGE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
                }
                waiting.start()
                waiting.release.complete(Unit)
                waiting.awaitIdle { entered.isCompleted }
                waiting.state.switchTo(PROFILE_CHANGE_OTHER)
                if (returnToAccount) waiting.state.switchTo(PROFILE_CHANGE_ACCOUNT)
                resume.countDown()
                waiting.finish()
                assertEquals(waiting.allSent, waiting.sent.toList())
                assertNull(waiting.promotion?.await())
                assertEquals(waiting.hiddenFailure(), waiting.state.toast)
                assertNull(waiting.state.transientNotice)
                waiting.state.clearToast()
                assertNull(waiting.state.toast)
            }
        } finally {
            resume.countDown()
            waiting.release.complete(Unit)
            waiting.close()
        }
    }

    /** Overlapping hidden member-change failures and teardown notices are queued so none is dropped. */
    @Test
    fun overlappingHiddenFailureNoticesAreRetainedInOrder() =
        runBlocking {
            val waiting = ProfileGroupChangeWaiting(ProfileGroupChangeKind.Promote, failure = null)
            try {
                withTimeout(PROFILE_CHANGE_BODY_TIMEOUT_MILLIS) {
                    val state = waiting.state
                    state.present(R.string.toast_couldnt_sign_out)
                    state.reportHiddenMemberChangeFailure(
                        PROFILE_CHANGE_ACCOUNT,
                        R.string.toast_couldnt_update_admin,
                        listOf("Group A"),
                    ) { true }
                    state.reportHiddenMemberChangeFailure(
                        PROFILE_CHANGE_ACCOUNT,
                        R.string.toast_couldnt_remove_member,
                        listOf("Group B"),
                    ) { true }
                    assertEquals(AppText.Resource(R.string.toast_couldnt_sign_out), state.toast?.title)
                    state.clearToast()
                    assertEquals(AppText.Resource(R.string.toast_couldnt_update_admin), state.toast?.title)
                    state.clearToast()
                    assertEquals(AppText.Resource(R.string.toast_couldnt_remove_member), state.toast?.title)
                    state.clearToast()
                    assertNull(state.toast)
                }
            } finally {
                waiting.release.complete(Unit)
                waiting.close()
            }
        }

    /** Two identical hidden failures followed by a distinct notice each advance the queue without stalling. */
    @Test
    fun identicalHiddenFailureNoticesEachAdvanceAndDoNotStallQueue() =
        runBlocking {
            val waiting = ProfileGroupChangeWaiting(ProfileGroupChangeKind.Promote, failure = null)
            try {
                withTimeout(PROFILE_CHANGE_BODY_TIMEOUT_MILLIS) {
                    val state = waiting.state
                    state.reportHiddenMemberChangeFailure(
                        PROFILE_CHANGE_ACCOUNT,
                        R.string.toast_couldnt_update_admin,
                        listOf("Group A"),
                    ) { true }
                    state.reportHiddenMemberChangeFailure(
                        PROFILE_CHANGE_ACCOUNT,
                        R.string.toast_couldnt_update_admin,
                        listOf("Group A"),
                    ) { true }
                    state.reportHiddenMemberChangeFailure(
                        PROFILE_CHANGE_ACCOUNT,
                        R.string.toast_couldnt_remove_member,
                        listOf("Group B"),
                    ) { true }
                    val first = checkNotNull(state.toast)
                    val firstCount = state.raisedToasts
                    val firstSequence = state.hiddenToastQueue.shownSequence
                    state.clearToast(first)
                    val second = checkNotNull(state.toast)
                    assertTrue("second identical notice must replace the first instance", second !== first)
                    assertEquals(first, second)
                    assertEquals(firstCount, state.raisedToasts)
                    assertEquals(firstSequence + 1, state.hiddenToastQueue.shownSequence)
                    state.clearToast(second)
                    assertEquals(AppText.Resource(R.string.toast_couldnt_remove_member), state.toast?.title)
                    assertEquals(firstCount, state.raisedToasts)
                    assertEquals(firstSequence + 2, state.hiddenToastQueue.shownSequence)
                    state.clearToast()
                    assertNull(state.toast)
                }
            } finally {
                waiting.release.complete(Unit)
                waiting.close()
            }
        }

    /** Completing an account wipe retires hidden failure notices queued behind another snackbar. */
    @Test
    fun wipingAccountRetiresItsQueuedHiddenFailureNotice() =
        runBlocking {
            val waiting = ProfileGroupChangeWaiting(ProfileGroupChangeKind.Promote, failure = null)
            try {
                withTimeout(PROFILE_CHANGE_BODY_TIMEOUT_MILLIS) {
                    val state = waiting.state
                    state.present(R.string.toast_couldnt_sign_out)
                    state.reportHiddenMemberChangeFailure(
                        PROFILE_CHANGE_ACCOUNT,
                        R.string.toast_couldnt_update_admin,
                        listOf("Group A"),
                    ) { true }
                    state.finishWipe(PROFILE_CHANGE_ACCOUNT)
                    assertEquals(AppText.Resource(R.string.toast_couldnt_sign_out), state.toast?.title)
                    state.clearToast()
                    assertNull(state.toast)
                }
            } finally {
                waiting.release.complete(Unit)
                waiting.close()
            }
        }

    /** Make admin on a profile is refused while a removal of the same person is waiting on the Members page. */
    @Test
    fun promotionIsRefusedWhileARemovalOfTheSamePersonWaits() =
        runBlocking {
            val waiting = ProfileGroupChangeWaiting(ProfileGroupChangeKind.Promote, failure = null)
            try {
                withTimeout(PROFILE_CHANGE_BODY_TIMEOUT_MILLIS) {
                    val owner =
                        GroupRosterQueueOwner(
                            PROFILE_CHANGE_ACCOUNT,
                            PROFILE_CHANGE_GROUP_A,
                            waiting.state.captureMemberChanges(PROFILE_CHANGE_ACCOUNT),
                        )
                    val removalStarted = CompletableDeferred<Unit>()
                    val finishRemoval = CompletableDeferred<Unit>()
                    val running =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            waiting.state.groupRosterChanges.submit(
                                owner,
                                OptimisticGroupRosterMutation.Remove("f5".repeat(32)),
                            ) { _, _ ->
                                removalStarted.complete(Unit)
                                finishRemoval.await()
                                GroupRosterChangeResult(listOf(true))
                            }
                        }
                    val queued =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            waiting.state.groupRosterChanges.submit(
                                owner,
                                OptimisticGroupRosterMutation.Remove(PROFILE_CHANGE_PERSON),
                            ) { _, _ -> GroupRosterChangeResult(listOf(true)) }
                        }
                    removalStarted.await()
                    assertNull(
                        waiting.state.promoteProfileInGroup(
                            PROFILE_CHANGE_PERSON,
                            PROFILE_CHANGE_GROUP_A,
                            PROFILE_CHANGE_TARGET_A.title,
                        ),
                    )
                    assertEquals(AppText.Resource(R.string.toast_couldnt_update_admin), waiting.state.toast?.title)
                    assertEquals(
                        AppText.Resource(R.string.toast_group_member_changes_busy),
                        waiting.state.toast?.detail,
                    )
                    assertTrue(waiting.sent.isEmpty())
                    finishRemoval.complete(Unit)
                    running.join()
                    queued.join()
                    assertTrue(waiting.sent.isEmpty())
                }
            } finally {
                waiting.release.complete(Unit)
                waiting.close()
            }
        }
}
