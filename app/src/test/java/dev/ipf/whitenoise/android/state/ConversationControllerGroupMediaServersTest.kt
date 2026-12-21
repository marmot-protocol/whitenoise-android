package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.Collections
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationControllerGroupMediaServersTest {
    /** Sends exact endpoints (preserving custom locatorKind) and updates local group state optimistically. */
    @Test
    fun successSendsExactEndpointsPreservingLocatorKindsAndUpdatesOptimistically() =
        runTest {
            val captured =
                Collections.synchronizedList(mutableListOf<Triple<String, String, List<AppBlobEndpointFfi>>>())
            val state =
                appState(
                    scripted { name, arguments ->
                        when (name) {
                            "groupCommitDelivery" -> null
                            "replaceEncryptedMediaBlobEndpoints" -> {
                                @Suppress("UNCHECKED_CAST")
                                captured +=
                                    Triple(
                                        arguments?.get(0) as String,
                                        arguments[1] as String,
                                        arguments[2] as List<AppBlobEndpointFfi>,
                                    )
                                SUMMARY
                            }
                            else -> error("Unexpected native method: $name")
                        }
                    },
                )
            val controller = ConversationController(state, conversationTimelineTestGroup())
            val target =
                listOf(
                    AppBlobEndpointFfi("blossom-v1", "https://media.example"),
                    AppBlobEndpointFfi("custom-blob-v1", "https://custom.example"),
                )

            assertTrue(controller.replaceGroupMediaServers(target))
            assertEquals(1, captured.size)
            assertEquals(Triple(ACCOUNT, GROUP, target), captured.single())
            assertEquals(target, controller.group.encryptedMedia.defaultBlobEndpoints)
            assertEquals(listOf("blossom-v1", "custom-blob-v1"), controller.group.encryptedMedia.allowedLocatorKinds)
            assertNull(controller.lastMutationError)
        }

    /** Maps InvalidMediaReference to the user-safe refusal string without leaking raw diagnostics. */
    @Test
    fun invalidMediaReferenceReportsRefusedDetailWithoutLeakingDiagnostics() =
        runTest {
            val secretDiagnostic = "unsafe host https://127.0.0.1/?secret=token"
            val state =
                appState(
                    scripted { name, arguments ->
                        when (name) {
                            "groupCommitDelivery" -> null
                            "replaceEncryptedMediaBlobEndpoints" ->
                                failSuspendedNativeCall(
                                    arguments,
                                    MarmotKitException.InvalidMediaReference(secretDiagnostic),
                                )
                            else -> error("Unexpected native method: $name")
                        }
                    },
                )
            val initialGroup = conversationTimelineTestGroup()
            val controller = ConversationController(state, initialGroup)
            val before = controller.group.encryptedMedia

            assertFalse(
                controller.replaceGroupMediaServers(listOf(AppBlobEndpointFfi("blossom-v1", "https://bad.example"))),
            )
            assertEquals(before, controller.group.encryptedMedia)
            val failure = controller.lastMutationError
            assertNotNull(failure)
            assertEquals(AppText.Resource(R.string.group_media_servers_refused), failure?.message)
            assertFalse(failure.toString().contains(secretDiagnostic))
        }

    /** Leaves group state unchanged and records an error on NotAdmin refusal. */
    @Test
    fun notAdminRefusalReturnsFalseAndLeavesGroupUnchanged() =
        runTest {
            val state =
                appState(
                    scripted { name, arguments ->
                        when (name) {
                            "groupCommitDelivery" -> null
                            "replaceEncryptedMediaBlobEndpoints" ->
                                failSuspendedNativeCall(
                                    arguments,
                                    MarmotKitException.NotAdmin(GROUP, ConversationTimelineTestIds.ACCOUNT_ID),
                                )
                            else -> error("Unexpected native method: $name")
                        }
                    },
                )
            val controller = ConversationController(state, conversationTimelineTestGroup())
            val before = controller.group.encryptedMedia

            assertFalse(
                controller.replaceGroupMediaServers(listOf(AppBlobEndpointFfi("blossom-v1", "https://media.example"))),
            )
            assertEquals(before, controller.group.encryptedMedia)
            assertNotNull(controller.lastMutationError)
        }

    /** Routes GroupCatchingUp through runGroupChange confirmation, acknowledgement, and single retry. */
    @Test
    fun groupCatchingUpAcknowledgesAndRetriesOnceThroughRunGroupChange() =
        runBlocking {
            val calls = Collections.synchronizedList(mutableListOf<String>())
            val state =
                appState(
                    scripted { name, arguments ->
                        calls += name
                        when (name) {
                            "groupCommitDelivery" -> null
                            "acknowledgeGroupCatchingUp" -> true
                            "replaceEncryptedMediaBlobEndpoints" ->
                                if (calls.count { it == name } == 1) {
                                    failSuspendedNativeCall(arguments, MarmotKitException.GroupCatchingUp(GROUP))
                                } else {
                                    SUMMARY
                                }
                            else -> error("Unexpected native method: $name")
                        }
                    },
                )
            val controller = ConversationController(state, conversationTimelineTestGroup())
            val target = listOf(AppBlobEndpointFfi("blossom-v1", "https://retry.example"))

            val result =
                CoroutineScope(Job() + Dispatchers.Default).async {
                    controller.replaceGroupMediaServers(target)
                }
            awaitWithMainLooper { state.groupChangeConfirmations.pending != null || result.isCompleted }
            check(!result.isCompleted) { "finished without asking: ${controller.lastMutationError}" }
            checkNotNull(state.groupChangeConfirmations.pending).answer(proceed = true)
            awaitWithMainLooper { result.isCompleted }

            assertTrue(result.await())
            assertEquals(2, calls.count { it == "replaceEncryptedMediaBlobEndpoints" })
            assertEquals(1, calls.count { it == "acknowledgeGroupCatchingUp" })
            assertEquals(target, controller.group.encryptedMedia.defaultBlobEndpoints)
        }

    /** Never clobbers newer authoritative subscription state with an older optimistic copy. */
    @Test
    fun newerAuthoritativeSubscriptionStateIsNotClobberedByLateOptimisticCopy() =
        runTest {
            val ioDispatcher = QueuedIoDispatcher()
            val state =
                appState(
                    scripted { name, _ ->
                        when (name) {
                            "groupCommitDelivery" -> null
                            "replaceEncryptedMediaBlobEndpoints" -> SUMMARY
                            else -> error("Unexpected native method: $name")
                        }
                    },
                    ioDispatcher = ioDispatcher,
                )
            val controller = ConversationController(state, conversationTimelineTestGroup())
            val requested = listOf(AppBlobEndpointFfi("blossom-v1", "https://requested.example"))
            val authoritative = listOf(AppBlobEndpointFfi("blossom-v1", "https://authoritative.example/"))

            val job = async { controller.replaceGroupMediaServers(requested) }
            runCurrent()

            // Authoritative group-state subscription arrives while commit is queued/in-flight.
            controller.group =
                controller.group.copy(
                    encryptedMedia = controller.group.encryptedMedia.copy(defaultBlobEndpoints = authoritative),
                )
            controller.mutationPresentation.authoritativeGroupApplied()

            ioDispatcher.runQueued()
            runCurrent()

            assertTrue(job.await())
            assertEquals(authoritative, controller.group.encryptedMedia.defaultBlobEndpoints)
        }

    /** Suppresses optimistic writes and success return if group or active account changes mid-flight. */
    @Test
    fun groupOrAccountSwitchMidFlightSkipsOptimisticUpdateAndSuppressesSuccess() =
        runTest {
            val ioDispatcher = QueuedIoDispatcher()
            val state =
                appState(
                    scripted { name, _ ->
                        when (name) {
                            "groupCommitDelivery" -> null
                            "replaceEncryptedMediaBlobEndpoints" -> SUMMARY
                            else -> error("Unexpected native method: $name")
                        }
                    },
                    ioDispatcher = ioDispatcher,
                )
            val controller = ConversationController(state, conversationTimelineTestGroup())
            val otherEndpoints = listOf(AppBlobEndpointFfi("blossom-v1", "https://other-group.example"))
            val otherGroup =
                conversationTimelineTestGroup().copy(
                    groupIdHex = "cd".repeat(32),
                    encryptedMedia = controller.group.encryptedMedia.copy(defaultBlobEndpoints = otherEndpoints),
                )

            val job =
                async {
                    controller.replaceGroupMediaServers(listOf(AppBlobEndpointFfi("blossom-v1", "https://new.example")))
                }
            runCurrent()
            controller.group = otherGroup
            ioDispatcher.runQueued()
            runCurrent()

            assertFalse("group switch must suppress success callback", job.await())
            assertEquals(otherEndpoints, controller.group.encryptedMedia.defaultBlobEndpoints)

            // Account switch also suppresses success and optimistic writes.
            val controller2 = ConversationController(state, conversationTimelineTestGroup())
            val originalEndpoints = controller2.group.encryptedMedia.defaultBlobEndpoints
            val job2 =
                async {
                    controller2.replaceGroupMediaServers(
                        listOf(AppBlobEndpointFfi("blossom-v1", "https://new2.example")),
                    )
                }
            runCurrent()
            state.replaceActiveAccountForTest("other-account")
            ioDispatcher.runQueued()
            runCurrent()

            assertFalse("account switch must suppress success callback", job2.await())
            assertEquals(originalEndpoints, controller2.group.encryptedMedia.defaultBlobEndpoints)
        }

    /** Simultaneous sign-out (null active account) fails closed against the captured account. */
    @Test
    fun signOutMidFlightSuppressesOptimisticUpdateAndSuccess() =
        runTest {
            val ioDispatcher = QueuedIoDispatcher()
            val state =
                appState(
                    scripted { name, _ ->
                        when (name) {
                            "groupCommitDelivery" -> null
                            "replaceEncryptedMediaBlobEndpoints" -> SUMMARY
                            else -> error("Unexpected native method: $name")
                        }
                    },
                    ioDispatcher = ioDispatcher,
                )
            val controller = ConversationController(state, conversationTimelineTestGroup())
            val original = controller.group.encryptedMedia.defaultBlobEndpoints
            val job =
                async {
                    controller.replaceGroupMediaServers(
                        listOf(AppBlobEndpointFfi("blossom-v1", "https://new3.example")),
                    )
                }
            runCurrent()
            state.replaceActiveAccountForTest(null)
            ioDispatcher.runQueued()
            runCurrent()

            assertFalse("sign-out must suppress success callback", job.await())
            assertEquals(original, controller.group.encryptedMedia.defaultBlobEndpoints)
        }

    /** Switching account, group, or runtimeGeneration while waiting on the commit lock skips native commit. */
    @Test
    fun ownerChangeWhileWaitingOnGroupCommitLockSkipsNativeCommit() =
        runTest {
            assertCommitLockOwnerChangeSkipsNative { state, _ -> state.replaceActiveAccountForTest("other-account") }
            assertCommitLockOwnerChangeSkipsNative { _, controller ->
                controller.group = conversationTimelineTestGroup().copy(groupIdHex = "ef".repeat(32))
            }
            assertCommitLockOwnerChangeSkipsNative { state, _ -> state.advanceRuntimeGenerationForTest() }
        }

    /** Holds the group commit lock, applies [mutateOwner], releases the lock, and verifies zero native writes. */
    private suspend fun kotlinx.coroutines.test.TestScope.assertCommitLockOwnerChangeSkipsNative(
        mutateOwner: (WhiteNoiseAppState, ConversationController) -> Unit,
    ) {
        var writes = 0
        val state =
            appState(
                scripted { name, _ ->
                    when (name) {
                        "groupCommitDelivery" -> null
                        "replaceEncryptedMediaBlobEndpoints" -> {
                            writes++
                            SUMMARY
                        }
                        else -> error("Unexpected native method: $name")
                    }
                },
            )
        val controller = ConversationController(state, conversationTimelineTestGroup())
        val original = controller.group.encryptedMedia
        val releaseLock = CompletableDeferred<Unit>()
        val holder = launch { state.withGroupCommitLock(ACCOUNT, GROUP) { releaseLock.await() } }
        runCurrent()

        val result =
            async {
                controller.replaceGroupMediaServers(
                    listOf(AppBlobEndpointFfi("blossom-v1", "https://stale.example")),
                )
            }
        runCurrent()
        assertFalse(result.isCompleted)

        mutateOwner(state, controller)
        releaseLock.complete(Unit)
        holder.join()

        assertFalse(result.await())
        assertEquals(0, writes)
        assertNull(controller.lastMutationError)
        if (controller.group.groupIdHex == GROUP) {
            assertEquals(original, controller.group.encryptedMedia)
        }
    }

    /** Pumps Robolectric's main looper until [done] returns true or the timeout expires. */
    private suspend fun awaitWithMainLooper(done: () -> Boolean) {
        withTimeout(TIMEOUT_MILLIS) {
            while (!done()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(POLL_MILLIS)
            }
        }
    }

    /** Builds a dynamic proxy runtime dispatching FFI method names to [answer]. */
    private fun scripted(answer: (String, Array<out Any?>?) -> Any?): MarmotInterface =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            proxy,
            method,
            arguments,
            ->
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "media-servers-test-native"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> answer(name, arguments)
            }
        } as MarmotInterface

    private class QueuedIoDispatcher : CoroutineDispatcher() {
        private val queued = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queued.addLast(block)
        }

        /** Runs all queued IO tasks synchronously on the caller thread. */
        fun runQueued() {
            while (queued.isNotEmpty()) queued.removeFirst().run()
        }
    }

    /** Creates a test [WhiteNoiseAppState] wired to [runtime] and [ioDispatcher]. */
    private fun appState(
        runtime: MarmotInterface,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { ConversationTimelineTestIds.ACCOUNT_ID },
            accounts = listOf(stateBAccount(ACCOUNT, ConversationTimelineTestIds.ACCOUNT_ID)),
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime = AppMarmotRuntime("test", runtime),
            marmotIoDispatcher = ioDispatcher,
            marmotTransferDispatcher = ioDispatcher,
        )

    /** Switches the active account ref via reflection for mid-flight ownership tests. */
    private fun WhiteNoiseAppState.replaceActiveAccountForTest(accountRef: String?) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setActiveAccountRef", String::class.java)
            .apply { isAccessible = true }
            .invoke(this, accountRef)
    }

    /** Advances runtimeGeneration via reflection for pre-commit runtime-switch ownership tests. */
    private fun WhiteNoiseAppState.advanceRuntimeGenerationForTest() {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setRuntimeGeneration", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(this, runtimeGeneration + 1)
    }

    private companion object {
        const val ACCOUNT = "personal"
        const val TIMEOUT_MILLIS = 5_000L
        const val POLL_MILLIS = 10L
        val GROUP = ConversationTimelineTestIds.GROUP_ID
        val SUMMARY =
            SendSummaryFfi(
                1u,
                listOf("aa".repeat(32)),
                SendAcceptDispositionFfi.PUBLISHED,
                SendMaintenanceDispositionFfi.READY,
            )
    }
}
