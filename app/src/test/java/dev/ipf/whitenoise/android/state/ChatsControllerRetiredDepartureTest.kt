package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.ContinuationInterceptor

/** Verifies chat-list departure skips admin handover and MLS leave for retired groups. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class ChatsControllerRetiredDepartureTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** Retired rows with MEMBER sole-admin metadata skip handover and go straight to local delete. */
    @Test
    fun retiredChatRowSkipsHandoverAndLeavesStraightToLocalDelete() =
        runWithMainLoop {
            for (state in listOf(GroupLifecycleStateFfi.REINITIALIZED, GroupLifecycleStateFfi.DISBANDED)) {
                val retiredGroup =
                    group().copy(
                        selfMembership = SelfMembershipFfi.MEMBER,
                        admins = listOf(ACCOUNT_ID),
                        reinitialized = state == GroupLifecycleStateFfi.REINITIALIZED,
                        disbanded = state == GroupLifecycleStateFfi.DISBANDED,
                    )
                val fixture = fixture(attachConversationController = false, groupRecord = retiredGroup)
                wrapChatListRowLifecycleState(fixture.appState, state)
                val controller = fixture.seededChatsController()
                try {
                    assertEquals(emptyList<Any>(), controller.prepareChatListDeparture(GROUP_ID))
                    assertFalse(controller.leaveGroup(GROUP_ID, deleteAfterLeave = false))
                    assertEquals(0, fixture.calls.leave.get())
                    assertEquals(emptyList<String>(), fixture.calls.order)

                    val stages = mutableListOf<ChatDepartureStage>()
                    assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID) { stages += it })
                    assertEquals(0, fixture.calls.leave.get())
                    assertEquals(listOf("delete"), fixture.calls.order)
                    assertTrue(ChatDepartureStage.LEFT in stages)
                    assertTrue(ChatDepartureStage.COMPLETED in stages)
                } finally {
                    controller.onCleared()
                }
            }
        }

    /** A missing chat row whose authoritative group details report retirement still short-circuits safely. */
    @Test
    fun missingRowRetiredGroupDetailsShortCircuitsInDepartResolvedChat() =
        runWithMainLoop {
            val retiredGroup =
                group().copy(
                    selfMembership = SelfMembershipFfi.MEMBER,
                    admins = listOf(ACCOUNT_ID),
                    disbanded = true,
                )
            val fixture =
                fixture(
                    attachConversationController = false,
                    groupRecord = retiredGroup,
                    missingProjection = MissingProjection.JOINED,
                )
            val controller = fixture.seededChatsController()
            try {
                assertEquals(emptyList<Any>(), controller.prepareChatListDeparture(GROUP_ID))
                assertFalse(controller.leaveGroup(GROUP_ID, deleteAfterLeave = false))
                assertEquals(0, fixture.calls.leave.get())
                assertEquals(emptyList<String>(), fixture.calls.order)

                val stages = mutableListOf<ChatDepartureStage>()
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID) { stages += it })
                assertEquals(0, fixture.calls.leave.get())
                assertEquals(emptyList<String>(), fixture.calls.order)
                assertTrue(ChatDepartureStage.LEFT in stages)
                assertTrue(ChatDepartureStage.CLEANUP_PENDING in stages)
                assertTrue(ChatDepartureStage.COMPLETED in stages)
            } finally {
                controller.onCleared()
            }
        }

    /** If a successor arrives before commit-time delete, history is kept and departure stays incomplete. */
    @Test
    fun reinitializedChatReplacedBySuccessorBeforeDeletePreservesHistory() =
        runWithMainLoop {
            val retiredGroup =
                group().copy(
                    selfMembership = SelfMembershipFfi.MEMBER,
                    admins = listOf(ACCOUNT_ID),
                    reinitialized = true,
                )
            val fixture = fixture(attachConversationController = false, groupRecord = retiredGroup)
            val successorArrived = AtomicBoolean(false)
            wrapReinitializedToSuccessorAtCommit(fixture.appState, successorArrived, SUCCESSOR_GROUP_ID)
            val controller = fixture.seededChatsController()
            try {
                val stages = mutableListOf<ChatDepartureStage>()
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID) { stages += it })
                assertEquals(0, fixture.calls.leave.get())
                assertEquals(emptyList<String>(), fixture.calls.order)
                assertFalse(ChatDepartureStage.LEFT in stages)
                assertFalse(ChatDepartureStage.COMPLETED in stages)
                assertFalse(fixture.appState.localGroupDeleteCleanupJournal.hasPending())
                assertEquals(
                    AppText.Resource(R.string.toast_chat_changed_confirm_departure),
                    fixture.appState.transientNotice?.title,
                )
            } finally {
                controller.onCleared()
            }
        }

    private fun wrapChatListRowLifecycleState(
        appState: WhiteNoiseAppState,
        state: GroupLifecycleStateFfi,
    ) {
        val field = WhiteNoiseAppState::class.java.getDeclaredField("marmotRuntime").apply { isAccessible = true }
        val current = field.get(appState) as AppMarmotRuntime
        val delegate = current.marmot
        val wrapped =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, arguments ->
                val args = arguments ?: emptyArray()
                val result = method.invoke(delegate, *args)
                if (method.name.substringBefore('-') == "chatListRow" && result is ChatListRowFfi) {
                    result.copy(lifecycleState = state)
                } else {
                    result
                }
            } as MarmotInterface
        field.set(appState, current.copy(marmot = wrapped))
    }

    /** Switches native reads from the retired predecessor to an active stitched successor once preflight starts. */
    private fun wrapReinitializedToSuccessorAtCommit(
        appState: WhiteNoiseAppState,
        successorArrived: AtomicBoolean,
        successorGroupIdHex: String,
    ) {
        val field = WhiteNoiseAppState::class.java.getDeclaredField("marmotRuntime").apply { isAccessible = true }
        val current = field.get(appState) as AppMarmotRuntime
        val delegate = current.marmot
        val wrapped =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, arguments ->
                val args = arguments ?: emptyArray()
                val name = method.name.substringBefore('-')
                val result = method.invoke(delegate, *args)
                when {
                    name == "listMedia" -> {
                        successorArrived.set(true)
                        result
                    }
                    name == "chatListRow" && result is ChatListRowFfi ->
                        if (successorArrived.get()) {
                            result.copy(
                                groupIdHex = successorGroupIdHex,
                                lifecycleState = GroupLifecycleStateFfi.STABLE,
                                selfMembership = SelfMembershipFfi.MEMBER,
                            )
                        } else {
                            result.copy(lifecycleState = GroupLifecycleStateFfi.REINITIALIZED)
                        }
                    name == "groupDetails" && result is GroupDetailsFfi && successorArrived.get() ->
                        result.copy(
                            group =
                                result.group.copy(
                                    groupIdHex = successorGroupIdHex,
                                    reinitialized = false,
                                    disbanded = false,
                                    selfMembership = SelfMembershipFfi.MEMBER,
                                ),
                        )
                    else -> result
                }
            } as MarmotInterface
        field.set(appState, current.copy(marmot = wrapped))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun runWithMainLoop(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            Dispatchers.setMain(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
            try {
                block()
            } finally {
                Dispatchers.resetMain()
            }
        }

    private companion object {
        const val SUCCESSOR_GROUP_ID = "successor-group-id-0002"
    }
}
