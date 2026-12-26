package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesBlockFfi
import dev.ipf.marmotkit.AccountDevicesBlockerFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

/** Readiness can contain member identities. Never publish it for a runtime that was replaced during the read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationAccountDevicesReadinessTest {
    /** The real controller reads MDK's result, then rejects the same result when its runtime changed in flight. */
    @Test
    fun aReadinessResultFromTheReplacedRuntimeDoesNotPublish() =
        runTest {
            var beforeReply: () -> Unit = {}
            withReadinessController(
                read = {
                    beforeReply()
                    blockedReadiness
                },
            ) { controller ->
                val state = controller.appState
                assertEquals(blockedReadiness, controller.readAccountDevicesReadiness())
                val generation = state.runtimeGeneration
                beforeReply = { replaceConversationTestRuntimeOwner(state) }
                assertNull(controller.readAccountDevicesReadiness())
                assertEquals(generation + 1, state.runtimeGeneration)
            }
        }

    /** Leaving and reopening while a read is held joins that read, and newer group states wait for it. */
    @Test
    fun reopeningJoinsTheHeldReadAndKeepsTheLastAnswerOnScreen() =
        runTest {
            val replies = List(3) { CompletableDeferred<AccountDevicesReadinessFfi>() }
            var calls = 0
            withReadinessController(read = { replies[calls++].await() }) { controller ->
                val devices = controller.accountDevices
                repeat(2) { visit(controller) }
                assertEquals(1, calls)
                assertNull(devices.lastAnswer)
                replies[0].complete(blockedReadiness)
                flushReadiness()
                assertEquals(blockedReadiness, devices.currentReadiness)

                repeat(2) {
                    controller.accountDevicesGroupRevision++
                    visit(controller)
                }
                assertEquals(2, calls)
                assertEquals(blockedReadiness, devices.lastAnswer?.readiness)
                assertNull(devices.currentReadiness)

                replies[1].complete(eligibleReadiness)
                flushReadiness()
                assertEquals(3, calls)
                assertEquals(eligibleReadiness, devices.lastAnswer?.readiness)
                assertNull(devices.currentReadiness)

                val enabled = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.ALREADY_ENABLED, null, emptyList())
                replies[2].complete(enabled)
                flushReadiness()
                assertEquals(enabled, devices.currentReadiness)
            }
        }

    /** A finished read never suppresses the next visit's, and a failed one leaves the last answer in place. */
    @Test
    fun everyVisitReadsAgainAndAFailedReadKeepsTheLastAnswer() =
        runTest {
            var calls = 0
            var fail = false
            withReadinessController(
                read = {
                    calls++
                    check(!fail) { "unavailable" }
                    blockedReadiness
                },
            ) { controller ->
                visit(controller)
                fail = true
                visit(controller)
                assertEquals(2, calls)
                assertEquals(blockedReadiness, controller.accountDevices.lastAnswer?.readiness)
                fail = false
                visit(controller)
                assertEquals(3, calls)
            }
        }

    /** A stalled visible visit cannot stop its successor from confirming or offering Retry. */
    @Test
    fun aReopenedVisitConfirmsAfterTheStalledVisibleReadTimesOut() =
        runTest {
            val stalled = CompletableDeferred<AccountDevicesReadinessFfi>()
            val reopened = CompletableDeferred<AccountDevicesReadinessFfi>()
            var calls = 0
            withReadinessController(
                read = {
                    when (++calls) {
                        1 -> eligibleReadiness
                        3 -> reopened.await()
                        else -> stalled.await()
                    }
                },
            ) { controller ->
                val devices = controller.accountDevices
                devices.openVisit()
                visit(controller)
                assertTrue(devices.confirmedForVisit)

                repeat(2) {
                    devices.openVisit()
                    visit(controller)
                }
                assertEquals(2, calls)
                assertEquals(eligibleReadiness, devices.lastAnswer?.readiness)
                assertTrue(!devices.confirmedForVisit)
                advanceTimeBy(5_001)
                flushReadiness()
                assertEquals(3, calls)
                assertTrue(!devices.freshReadFailed)
                reopened.complete(eligibleReadiness)
                flushReadiness()
                assertTrue(devices.confirmedForVisit)

                devices.openVisit()
                visit(controller)
                advanceTimeBy(5_001)
                flushReadiness()
                assertTrue(devices.freshReadFailed)
                assertEquals(eligibleReadiness, devices.lastAnswer?.readiness)
                assertTrue(!devices.confirmedForVisit)
            }
        }

    /** A mutation that settles before observers run still makes the answer out of date for actions. */
    @Test
    fun aMutationThatSettlesInOneFrameRetiresTheCurrentAnswer() =
        runTest {
            withReadinessController(read = { blockedReadiness }) { controller ->
                visit(controller)
                controller.mutationPresentation.runIfIdle(false) { true }
                assertEquals(blockedReadiness, controller.accountDevices.lastAnswer?.readiness)
                assertNull(controller.accountDevices.currentReadiness)
            }
        }

    /** Member names belong to one account, group, runtime and role. A change of any of them drops the answer. */
    @Test
    fun aChangeOfRoleGroupRuntimeOrAccountDropsTheAnswer() =
        runTest {
            val group = conversationTimelineTestGroup()
            val changes =
                listOf<suspend (ConversationController) -> Unit>(
                    { it.group = group.copy(admins = emptyList()) },
                    { it.group = group.copy(groupIdHex = "d".repeat(64)) },
                    { replaceConversationTestRuntimeOwner(it.appState) },
                    { showAnotherAccount(it.appState) },
                    { it.closeLiveSubscriptionsForAccountTeardown(ConversationTimelineTestIds.ACCOUNT_REF) },
                )
            changes.forEach { change ->
                withReadinessController(read = { blockedReadiness }) { controller ->
                    visit(controller)
                    assertEquals(blockedReadiness, controller.accountDevices.lastAnswer?.readiness)
                    change(controller)
                    assertNull(controller.accountDevices.lastAnswer)
                    assertNull(controller.accountDevices.currentReadiness)
                }
            }
        }

    /** Names that arrive after a demotion are never shown, and regaining the role reads anew. */
    @Test
    fun aLateAnswerForTheOldRoleIsDiscarded() =
        runTest {
            val held = CompletableDeferred<AccountDevicesReadinessFfi>()
            val eligible = CompletableDeferred(eligibleReadiness)
            val replies = mutableListOf(held, eligible, eligible)
            withReadinessController(read = { replies.removeAt(0).await() }) { controller ->
                val group = controller.group
                visit(controller)
                controller.group = group.copy(admins = emptyList())
                flushReadiness()
                held.complete(blockedReadiness)
                flushReadiness()
                assertNull(controller.accountDevices.lastAnswer)
                visit(controller)
                assertEquals(eligibleReadiness, controller.accountDevices.lastAnswer?.readiness)
                controller.group = group
                assertNull(controller.accountDevices.lastAnswer)
                visit(controller)
                assertEquals(eligibleReadiness, controller.accountDevices.lastAnswer?.readiness)
            }
        }

    /** An opened group reads once ahead of Group Info, however often its messages change afterwards. */
    @Test
    fun anOpenedGroupReadsAheadOnlyOnce() =
        runTest {
            var calls = 0
            withReadinessController(
                read = {
                    calls++
                    eligibleReadiness
                },
            ) { controller ->
                controller.membersVerified = true
                repeat(3) {
                    controller.accountDevices.readAhead()
                    flushReadiness()
                }
                controller.accountDevicesGroupRevision++
                controller.accountDevices.readAhead()
                flushReadiness()
                assertEquals(1, calls)
                assertEquals(eligibleReadiness, controller.accountDevices.lastAnswer?.readiness)
                // The group moved on, so the remembered answer is no longer enough for the toggle.
                assertNull(controller.accountDevices.currentReadiness)
            }
        }

    /** A screen that asked first already has the read, so reading ahead adds none. */
    @Test
    fun readingAheadAddsNothingAfterAScreenAsked() =
        runTest {
            var calls = 0
            val reply = CompletableDeferred<AccountDevicesReadinessFfi>()
            withReadinessController(
                read = {
                    calls++
                    reply.await()
                },
            ) { controller ->
                controller.membersVerified = true
                visit(controller)
                controller.accountDevices.readAhead()
                flushReadiness()
                reply.complete(eligibleReadiness)
                flushReadiness()
                assertEquals(1, calls)
            }
        }

    /** Reading ahead waits for the verified member list, whose arrival would otherwise need a second read. */
    @Test
    fun readingAheadWaitsForTheVerifiedMembers() =
        runTest {
            var calls = 0
            withReadinessController(
                read = {
                    calls++
                    eligibleReadiness
                },
            ) { controller ->
                controller.membersVerified = false
                controller.accountDevices.readAhead()
                flushReadiness()
                assertEquals(0, calls)
                controller.membersVerified = true
                flushReadiness()
                assertEquals(1, calls)
            }
        }

    /** A direct chat shows no linked-device line, so it reads nothing. */
    @Test
    fun aDirectChatDoesNotReadAhead() =
        runTest {
            var calls = 0
            withReadinessController(
                read = {
                    calls++
                    eligibleReadiness
                },
            ) { controller ->
                val peer = AppGroupMemberRecordFfi(memberIdHex = "b".repeat(64), account = null, local = false)
                controller.members += peer
                controller.group = controller.group.copy(name = "")
                assertTrue(controller.isDm)
                controller.membersVerified = true
                controller.accountDevices.readAhead()
                flushReadiness()
                assertEquals(0, calls)
            }
        }

    /** Lands a switch to another account, as the account switcher does once its snapshot is ready. */
    private fun showAnotherAccount(appState: WhiteNoiseAppState) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setActiveAccountRef", String::class.java)
            .apply { isAccessible = true }
            .invoke(appState, "another-account")
    }

    private val eligibleReadiness = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.ELIGIBLE, null, emptyList())

    private val blockedReadiness =
        AccountDevicesReadinessFfi(
            AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
            null,
            listOf(AccountDevicesBlockerFfi("b".repeat(64), AccountDevicesBlockFfi.NEEDS_UPDATE)),
        )

    /** Opens Group Info or Members: the screen asks for the answer to the group as it is now. */
    private fun TestScope.visit(controller: ConversationController) {
        controller.accountDevices.run { request(checkNotNull(revision)) }
        flushReadiness()
    }

    /** Delivers request and completion writes to snapshot observers on the test dispatcher. */
    private fun TestScope.flushReadiness() {
        Snapshot.sendApplyNotifications()
        runCurrent()
        Snapshot.sendApplyNotifications()
        runCurrent()
    }

    /** Runs the conversation owner on virtual time and joins all its work, and its state's, before resetting Main. */
    private suspend fun TestScope.withReadinessController(
        read: suspend () -> AccountDevicesReadinessFfi,
        exercise: suspend (ConversationController) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val controller = accountDevicesReadinessTestController(dispatcher, read)
            try {
                exercise(controller)
            } finally {
                withContext(NonCancellable) { clearAndAwaitConversationTestFixture(controller) }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}

/** Starts with an admin member snapshot and runs scripted readiness through the real suspend bridge. */
internal fun accountDevicesReadinessTestController(
    dispatcher: CoroutineDispatcher,
    read: suspend () -> AccountDevicesReadinessFfi,
): ConversationController {
    val api = MarmotInterface::class.java
    val native =
        Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { _, method, arguments ->
            check(method.name == "accountDevicesActivation") { "Unexpected runtime call ${method.name}" }
            @Suppress("UNCHECKED_CAST")
            val continuation = checkNotNull(arguments).last() as Continuation<AccountDevicesReadinessFfi>
            read.startCoroutineUninterceptedOrReturn(continuation)
        } as MarmotInterface
    val ref = ConversationTimelineTestIds.ACCOUNT_REF
    val id = ConversationTimelineTestIds.ACCOUNT_ID
    val state =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { id },
            accounts = listOf(AccountSummaryFfi(ref, id, true, false, false, true, false)),
            activeAccountRef = ref,
            initialMarmotRuntime = AppMarmotRuntime("readiness-test", native),
            marmotIoDispatcher = dispatcher,
        )
    return ConversationController(state, conversationTimelineTestGroup(), conversationTimelineMemberSnapshot())
}

/** Applies the existing runtime-replacement publication fence without wiping test data. */
internal fun replaceConversationTestRuntimeOwner(appState: WhiteNoiseAppState) {
    val state =
        DestructiveAccountWipeRuntimeState(
            activeAccountRef = appState.activeAccountRef,
            activeConversationAccountRef = null,
            activeConversationGroupIdHex = null,
            runtimeGeneration = appState.runtimeGeneration + 1,
        )
    WhiteNoiseAppState::class.java
        .getDeclaredMethod("applyDestructiveWipeRuntimeState", DestructiveAccountWipeRuntimeState::class.java)
        .apply { isAccessible = true }
        .invoke(appState, state)
}
