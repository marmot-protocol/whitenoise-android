package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ExistingDirectConversationFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.groupConversationSnapshotFixture
import dev.ipf.whitenoise.android.state.invalidateMemberCacheForGroup
import dev.ipf.whitenoise.android.state.replaceChatRows
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.newchat.dmChatItem
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** Mounts the profile Message action with a chat list and controllable local native reads. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileMessageActionTest {
    @get:Rule val composeRule = createComposeRule()

    private val io = StandardTestDispatcher()
    private val members =
        listOf(AppGroupMemberRecordFfi(SELF, ACCOUNT, true), AppGroupMemberRecordFfi(PEER, null, false))
    private val chat = dmChatItem(GROUP, SELF, members)
    private val owner = PersonProfileOwner { true }
    private lateinit var app: WhiteNoiseAppState
    private lateinit var controller: ChatsController
    private var opened: String? = null
    private var lookups = 0
    private var detailReads = 0

    /** Retires the test-owned controller and mutation jobs. */
    @After fun close() {
        if (::controller.isInitialized) controller.onCleared()
        if (::app.isInitialized) app.mutationsScope.cancel()
    }

    /** Later list and roster publications refresh the shortcut before Message needs it. */
    @Test fun revisionsRefreshThePreparedChatBeforeTap() {
        mount()
        finishPreparation(1)
        composeRule.runOnIdle { controller.forwardTargetsRevision++ }
        finishPreparation(2)
        composeRule.runOnIdle { controller.memberSnapshotsRevision++ }
        finishPreparation(3)

        composeRule.onNodeWithText("Message").performClick()
        composeRule.runOnIdle {
            assertEquals(GROUP, opened)
            assertEquals(3, lookups)
        }
    }

    /** An invalidation revokes preparation immediately, even before either published revision advances. */
    @Test fun invalidatedRosterRequiresALiveLookupBeforeTapCanOpen() {
        mount()
        finishPreparation(1)
        composeRule.runOnIdle {
            val chatRevision = controller.forwardTargetsRevision
            val memberRevision = controller.memberSnapshotsRevision
            assertTrue(controller.invalidateMemberCacheForGroup(GROUP))
            assertEquals(chatRevision, controller.forwardTargetsRevision)
            assertEquals(memberRevision, controller.memberSnapshotsRevision)
        }

        composeRule.onNodeWithText("Message").performClick()
        composeRule.runOnIdle {
            assertNull("an invalidated shortcut cannot open while native work is held", opened)
            assertEquals(1, lookups)
        }
        finishPreparation(2)
        composeRule.runOnIdle { assertEquals(GROUP, opened) }
    }

    private fun mount() {
        app =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { PEER },
                accounts = listOf(UiOtherFixtures.account(ACCOUNT, SELF)),
                activeAccountRef = ACCOUNT,
                initialMarmotRuntime = AppMarmotRuntime("profile-message-test", runtime()),
                marmotIoDispatcher = io,
            )
        app.profiles.nostrEntityAccountIds.put(PROFILE, PEER, rememberMisses = false)
        app.profiles.npubs.put(PEER, PROFILE)
        controller = ChatsController(app, ACCOUNT) { _, _ -> members }
        controller.replaceChatRows(listOf(requireNotNull(chat.projection)))
        controller.memberCacheByGroup = mapOf(GROUP to members)
        app.attachChatsController(controller)
        composeRule.setContent {
            val message =
                rememberProfileMessageAction(
                    app,
                    owner,
                    ACCOUNT,
                    PROFILE,
                    PEER,
                    messageVisible = true,
                    displayTitle = "Peer",
                    inviteName = null,
                ) { item, created ->
                    assertFalse(created)
                    opened = item.id
                }
            Button(onClick = { message.open(null) }) { Text("Message") }
        }
    }

    /** Runs the indexed read and details read, then allows Compose to publish their result. */
    private fun finishPreparation(expectedReads: Int) {
        repeat(3) {
            io.scheduler.runCurrent()
            composeRule.waitForIdle()
        }
        composeRule.runOnIdle {
            assertEquals(expectedReads, lookups)
            assertEquals(expectedReads, detailReads)
        }
    }

    private fun runtime(): MarmotInterface {
        val index =
            ExistingDirectConversationFfi(
                groupIdHex = GROUP,
                reusable = true,
                lifecycleState = GroupLifecycleStateFfi.STABLE,
                selfMembership = SelfMembershipFfi.MEMBER,
                pendingConfirmation = false,
                leaveRequestPending = false,
                disbanding = false,
                archived = false,
                activitySortAt = 1uL,
            )
        val details =
            groupConversationSnapshotFixture("", admin = false).details.copy(
                group = chat.group,
                members =
                    listOf(
                        GroupMemberDetailsFfi(SELF, ACCOUNT, true, false, true, "npub-owner", null),
                        GroupMemberDetailsFfi(PEER, null, false, false, false, PROFILE, null),
                    ),
            )
        return Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "existingDirectConversation" -> {
                    lookups++
                    index
                }
                "groupDetails" -> {
                    detailReads++
                    details
                }
                "recordHostTiming", "recordHostPerformance" -> ProductRecordResultFfi.IGNORED_DISABLED
                "toString" -> "ProfileMessageRuntime"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> error("Unexpected native call ${method.name}")
            }
        } as MarmotInterface
    }

    private companion object {
        const val ACCOUNT = "profile-message-owner"
        const val PROFILE = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        val SELF = "11".repeat(32)
        val PEER = "aa".repeat(32)
        val GROUP = "bb".repeat(32)
    }
}
