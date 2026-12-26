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
import kotlinx.coroutines.cancel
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Verifies profile invite failures resolve private nicknames under the confirming account after a switch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileGroupInviteNicknameTest {
    /** A profile invite failing while another account is active uses the confirming account's private nickname. */
    @Test
    fun inviteFailureAfterSwitchUsesConfirmingAccountNickname() =
        runBlocking {
            val state =
                WhiteNoiseAppState(
                    context = ApplicationProvider.getApplicationContext(),
                    draftStore = DraftStore(StateBNoDrafts),
                    accountIdHexResolver = { ACCOUNT_ID },
                    accounts = listOf(stateBAccount(ACCOUNT, ACCOUNT_ID), stateBAccount(OTHER, "d4".repeat(32))),
                    activeAccountRef = ACCOUNT,
                    initialMarmotRuntime = AppMarmotRuntime("test", failingInviteNative()),
                )
            val scope = CoroutineScope(Job() + Dispatchers.Main)
            val release = CompletableDeferred<Unit>()
            val held = CompletableDeferred<Unit>()
            try {
                withTimeout(TIMEOUT_MILLIS) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        state.withGroupCommitLock(ACCOUNT, GROUP_A) {
                            held.complete(Unit)
                            release.await()
                        }
                    }
                    held.await()
                    state.setContactNickname(PERSON, "Confirming Nick")
                    assertTrue(
                        state.startProfileGroupInvites(
                            PERSON,
                            "Alex",
                            listOf(ProfileGroupInviteTarget(GROUP_A, "Group A")),
                        ),
                    )
                    state.switchTo(OTHER)
                    state.setContactNickname(PERSON, "Other Nick")
                    release.complete(Unit)
                    while (state.profileGroupInvites.state.value
                            ?.isTerminal != true
                    ) {
                        Snapshot.sendApplyNotifications()
                        shadowOf(Looper.getMainLooper()).idleFor(10L, TimeUnit.MILLISECONDS)
                        delay(10L)
                    }
                    state.switchTo(ACCOUNT)
                    val operation = checkNotNull(state.profileGroupInvites.state.value)
                    val failed = operation.groups.first().result as ProfileGroupInviteResult.Failed
                    val rendered = failed.error.message.resolve(ApplicationProvider.getApplicationContext())
                    assertTrue("expected confirming nickname in: $rendered", rendered.contains("Confirming Nick"))
                    assertFalse("must not leak active nickname in: $rendered", rendered.contains("Other Nick"))
                }
            } finally {
                release.complete(Unit)
                scope.cancel()
            }
        }

    /** A first group failing out of view still reports its hidden failure after switching back before group B ends. */
    @Test
    fun firstGroupFailingOutOfViewStillReportsHiddenFailureAfterSwitchingBackBeforeSecondFinishes() =
        runBlocking {
            val state = testAppState(failingFirstGroupNative())
            val scope = CoroutineScope(Job() + Dispatchers.Main)
            val releaseA = CompletableDeferred<Unit>()
            val releaseB = CompletableDeferred<Unit>()
            try {
                withTimeout(TIMEOUT_MILLIS) {
                    holdLock(scope, state, GROUP_A, releaseA)
                    holdLock(scope, state, GROUP_B, releaseB)
                    val targets =
                        listOf(
                            ProfileGroupInviteTarget(GROUP_A, "Group A"),
                            ProfileGroupInviteTarget(GROUP_B, "Group B"),
                        )
                    assertTrue(state.startProfileGroupInvites(PERSON, "Alex", targets))
                    state.switchTo(OTHER)
                    releaseA.complete(Unit)
                    awaitMainCondition {
                        state.profileGroupInvites.state.value
                            ?.groups
                            ?.first()
                            ?.result is ProfileGroupInviteResult.Failed
                    }
                    state.switchTo(ACCOUNT)
                    releaseB.complete(Unit)
                    awaitMainCondition {
                        state.profileGroupInvites.state.value
                            ?.isTerminal == true
                    }
                    assertEquals(AppText.Resource(R.string.toast_couldnt_add_members), state.toast?.title)
                }
            } finally {
                releaseA.complete(Unit)
                releaseB.complete(Unit)
                scope.cancel()
            }
        }

    /** Retrying after a hidden failure does not repeat the old failure snackbar on success. */
    @Test
    fun successfulRetryAfterHiddenFailureDoesNotRepeatOldFailureNotice() =
        runBlocking {
            val failFirst = AtomicBoolean(true)
            val state = testAppState(failingFirstGroupNative(failOnce = failFirst))
            val scope = CoroutineScope(Job() + Dispatchers.Main)
            val releaseA = CompletableDeferred<Unit>()
            try {
                withTimeout(TIMEOUT_MILLIS) {
                    holdLock(scope, state, GROUP_A, releaseA)
                    val targets = listOf(ProfileGroupInviteTarget(GROUP_A, "Group A"))
                    assertTrue(state.startProfileGroupInvites(PERSON, "Alex", targets))
                    state.switchTo(OTHER)
                    releaseA.complete(Unit)
                    awaitMainCondition {
                        state.profileGroupInvites.state.value
                            ?.isTerminal == true
                    }
                    assertEquals(AppText.Resource(R.string.toast_couldnt_add_members), state.toast?.title)
                    state.toast?.let(state::clearToast)
                    state.switchTo(ACCOUNT)
                    assertTrue(state.profileGroupInvites.retry())
                    awaitMainCondition {
                        state.profileGroupInvites.state.value
                            ?.isTerminal == true
                    }
                    assertNull("a successful retry must not repeat the previous attempt's hidden failure", state.toast)
                }
            } finally {
                releaseA.complete(Unit)
                scope.cancel()
            }
        }

    /** Builds a two-account app state backed by [native]. */
    private fun testAppState(native: MarmotInterface): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(stateBAccount(ACCOUNT, ACCOUNT_ID), stateBAccount(OTHER, "d4".repeat(32))),
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime = AppMarmotRuntime("test", native),
        )

    /** Acquires [groupId]'s commit lock on [scope] until [release] completes. */
    private suspend fun holdLock(
        scope: CoroutineScope,
        state: WhiteNoiseAppState,
        groupId: String,
        release: CompletableDeferred<Unit>,
    ) {
        val held = CompletableDeferred<Unit>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            state.withGroupCommitLock(ACCOUNT, groupId) {
                held.complete(Unit)
                release.await()
            }
        }
        held.await()
    }

    /** Pumps Compose snapshots and the Robolectric main looper until [condition] holds. */
    private suspend fun awaitMainCondition(condition: () -> Boolean) {
        while (!condition()) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(10L, TimeUnit.MILLISECONDS)
            delay(10L)
        }
    }

    /** Native stub that fails group A (optionally once via [failOnce]) and accepts group B. */
    private fun failingFirstGroupNative(failOnce: AtomicBoolean? = null): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            val args = arguments.orEmpty()
            when (method.name.substringBefore('-')) {
                "equals" -> proxy === args.first()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "ProfileGroupInviteTwoGroupRuntime"
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "groupCommitDelivery" -> null
                "inviteMembersDetailed" -> {
                    val groupId = args[1] as String
                    val shouldFail = groupId == GROUP_A && (failOnce == null || failOnce.compareAndSet(true, false))
                    if (shouldFail) {
                        failSuspendedNativeCall(arguments, MarmotKitException.InvalidKeyPackageEvent("bad key"))
                    } else {
                        testGroupMutationResult(
                            listOf(ACCOUNT, PERSON),
                            listOf(ACCOUNT),
                            ACCOUNT,
                            ACCOUNT,
                        )
                    }
                }
                else -> error("Unexpected native call: ${method.name}")
            }
        } as MarmotInterface

    /** Native stub that fails invite dispatch with an invalid key package error. */
    private fun failingInviteNative(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            val args = arguments.orEmpty()
            when (method.name.substringBefore('-')) {
                "equals" -> proxy === args.first()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "ProfileGroupInviteNicknameRuntime"
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "groupCommitDelivery" -> null
                "inviteMembersDetailed" ->
                    failSuspendedNativeCall(arguments, MarmotKitException.InvalidKeyPackageEvent("bad key package"))
                else -> error("Unexpected native call: ${method.name}")
            }
        } as MarmotInterface

    private companion object {
        const val ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
        val ACCOUNT_ID = ConversationTimelineTestIds.ACCOUNT_ID
        const val OTHER = "other-account"
        const val TIMEOUT_MILLIS = 15_000L
        val PERSON = "e3".repeat(32)
        val GROUP_A = "a1".repeat(32)
        val GROUP_B = "b2".repeat(32)
    }
}
