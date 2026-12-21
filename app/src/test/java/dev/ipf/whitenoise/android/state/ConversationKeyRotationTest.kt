package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume

/** Exercises MDK scheduling through the real controller's mutation and publication fences. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationKeyRotationTest {
    private val calls = mutableListOf<List<Any?>>()
    private var reply: (Array<out Any?>) -> Any? = { "private-obligation-id" }
    private lateinit var state: WhiteNoiseAppState
    private lateinit var controller: ConversationController

    /** Stops controller-owned work when the test ends. */
    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.onCleared()
    }

    /** MDK receives only the bound account and chat; the obligation identifier never becomes user copy. */
    @Test
    fun successSchedulesOnceAndPresentsScopedConfirmation() =
        runTest {
            open()
            assertTrue(controller.rotateEncryptionKeys())
            assertEquals(listOf(listOf(ACCOUNT, ConversationTimelineTestIds.GROUP_ID)), calls)
            assertNull(controller.lastMutationError)
            assertEquals(AppText.Resource(R.string.toast_key_rotation_scheduled), state.transientNotice?.title)
            assertNull(state.toast)
            assertEquals(
                ConversationNoticeDestination(ACCOUNT, ConversationTimelineTestIds.GROUP_ID),
                state.transientNotice?.conversation,
            )
        }

    /** Unknown-group refusals remain a generic retry on the owning controller. */
    @Test
    fun unknownGroupRefusalHasNoSuccessNotice() =
        runTest {
            open()
            reply = { failSuspendedNativeCall(it, MarmotKitException.UnknownGroup("private-group-id")) }
            assertRefusal()
        }

    /** Native runtime diagnostics never replace the safe user-facing retry detail. */
    @Test
    fun runtimeRefusalDoesNotExposePrivateDiagnostics() =
        runTest {
            open()
            reply = { failSuspendedNativeCall(it, MarmotKitException.Runtime("private-group-id secret endpoint")) }
            assertRefusal()
        }

    /** Each stale owner is rejected before scheduling, including a disposed chat controller. */
    @Test
    fun ownerChangesBeforeCallNeverReachMdk() =
        runTest {
            for (change in OwnerChange.entries) {
                open()
                changeOwner(change)
                assertFalse(change.name, controller.rotateEncryptionKeys())
                assertTrue(change.name, calls.isEmpty())
                assertNull(state.transientNotice)
                assertNull(state.toast)
            }
        }

    /** Already accepted scheduling cannot display a notice on a replacement account, runtime, or chat. */
    @Test
    fun ownerChangesDuringSchedulingSuppressSuccessFeedback() =
        runTest {
            for (change in OwnerChange.entries) {
                open()
                reply = {
                    changeOwner(change)
                    "private-obligation-id"
                }
                assertTrue(controller.rotateEncryptionKeys())
                assertEquals(1, calls.size)
                assertNull(state.transientNotice)
                assertNull(state.toast)
                assertNull(controller.lastMutationError)
            }
        }

    /** A late rejection cannot leak a prior chat's failure into a replacement owner. */
    @Test
    fun ownerChangesDuringSchedulingSuppressFailureFeedback() =
        runTest {
            for (change in OwnerChange.entries) {
                open()
                reply = {
                    changeOwner(change)
                    failSuspendedNativeCall(it, MarmotKitException.Runtime("private previous owner"))
                }
                assertFalse(controller.rotateEncryptionKeys())
                assertNull(controller.lastMutationError)
                assertNull(state.toast)
                assertNull(state.transientNotice)
            }
        }

    /** Owner change between launch and IO dispatch returns false cleanly without cancellation or MDK calls. */
    @Test
    fun ownerChangesBeforeIoDispatchReturnsFalseWithoutMdkCall() =
        runTest {
            for (change in OwnerChange.entries) {
                open()
                val pending =
                    async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        controller.rotateEncryptionKeys()
                    }
                changeOwner(change)
                assertFalse(change.name, pending.await())
                assertTrue(change.name, calls.isEmpty())
                assertNull(state.transientNotice)
                assertNull(state.toast)
                assertNull(controller.lastMutationError)
                assertFalse(controller.mutationInFlight)
            }
        }

    /** A rejected call from a stale or ineligible callback keeps any existing inline error intact. */
    @Test
    fun ineligibleCallPreservesExistingLastMutationError() =
        runTest {
            open()
            reply = { failSuspendedNativeCall(it, MarmotKitException.Runtime("prior error")) }
            assertRefusal()
            val existingError = controller.lastMutationError
            controller.applyGroupStateForTest(controller.group.copy(leaveRequestPending = true))
            assertFalse(controller.rotateEncryptionKeys())
            assertEquals(existingError, controller.lastMutationError)
            assertEquals(1, calls.size)
        }

    /** Leave and retirement fences prevent scheduling even if the UI callback was captured earlier. */
    @Test
    fun ineligibleLifecycleNeverReachesMdk() =
        runTest {
            open()
            controller.applyGroupStateForTest(controller.group.copy(leaveRequestPending = true))
            assertFalse(controller.rotateEncryptionKeys())
            controller.applyGroupStateForTest(controller.group.copy(leaveRequestPending = false, reinitialized = true))
            assertFalse(controller.rotateEncryptionKeys())
            assertTrue(calls.isEmpty())
        }

    /** The shared mutation slot refuses a second tap while the native suspend call is pending. */
    @Test
    fun overlappingRotationCallsScheduleOnlyOnce() =
        runTest {
            open()
            lateinit var pending: Continuation<Any?>
            reply = {
                @Suppress("UNCHECKED_CAST")
                pending = it.last() as Continuation<Any?>
                COROUTINE_SUSPENDED
            }
            val first = async { controller.rotateEncryptionKeys() }
            runCurrent()
            assertTrue(controller.mutationInFlight)
            assertFalse(controller.rotateEncryptionKeys())
            assertEquals(1, calls.size)
            pending.resume("private-obligation-id")
            assertTrue(first.await())
            assertFalse(controller.mutationInFlight)
        }

    /** Cancellation remains cancellation and releases the shared mutation slot without failure copy. */
    @Test
    fun cancellationReleasesMutationSlotWithoutNotice() =
        runTest {
            open()
            reply = { failSuspendedNativeCall(it, CancellationException("cancelled")) }
            val failure = runCatching { controller.rotateEncryptionKeys() }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertFalse(controller.mutationInFlight)
            assertNull(controller.lastMutationError)
            assertNull(state.toast)
            assertNull(state.transientNotice)
        }

    /** Verifies the generic inline and app-level error paths share safe copy. */
    private suspend fun assertRefusal() {
        assertFalse(controller.rotateEncryptionKeys())
        assertEquals(AppText.Resource(R.string.error_try_again), controller.lastMutationError?.message)
        assertEquals(AppText.Resource(R.string.toast_couldnt_schedule_key_rotation), state.toast?.title)
        assertEquals(AppText.Resource(R.string.error_try_again), state.toast?.detail)
        assertNull(state.transientNotice)
        assertFalse(controller.mutationInFlight)
    }

    /** Uses a verified roster and a controlled IO dispatcher without opening relays or subscriptions. */
    private suspend fun TestScope.open() {
        if (::controller.isInitialized) controller.onCleared()
        calls.clear()
        reply = { "private-obligation-id" }
        val native =
            ConversationActionFixtures.native { name, args ->
                check(name == "scheduleGroupSelfUpdate") { "Unexpected runtime call $name" }
                calls += args.filterNot { it is Continuation<*> }
                reply(args)
            }
        state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { ConversationTimelineTestIds.ACCOUNT_ID },
                accounts =
                    listOf(
                        AccountSummaryFfi(
                            ACCOUNT,
                            ConversationTimelineTestIds.ACCOUNT_ID,
                            true,
                            false,
                            false,
                            true,
                            false,
                        ),
                    ),
                activeAccountRef = ACCOUNT,
                initialMarmotRuntime = AppMarmotRuntime("rotation-test", native),
                marmotIoDispatcher = StandardTestDispatcher(testScheduler),
            )
        controller =
            ConversationController(
                state,
                conversationTimelineTestGroup(),
                conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            )
        controller.retryMembers()
        assertTrue(controller.isSelfMember)
        assertTrue(controller.membersVerified)
        assertTrue(controller.canRotateEncryptionKeys)
    }

    /** Applies the three independent owner fences without starting another native runtime. */
    private fun changeOwner(change: OwnerChange) {
        when (change) {
            OwnerChange.Account -> state.replaceActiveAccountForTest("replacement-account")
            OwnerChange.Runtime -> replaceConversationTestRuntimeOwner(state)
            OwnerChange.Chat -> controller.onCleared()
        }
    }

    private enum class OwnerChange { Account, Runtime, Chat }

    private companion object {
        val ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
    }
}
