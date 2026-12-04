package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatListAdminHandoverQuestionTest {
    private val calls = CopyOnWriteArrayList<String>()

    /** A Continue from the old chat list cannot spend consent or promote a member after a same-account bind. */
    @Test
    fun rebindRejectsContinueForTheOldHandover() =
        runBlocking {
            val state = appState()
            state.liveSubscriptionOverrides.chatList =
                ChatListLiveSubscriptions(
                    openChatListWindow = { _, _ -> awaitCancellation() },
                    openChats = { _, _ -> error("The chat list window is still opening") },
                )
            val controller = ChatsController(state, ACCOUNT, memberSnapshotLoader = { _, _ -> emptyList() })
            val initialEpoch = controller.bindEpoch
            val successor = AppGroupMemberRecordFfi(SUCCESSOR, null, false)
            val stages = CopyOnWriteArrayList<ChatDepartureStage>()
            val transfer =
                CoroutineScope(Job()).async(start = CoroutineStart.UNDISPATCHED) {
                    controller.transferAdminThenDeleteFromChatList(GROUP, successor) { stages.add(it) }
                }
            try {
                awaitChatListCondition { state.groupChangeConfirmations.pending != null }
                val oldQuestion = checkNotNull(state.groupChangeConfirmations.pending)
                assertEquals(R.string.group_action_transfer_and_leave, oldQuestion.target.actionLabel)
                assertEquals(1, calls.count { it == "promoteAdminDetailed" })

                val rebind = launch(start = CoroutineStart.UNDISPATCHED) { controller.bind(ACCOUNT) }
                try {
                    assertEquals(ACCOUNT, controller.accountRef)
                    assertTrue(controller.bindEpoch > initialEpoch)
                    oldQuestion.answer(proceed = true)
                    awaitChatListCondition { transfer.isCompleted }
                } finally {
                    rebind.cancelAndJoin()
                }

                val changes = setOf("promoteAdminDetailed", "acknowledgeGroupCatchingUp", "leaveGroup")
                assertEquals(listOf("promoteAdminDetailed"), calls.filter { it in changes })
                assertTrue(transfer.isCancelled)
                assertTrue(stages.isEmpty())
                assertNull(state.groupChangeConfirmations.pending)
            } finally {
                state.groupChangeConfirmations.pending?.answer(proceed = false)
                transfer.cancel()
                controller.onCleared()
            }
        }

    private fun appState(): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { SELF },
            accounts = listOf(AccountSummaryFfi(ACCOUNT, SELF, true, false, false, true, false)),
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime = AppMarmotRuntime("test", native()),
        )
    }

    /** A sole admin faces a catching-up caution before native code allows the successor grant. */
    private fun native(): MarmotInterface {
        val members = listOf(SELF, SUCCESSOR)
        val before = testGroupMutationResult(members, listOf(SELF))
        val after = testGroupMutationResult(members, members)
        return Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            _,
            method,
            arguments,
            ->
            val name = method.name.substringBefore('-')
            calls += name
            when (name) {
                "chatListRow", "groupCommitDelivery", "npub" -> null
                "groupDetails" -> before.details
                "messageDrafts" -> emptyList<Any>()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "acknowledgeGroupCatchingUp" -> true
                "promoteAdminDetailed" ->
                    if (calls.count { it == "promoteAdminDetailed" } == 1) {
                        failSuspendedNativeCall(arguments, MarmotKitException.GroupCatchingUp(GROUP))
                    } else {
                        after
                    }
                else -> error("Unexpected native call: $name")
            }
        } as MarmotInterface
    }

    private companion object {
        val ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
        val SELF = ConversationTimelineTestIds.ACCOUNT_ID
        val GROUP = ConversationTimelineTestIds.GROUP_ID
        val SUCCESSOR = "e1".repeat(32)
    }
}
