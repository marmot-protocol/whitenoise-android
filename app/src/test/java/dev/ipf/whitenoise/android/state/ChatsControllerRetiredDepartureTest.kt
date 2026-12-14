package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SelfMembershipFfi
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
}
