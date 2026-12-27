package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

internal const val PROFILE_CHANGE_ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
internal val PROFILE_CHANGE_ACCOUNT_ID = ConversationTimelineTestIds.ACCOUNT_ID
internal const val PROFILE_CHANGE_OTHER = "other-account"
internal const val PROFILE_CHANGE_TIMEOUT_MILLIS = 10_000L
internal const val PROFILE_CHANGE_BODY_TIMEOUT_MILLIS = 30_000L
private const val PROFILE_CHANGE_POLL_MILLIS = 10L
private const val PROFILE_CHANGE_SETTLE_POLLS = 10
internal val PROFILE_CHANGE_PERSON = "e3".repeat(32)
internal val PROFILE_CHANGE_GROUP_A = "a1".repeat(32)
internal val PROFILE_CHANGE_GROUP_B = "b1".repeat(32)
internal val PROFILE_CHANGE_TARGET_A = ProfileGroupInviteTarget(PROFILE_CHANGE_GROUP_A, "Group A")
internal val PROFILE_CHANGE_TARGET_B = ProfileGroupInviteTarget(PROFILE_CHANGE_GROUP_B, "Group B")

/** Profile-originated group change kinds tested behind a held group commit lock. */
internal enum class ProfileGroupChangeKind { Add, Promote }

/** One confirmed [change] behind a held lock. Native fails group A with [failure] while that is set. */
internal class ProfileGroupChangeWaiting(
    private val change: ProfileGroupChangeKind,
    @Volatile var failure: Throwable?,
) {
    val release = CompletableDeferred<Unit>()
    val sent = CopyOnWriteArrayList<Pair<String, String>>()
    val acknowledgements = CopyOnWriteArrayList<String>()

    /** Runs as each attempt reaches native, before it returns. */
    @Volatile var onSent: () -> Unit = {}

    /** Runs while the failed promotion waits for the group details. */
    @Volatile var onReadback: () -> Unit = {}

    /** What native says about a change it did not fail. */
    @Volatile var disposition = SendAcceptDispositionFfi.PUBLISHED
    val state =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { PROFILE_CHANGE_ACCOUNT_ID },
            accounts =
                listOf(
                    stateBAccount(PROFILE_CHANGE_ACCOUNT, PROFILE_CHANGE_ACCOUNT_ID),
                    stateBAccount(PROFILE_CHANGE_OTHER, "d4".repeat(32)),
                ),
            activeAccountRef = PROFILE_CHANGE_ACCOUNT,
            initialMarmotRuntime = AppMarmotRuntime("test", native()),
        )

    /** Every attempt the confirmed change makes, for the account that confirmed it. */
    val allSent =
        when (change) {
            ProfileGroupChangeKind.Add ->
                listOf(
                    PROFILE_CHANGE_ACCOUNT to PROFILE_CHANGE_GROUP_A,
                    PROFILE_CHANGE_ACCOUNT to PROFILE_CHANGE_GROUP_B,
                )
            ProfileGroupChangeKind.Promote -> listOf(PROFILE_CHANGE_ACCOUNT to PROFILE_CHANGE_GROUP_A)
        }
    private val scope = CoroutineScope(Job() + Dispatchers.Main)
    val questions = MountedQuestions(state)
    var promotion: Deferred<TransientNotice?>? = null
        private set

    /** Starts the waiting profile change behind [release]. */
    suspend fun start() {
        holdLock(release)
        if (change == ProfileGroupChangeKind.Add) {
            assertTrue(
                state.startProfileGroupInvites(
                    PROFILE_CHANGE_PERSON,
                    "Alex",
                    listOf(PROFILE_CHANGE_TARGET_A, PROFILE_CHANGE_TARGET_B),
                ),
            )
            awaitIdle {
                val operation = state.profileGroupInvites.state.value
                operation?.groups?.first()?.result == ProfileGroupInviteResult.Adding
            }
        } else {
            promotion =
                scope.async(start = CoroutineStart.UNDISPATCHED) {
                    state.promoteProfileInGroup(
                        PROFILE_CHANGE_PERSON,
                        PROFILE_CHANGE_GROUP_A,
                        PROFILE_CHANGE_TARGET_A.title,
                    )
                }
        }
    }

    /** Holds group A's lock until [release] completes, as another change to that group does. */
    suspend fun holdLock(release: CompletableDeferred<Unit> = CompletableDeferred()): CompletableDeferred<Unit> {
        val held = CompletableDeferred<Unit>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            state.withGroupCommitLock(PROFILE_CHANGE_ACCOUNT, PROFILE_CHANGE_GROUP_A) {
                held.complete(Unit)
                release.await()
            }
        }
        held.await()
        return release
    }

    /** Checks that a new question opens before anything is acknowledged, and that continuing sends group A once. */
    suspend fun assertAskedAgainThenSentOnce() {
        val again = openQuestion()
        assertEquals(0, acknowledgements.size)
        assertEquals(List(2) { PROFILE_CHANGE_ACCOUNT to PROFILE_CHANGE_GROUP_A }, sent.toList())
        failure = null
        again.answer(proceed = true)
        finish()
        assertEquals(List(2) { PROFILE_CHANGE_ACCOUNT to PROFILE_CHANGE_GROUP_A } + allSent, sent.toList())
        assertEquals(1, acknowledgements.size)
        assertNull(state.toast)
    }

    /** Opens the lock and waits until MDK's question about group A is on screen. */
    suspend fun openQuestion(): GroupChangeConfirmation {
        release.complete(Unit)
        awaitIdle { state.groupChangeConfirmations.pending != null }
        questions.awaitButton(R.string.group_change_wait)
        return checkNotNull(state.groupChangeConfirmations.pending)
    }

    /** Starts a sign-out of the change's account that runs until the result completes. */
    fun beginTeardown(): CompletableDeferred<Unit> {
        val ended = CompletableDeferred<Unit>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            state.accountSession.teardownSuppression.suppressing(PROFILE_CHANGE_ACCOUNT) { ended.await() }
        }
        return ended
    }

    /** Shows that a sign-out or wipe runs, by [flag], until the result completes. */
    fun holdTeardownFlag(flag: WhiteNoiseAppState.(running: Boolean) -> Unit) = state.holdTeardownFlag(scope, flag)

    /** Starts an addition of its own for the other account, now in view. */
    fun startForOther() {
        assertTrue(state.startProfileGroupInvites(PROFILE_CHANGE_PERSON, "Alex", listOf(PROFILE_CHANGE_TARGET_B)))
    }

    /**
     * Opens the lock and waits for the change to end. A strip whose account or runtime is gone counts as no longer
     * running before its work has stopped, so this waits for the strip itself and then lets the rest run out.
     */
    suspend fun finish() {
        release.complete(Unit)
        awaitIdle {
            promotion?.isCompleted != false &&
                state.profileGroupInvites.state.value
                    ?.isTerminal != false
        }
        settle()
    }

    /** Advances Robolectric main-looper work for several polls so posted state updates settle. */
    suspend fun settle() = repeat(PROFILE_CHANGE_SETTLE_POLLS) { idle() }

    /** Cancels test coroutines and tears down the mounted confirmation dialog host. */
    fun close() {
        scope.cancel()
        questions.close()
    }

    /** The test thread is Robolectric's main thread, whose looper and clock only advance between these polls. */
    suspend fun awaitIdle(done: () -> Boolean) = withTimeout(PROFILE_CHANGE_TIMEOUT_MILLIS) { while (!done()) idle() }

    /** Flushes snapshots, advances Robolectric's main looper, and draws one dialog frame. */
    suspend fun idle() {
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(PROFILE_CHANGE_POLL_MILLIS, TimeUnit.MILLISECONDS)
        questions.drawFrame()
        delay(PROFILE_CHANGE_POLL_MILLIS)
    }

    /** The notice for group A's failure while the other account is in view. */
    fun hiddenFailure(): ToastMessage {
        val title =
            when (change) {
                ProfileGroupChangeKind.Add -> R.string.toast_couldnt_add_members
                ProfileGroupChangeKind.Promote -> R.string.toast_couldnt_update_admin
            }
        val names = listOf(PROFILE_CHANGE_TARGET_A.title, state.accountDisplayNameCached(PROFILE_CHANGE_ACCOUNT_ID))
        return ToastMessage(
            title = AppText.Resource(title),
            detail = AppText.Resource(R.string.toast_member_change_check_group, names),
        )
    }

    /** Builds a proxy native runtime recording sent profile changes and returning the configured disposition. */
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
                "groupDetails" -> {
                    onReadback()
                    error("Group details unavailable")
                }
                "acknowledgeGroupCatchingUp" -> acknowledgements.add(args[1] as String)
                "inviteMembersDetailed", "promoteAdminDetailed" -> {
                    val group = args[1] as String
                    sent += (args[0] as String) to group
                    onSent()
                    val refusal = failure?.takeIf { group == PROFILE_CHANGE_GROUP_A }
                    val sentResult =
                        testGroupMutationResult(
                            listOf(PROFILE_CHANGE_ACCOUNT_ID, PROFILE_CHANGE_PERSON),
                            listOf(PROFILE_CHANGE_ACCOUNT_ID),
                        )
                    val result =
                        sentResult.copy(summary = sentResult.summary.copy(acceptDisposition = disposition))
                    when {
                        refusal != null -> failSuspendedNativeCall(arguments, refusal)
                        name == "promoteAdminDetailed" -> result
                        else -> result.asTestInviteResult(listOf(PROFILE_CHANGE_PERSON))
                    }
                }
                else -> error("Unexpected native call: $name")
            }
        } as MarmotInterface
}
