package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/** What an account event does to a change confirmed from a profile while it waits for its group's commit lock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileGroupChangeAccountEventsTest {
    /** A switch hides the change and sends it for the account that confirmed it, without a notice there. */
    @Test
    fun waitingChangeIsSentForItsOwnAccountAfterASwitch() =
        forEachChange {
            state.switchTo(OTHER)
            finish()
            assertEquals(allSent, sent.toList())
            assertNull(state.toast)
            assertNull(state.transientNotice)
        }

    /** A switch that fails returns to the same account, which still sends the change. */
    @Test
    fun waitingChangeIsSentAfterAFailedSwitch() =
        forEachChange {
            state.switchTo(OTHER, lands = false)
            finish()
            assertEquals(allSent, sent.toList())
        }

    /** Creating an identity makes it the active account and leaves the first account signed in. */
    @Test
    fun waitingChangeIsSentAfterAnIdentityIsCreated() =
        forEachChange {
            state.accountSession.handoff.beginRequest("created")
            state.clearStateForCreatedIdentity("created")
            state.switchMediaSessionForTest("created")
            finish()
            assertEquals(allSent, sent.toList())
        }

    /** A sign-out or wipe of the change's own account ends it, even when that account signs in again first. */
    @Test
    fun ownSignOutAndWipeDropTheWaitingChangeForGood() {
        val endings: List<WhiteNoiseAppState.() -> Unit> =
            listOf({ finishSignOut(ACCOUNT) }, { finishWipe(ACCOUNT) })
        for (end in endings) {
            for (signInAgain in listOf(false, true)) {
                forEachChange {
                    val signedIn = state.accounts
                    state.end()
                    if (signInAgain) {
                        state.replaceAccounts(signedIn)
                        state.switchTo(ACCOUNT)
                    }
                    finish()
                    assertTrue(sent.isEmpty())
                    assertNull(state.profileGroupInvites.state.value)
                    assertNull(state.toast)
                }
            }
        }
    }

    /** A sign-out or wipe that is still running, whoever it is for, holds the change back and does not drop it. */
    @Test
    fun aRunningSignOutOrWipeOnlyDelaysTheWaitingChange() {
        val attempts: List<WhiteNoiseAppState.() -> Unit> =
            listOf(
                {},
                { wipeRuntimeState(restored = ACCOUNT) },
                {
                    switchTo(OTHER)
                    finishSignOut(OTHER)
                },
                {
                    switchTo(OTHER)
                    finishWipe(OTHER)
                },
            )
        for (attempt in attempts) {
            forEachChange {
                state.wipeInProgress = true
                state.attempt()
                release.complete(Unit)
                repeat(SETTLE_POLLS) { idle() }
                assertTrue(sent.isEmpty())
                state.wipeInProgress = false
                finish()
                assertEquals(allSent, sent.toList())
            }
        }
    }

    /** A change confirmed for one runtime is never sent through the one that replaces it. */
    @Test
    fun aReplacedRuntimeDropsTheWaitingChange() =
        forEachChange {
            state.replaceRuntime(AppMarmotRuntime("replacement", native()))
            finish()
            assertTrue(sent.isEmpty())
            assertNull(state.profileGroupInvites.state.value)
            assertNull(state.toast)
        }

    /** Its account is out of view, so a failure after the switch says which group and which account to check. */
    @Test
    fun aFailureAfterASwitchNamesTheGroupAndItsAccount() =
        forEachChange(failure = IllegalStateException("synthetic")) {
            state.switchTo(OTHER)
            finish()
            assertEquals(allSent, sent.toList())
            assertEquals(hiddenFailure(), state.toast)
        }

    /** MDK's question cannot be asked for an account out of view, so nothing is acknowledged and nothing is sent. */
    @Test
    fun aQuestionAfterASwitchIsNeitherShownNorAcknowledged() =
        forEachChange(failure = MarmotKitException.GroupCatchingUp(GROUP_A)) {
            state.switchTo(OTHER)
            finish()
            assertEquals(allSent, sent.toList())
            assertEquals(0, acknowledgements.size)
            assertNull(state.groupChangeConfirmations.pending)
            assertEquals(hiddenFailure(), state.toast)
        }

    /** A question already open closes unanswered as soon as a switch begins, so a notice says the promotion failed. */
    @Test
    fun aSwitchWithTheQuestionOpenSendsNoPromotionAndSaysSo() {
        val switches: List<WhiteNoiseAppState.() -> Unit> =
            listOf({ switchTo(OTHER) }, { accountSession.handoff.beginRequest(OTHER) })
        for (switch in switches) {
            withWaiting(Change.Promote, MarmotKitException.GroupCatchingUp(GROUP_A)) {
                val question = openQuestion()
                state.switch()
                finish()
                question.answer(proceed = true)
                assertEquals(allSent, sent.toList())
                assertEquals(0, acknowledgements.size)
                assertNull(state.groupChangeConfirmations.pending)
                assertEquals(hiddenFailure(), state.toast)
            }
        }
    }

    /** Add to groups gives no notice for the same event: its strip still lists the group after switching back. */
    @Test
    fun aSwitchWithTheQuestionOpenKeepsTheGroupInTheStrip() =
        withWaiting(Change.Add, MarmotKitException.GroupCatchingUp(GROUP_A)) {
            openQuestion()
            state.switchTo(OTHER)
            finish()
            assertEquals(allSent, sent.toList())
            assertEquals(0, acknowledgements.size)
            assertNull(state.toast)
            state.switchTo(ACCOUNT)
            val operation = checkNotNull(state.profileGroupInvites.state.value)
            assertTrue(state.profileGroupInvites.isVisible(operation.id))
            val accepted = ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING)
            assertEquals(listOf(ProfileGroupInviteResult.Waited, accepted), operation.groups.map { it.result })
        }

    /** Choosing to wait while the account is in view is the user's own answer and needs no notice. */
    @Test
    fun choosingToWaitInViewStaysQuiet() =
        withWaiting(Change.Promote, MarmotKitException.GroupCatchingUp(GROUP_A)) {
            openQuestion().answer(proceed = false)
            finish()
            assertEquals(allSent, sent.toList())
            assertEquals(0, acknowledgements.size)
            assertNull(state.toast)
        }

    /** The strip leaves with its account and returns with its failed group, which can then be retried once. */
    @Test
    fun switchingBackShowsTheResultsAndKeepsRetry() =
        withWaiting(Change.Add, IllegalStateException("synthetic")) {
            val owner = state.profileGroupInvites
            val id = checkNotNull(owner.state.value).id
            assertTrue(owner.isVisible(id))
            state.switchTo(OTHER)
            assertFalse(owner.isVisible(id))
            assertNull(owner.runningRecipientIdHex)
            assertTrue("one operation runs at a time, whatever the account", owner.isRunning)
            assertFalse(state.startProfileGroupInvites(PERSON, "Alex", listOf(TARGET_B)))
            finish()
            state.switchTo(ACCOUNT)
            assertTrue(owner.isVisible(id))
            failure = null
            assertTrue(owner.retry(id))
            assertFalse(owner.retry(id))
            awaitIdle { !owner.isRunning }
            assertEquals(allSent + (ACCOUNT to GROUP_A), sent.toList())
            val accepted = ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING)
            assertEquals(List(2) { accepted }, checkNotNull(owner.state.value).groups.map { it.result })
        }

    /** Runs [block] for an addition to two groups and for a promotion, each waiting for the first group's lock. */
    private fun forEachChange(
        failure: Throwable? = null,
        block: suspend Waiting.() -> Unit,
    ) = Change.entries.forEach { withWaiting(it, failure, block) }

    private fun withWaiting(
        change: Change,
        failure: Throwable?,
        block: suspend Waiting.() -> Unit,
    ) = runBlocking {
        val waiting = Waiting(change, failure)
        try {
            waiting.start()
            waiting.block()
        } finally {
            waiting.release.complete(Unit)
        }
    }

    private enum class Change { Add, Promote }

    /** One confirmed [change] behind a held lock. Native fails group A with [failure] while that is set. */
    private class Waiting(
        private val change: Change,
        @Volatile var failure: Throwable?,
    ) {
        val release = CompletableDeferred<Unit>()
        val sent = CopyOnWriteArrayList<Pair<String, String>>()
        val acknowledgements = CopyOnWriteArrayList<String>()
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(StateBNoDrafts),
                accountIdHexResolver = { ACCOUNT_ID },
                accounts = listOf(stateBAccount(ACCOUNT, ACCOUNT_ID), stateBAccount(OTHER, "d4".repeat(32))),
                activeAccountRef = ACCOUNT,
                initialMarmotRuntime = AppMarmotRuntime("test", native()),
            )

        /** Every attempt the confirmed change makes, for the account that confirmed it. */
        val allSent =
            when (change) {
                Change.Add -> listOf(ACCOUNT to GROUP_A, ACCOUNT to GROUP_B)
                Change.Promote -> listOf(ACCOUNT to GROUP_A)
            }
        private val scope = CoroutineScope(Job() + Dispatchers.Main)
        private var promotion: Job? = null

        suspend fun start() {
            val held = CompletableDeferred<Unit>()
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                state.withGroupCommitLock(ACCOUNT, GROUP_A) {
                    held.complete(Unit)
                    release.await()
                }
            }
            held.await()
            if (change == Change.Add) {
                assertTrue(state.startProfileGroupInvites(PERSON, "Alex", listOf(TARGET_A, TARGET_B)))
                awaitIdle {
                    val operation = state.profileGroupInvites.state.value
                    operation?.groups?.first()?.result == ProfileGroupInviteResult.Adding
                }
            } else {
                promotion =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        state.promoteProfileInGroup(PERSON, GROUP_A, TARGET_A.title)
                    }
            }
        }

        /** Opens the lock and waits until MDK's question about group A is on screen. */
        suspend fun openQuestion(): GroupChangeConfirmation {
            release.complete(Unit)
            awaitIdle { state.groupChangeConfirmations.pending != null }
            return checkNotNull(state.groupChangeConfirmations.pending)
        }

        /** Opens the lock and waits for the change to end. */
        suspend fun finish() {
            release.complete(Unit)
            awaitIdle { promotion?.isCompleted != false && !state.profileGroupInvites.isRunning }
        }

        /** The test thread is Robolectric's main thread, so its looper runs between polls for main-thread steps. */
        suspend fun awaitIdle(done: () -> Boolean) = withTimeout(TIMEOUT_MILLIS) { while (!done()) idle() }

        suspend fun idle() {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            delay(POLL_MILLIS)
        }

        /** The notice for group A's failure while the other account is in view. */
        fun hiddenFailure(): ToastMessage {
            val title =
                when (change) {
                    Change.Add -> R.string.toast_couldnt_add_members
                    Change.Promote -> R.string.toast_couldnt_update_admin
                }
            val names = listOf(TARGET_A.title, state.accountDisplayNameCached(ACCOUNT_ID))
            return ToastMessage(
                title = AppText.Resource(title),
                detail = AppText.Resource(R.string.toast_member_change_check_group, names),
            )
        }

        fun native(): MarmotInterface =
            Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
                proxy,
                method,
                arguments,
                ->
                val args = arguments.orEmpty()
                when (val name = method.name.substringBefore('-')) {
                    "equals" -> proxy === args.first()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "ProfileGroupChangeRuntime"
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "groupCommitDelivery" -> null
                    "acknowledgeGroupCatchingUp" -> acknowledgements.add(args[1] as String)
                    "inviteMembersDetailed", "promoteAdminDetailed" -> {
                        val group = args[1] as String
                        sent += (args[0] as String) to group
                        val refusal = failure?.takeIf { group == GROUP_A }
                        val result = testGroupMutationResult(listOf(ACCOUNT_ID, PERSON), listOf(ACCOUNT_ID))
                        when {
                            refusal != null -> failSuspendedNativeCall(arguments, refusal)
                            name == "promoteAdminDetailed" -> result
                            else -> result.asTestInviteResult(listOf(PERSON))
                        }
                    }
                    else -> error("Unexpected native call: $name")
                }
            } as MarmotInterface
    }

    private companion object {
        const val ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
        val ACCOUNT_ID = ConversationTimelineTestIds.ACCOUNT_ID
        const val OTHER = "other-account"
        const val TIMEOUT_MILLIS = 5_000L
        const val POLL_MILLIS = 10L
        const val SETTLE_POLLS = 10
        val PERSON = "e3".repeat(32)
        val GROUP_A = "a1".repeat(32)
        val GROUP_B = "b1".repeat(32)
        val TARGET_A = ProfileGroupInviteTarget(GROUP_A, "Group A")
        val TARGET_B = ProfileGroupInviteTarget(GROUP_B, "Group B")
    }
}
