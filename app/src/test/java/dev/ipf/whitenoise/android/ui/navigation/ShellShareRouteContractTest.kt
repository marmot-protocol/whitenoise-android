package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.directShareConversationShortcutId
import dev.ipf.whitenoise.android.share.InboundShareImportState
import dev.ipf.whitenoise.android.share.PendingShareRequestStore
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.share.SerializedPendingShareRequestStore
import dev.ipf.whitenoise.android.share.ShareInboundStager
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.share.shareResolveMime
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.stageInboundShareForFirstFrame
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Who answers an inbound share, and how often. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w1280dp-h800dp-mdpi")
class ShellShareRouteContractTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()
    private val shell = MountedContractShell(composeRule)
    private val acknowledged = CopyOnWriteArrayList<String>()

    /**
     * A share aimed at one chat's shortcut opens that chat without showing the picker, and the request is
     * acknowledged exactly once.
     */
    @Test fun aShareToAChatShortcutOpensThatChatAndIsAcknowledgedOnce() {
        withShareRoutedShell { fixture, holder ->
            val shortcut =
                directShareConversationShortcutId(ConversationTimelineTestIds.ACCOUNT_REF, fixture.target.groupIdHex)
            composeRule.runOnIdle { holder.acceptInboundShareRequest(shareRequest(shortcut)) }
            shell.awaitCondition { holder.selectedChat.value?.id == fixture.target.groupIdHex }
            shell.settle()
            assertEquals(listOf(REQUEST_ID), acknowledged.toList())
            assertNull("a direct share never shows the picker", holder.pendingShareRequest.value)
            assertNull(holder.inboundShareRequest.value)
            assertNull("staging must have succeeded, with nothing to report", fixture.appState.toast)
        }
    }

    /** A stale Direct Share shortcut for a pending invite falls back to the picker without staging. */
    @Test fun pendingInviteShortcutFallsBackToPickerWithoutModifyingDraftOrShelf() {
        assertIneligibleShortcutFallsBackToPicker { row -> row.copy(pendingConfirmation = true) }
    }

    /** A stale Direct Share shortcut for a removed conversation falls back to the picker without staging. */
    @Test fun removedConversationShortcutFallsBackToPickerWithoutModifyingDraftOrShelf() {
        assertIneligibleShortcutFallsBackToPicker { row -> row.copy(selfMembership = SelfMembershipFfi.REMOVED) }
    }

    /** An eligible archived conversation still resolves directly as a Direct Share target control. */
    @Test fun eligibleArchivedShortcutOpensThatChatDirectly() {
        withShareRoutedShell(customizeTarget = { row -> row.copy(archived = true) }) { fixture, holder ->
            val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
            val targetId = fixture.target.groupIdHex
            val controller = holder.chatsController(accountRef, fixture.appState.runtimeGeneration)
            assertTrue(controller.archivedItems.any { it.group.groupIdHex == targetId })
            assertTrue(controller.items.none { it.group.groupIdHex == targetId })
            val shortcut = directShareConversationShortcutId(accountRef, targetId)
            composeRule.runOnIdle { holder.acceptInboundShareRequest(shareRequest(shortcut)) }
            shell.awaitCondition { holder.selectedChat.value?.id == targetId }
            shell.settle()
            assertEquals(listOf(REQUEST_ID), acknowledged.toList())
            assertNull("an eligible archived direct share never shows the picker", holder.pendingShareRequest.value)
            assertNull(holder.inboundShareRequest.value)
            assertNull(fixture.appState.toast)
            assertEquals(SHARED_TEXT, fixture.appState.draftStore.get(accountRef, targetId))
        }
    }

    /** If a destination loses eligibility while staging prepares, commit is refused with no draft or shelf write. */
    @Test fun destinationTurningIneligibleBeforeStagingCommitWritesNoDraftOrShelf() {
        withShareRoutedShell { fixture, holder ->
            val targetId = fixture.target.groupIdHex
            val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
            val runtimeGen = fixture.appState.runtimeGeneration
            assertTrue(holder.areEligibleShareTargets(accountRef, runtimeGen, listOf(targetId)))

            var commitChecks = 0
            val staged =
                runBlocking {
                    fixture.appState.stageInboundShareForFirstFrame(
                        accountRef = accountRef,
                        targetGroupIds = listOf(targetId),
                        payload = SharePayload(SHARED_TEXT, emptyList(), "text/plain", importReady = true),
                        isDestinationEligible = { ids ->
                            holder.areEligibleShareTargets(accountRef, runtimeGen, ids)
                        },
                        shouldCommit = {
                            if (++commitChecks == 2) {
                                val controller = holder.chatsController(accountRef, runtimeGen)
                                controller.applyChatListRow(
                                    fixture.target.copy(selfMembership = SelfMembershipFfi.REMOVED),
                                )
                            }
                            true
                        },
                    )
                }

            assertFalse("staging must refuse commit after target becomes ineligible", staged)
            assertFalse(holder.areEligibleShareTargets(accountRef, runtimeGen, listOf(targetId)))
            assertNull(fixture.appState.draftStore.get(accountRef, targetId))
            assertNull(fixture.appState.shareStaging.consume(ConversationTimelineTestIds.ACCOUNT_ID, targetId))
        }
    }

    /** A newly eligible row received while the chat list is hidden opens directly via its live forward target. */
    @Test fun directShareOpensNewlyEligibleRowReceivedWhileChatListIsHidden() {
        withShareRoutedShell { fixture, holder ->
            val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
            val initialTarget = fixture.rows.first()
            val initialShortcut = directShareConversationShortcutId(accountRef, initialTarget.groupIdHex)
            composeRule.runOnIdle {
                holder.acceptInboundShareRequest(shareRequest(initialShortcut, requestId = "share-open"))
            }
            shell.awaitCondition { holder.selectedChat.value?.id == initialTarget.groupIdHex }
            shell.settle()

            val hiddenRow =
                fixture.target.copy(
                    groupIdHex = HIDDEN_ROW_GROUP_ID,
                    title = "Arrived while hidden",
                    groupName = "Arrived while hidden",
                )
            val controller = holder.chatsController(accountRef, fixture.appState.runtimeGeneration)
            composeRule.runOnIdle {
                controller.setChatListVisible(false)
                controller.applyChatListRow(hiddenRow)
            }
            assertTrue(
                "hidden list must defer visible items publication",
                (controller.items + controller.archivedItems).none { it.group.groupIdHex == HIDDEN_ROW_GROUP_ID },
            )
            assertTrue(
                "live forwardTargets must already include the newly arrived row",
                controller.forwardTargets().any { it.group.groupIdHex == HIDDEN_ROW_GROUP_ID },
            )

            val hiddenShortcut = directShareConversationShortcutId(accountRef, HIDDEN_ROW_GROUP_ID)
            composeRule.runOnIdle { holder.acceptInboundShareRequest(shareRequest(hiddenShortcut)) }
            shell.awaitCondition { holder.selectedChat.value?.id == HIDDEN_ROW_GROUP_ID }
            shell.settle()
            assertEquals(listOf("share-open", REQUEST_ID), acknowledged.toList())
            assertNull(holder.pendingShareRequest.value)
            assertNull(fixture.appState.toast)
            assertEquals(SHARED_TEXT, fixture.appState.draftStore.get(accountRef, HIDDEN_ROW_GROUP_ID))
        }
    }

    /** Unrelated chat-row updates do not restart Direct Share staging or drop a retained attachment shelf. */
    @Test fun unrelatedChatRowUpdatePreservesDirectShareAttachmentShelf() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val files = PrivateShareFiles(context)
        val (uri, file) = files.newFile()
        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        files.finish(uri, "photo.png", "image/png", 4)
        files.leases.holdRequest(REQUEST_ID, listOf(uri))
        try {
            withShareRoutedShell { fixture, holder ->
                val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
                val targetId = fixture.target.groupIdHex
                val shortcut = directShareConversationShortcutId(accountRef, targetId)
                val attachmentRequest =
                    ShareRequest(
                        payload = SharePayload(SHARED_TEXT, listOf(uri), "image/png", importReady = true),
                        shortcutId = shortcut,
                        requestId = REQUEST_ID,
                    )
                val controller = holder.chatsController(accountRef, fixture.appState.runtimeGeneration)
                val unrelated = fixture.rows.first()
                composeRule.runOnIdle {
                    holder.acceptInboundShareRequest(attachmentRequest)
                    controller.applyChatListRow(unrelated.copy(title = "Updated unrelated chat"))
                }
                shell.awaitCondition { holder.selectedChat.value?.id == targetId }
                shell.settle()
                assertEquals(listOf(REQUEST_ID), acknowledged.toList())
                assertNull(fixture.appState.toast)
                assertEquals(listOf(uri), files.leases.loadShelf(ConversationTimelineTestIds.ACCOUNT_ID, targetId))
            }
        } finally {
            files.leases.releaseRequest(REQUEST_ID)
            files.leases.saveShelf(
                ConversationTimelineTestIds.ACCOUNT_ID,
                ConversationTimelineTestIds.GROUP_ID,
                emptyList(),
            )
        }
    }

    private fun assertIneligibleShortcutFallsBackToPicker(mutateTarget: (ChatListRowFfi) -> ChatListRowFfi) {
        withShareRoutedShell(customizeTarget = mutateTarget) { fixture, holder ->
            val targetId = fixture.target.groupIdHex
            val shortcut = directShareConversationShortcutId(ConversationTimelineTestIds.ACCOUNT_REF, targetId)
            composeRule.runOnIdle { holder.acceptInboundShareRequest(shareRequest(shortcut)) }
            shell.awaitCondition { holder.pendingShareRequest.value?.requestId == REQUEST_ID }
            shell.settle()
            assertEquals(listOf(REQUEST_ID), acknowledged.toList())
            assertNull("an ineligible shortcut must never open the conversation", holder.selectedChat.value)
            assertNull(holder.inboundShareRequest.value)
            assertNull(fixture.appState.draftStore.get(ConversationTimelineTestIds.ACCOUNT_REF, targetId))
            assertNull(fixture.appState.shareStaging.consume(ConversationTimelineTestIds.ACCOUNT_ID, targetId))
        }
    }

    /** A share with no shortcut becomes the picker's request and is acknowledged exactly once, with no chat opened. */
    @Test fun aShareWithoutAShortcutBecomesThePickerRequestAndIsAcknowledgedOnce() {
        withShareRoutedShell { _, holder ->
            composeRule.runOnIdle { holder.acceptInboundShareRequest(shareRequest(shortcutId = null)) }
            shell.awaitCondition { holder.pendingShareRequest.value?.requestId == REQUEST_ID }
            shell.settle()
            assertEquals(listOf(REQUEST_ID), acknowledged.toList())
            assertNull(holder.selectedChat.value)
            assertNull(holder.inboundShareRequest.value)
            Espresso.pressBack()
            shell.awaitCondition { holder.pendingShareRequest.value == null }
            shell.settle()
            assertEquals("closing the picker must not acknowledge again", listOf(REQUEST_ID), acknowledged.toList())
        }
    }

    /**
     * An account switch closes the open picker, whose chats belong to the account being left, and does not
     * acknowledge its request a second time.
     */
    @Test fun anAccountSwitchClosesTheOpenPicker() {
        withShareRoutedShell { fixture, holder ->
            composeRule.runOnIdle { holder.acceptInboundShareRequest(shareRequest(shortcutId = null)) }
            shell.awaitCondition { holder.pendingShareRequest.value?.requestId == REQUEST_ID }
            shell.settle()
            composeRule.runOnIdle {
                WhiteNoiseAppState::class.java
                    .getDeclaredMethod("setActiveAccountRef", String::class.java)
                    .apply { isAccessible = true }
                    .invoke(fixture.appState, OTHER_ACCOUNT_REF)
            }
            shell.awaitCondition { holder.pendingShareRequest.value == null }
            shell.settle()
            assertEquals(listOf(REQUEST_ID), acknowledged.toList())
            assertNull(holder.selectedChat.value)
        }
    }

    /** An off-window chat chosen in the mounted shell's picker stages through MainShell's real stageShareToChats. */
    @Test fun explicitPickerStagesOffWindowConversationThroughRealShellWiring() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val presentedReads = AtomicInteger(0)
        withShareRoutedShell(
            configureFixture = { fixture ->
                val base = requireNotNull(fixture.appState.liveSubscriptionOverrides.chatList)
                val offWindowRow =
                    fixture.target.copy(
                        groupIdHex = OFF_WINDOW_GROUP_ID,
                        title = OFF_WINDOW_TITLE,
                        groupName = OFF_WINDOW_TITLE,
                        activitySortAt = OFF_WINDOW_SORT_AT,
                    )
                fixture.appState.liveSubscriptionOverrides.chatList =
                    ChatListLiveSubscriptions(
                        openChatListWindow = base.openChatListWindow,
                        openChats = base.openChats,
                        presentedChatList = { _, _ ->
                            presentedReads.incrementAndGet()
                            MarmotWindowTestFakes
                                .windowSnapshot(ChatListViewFfi.CHATS, fixture.rows + offWindowRow)
                                .rows
                        },
                    )
            },
        ) { fixture, holder ->
            val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
            composeRule.runOnIdle { holder.acceptInboundShareRequest(shareRequest(shortcutId = null)) }
            awaitOffWindowPickerRow(holder, presentedReads)
            composeRule.onNodeWithText(OFF_WINDOW_TITLE).performClick()
            composeRule
                .onNodeWithText(context.resources.getQuantityString(R.plurals.share_to_chats_count, 1, 1))
                .performClick()
            shell.awaitCondition { holder.pendingShareRequest.value == null }
            shell.settle()
            assertEquals(SHARED_TEXT, fixture.appState.draftStore.get(accountRef, OFF_WINDOW_GROUP_ID))
        }
    }

    /**
     * When an explicit picker selection turns ineligible before commit while the account remains valid,
     * MainShell reports conversation unavailability and leaves the picker open without writing a draft.
     */
    @Test fun ineligibleExplicitPickerSelectionShowsConversationUnavailableAndKeepsPickerOpen() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val presentedReads = AtomicInteger(0)
        var offWindowRemoved = false
        withShareRoutedShell(
            configureFixture = { fixture ->
                val base = requireNotNull(fixture.appState.liveSubscriptionOverrides.chatList)
                fixture.appState.liveSubscriptionOverrides.chatList =
                    ChatListLiveSubscriptions(
                        openChatListWindow = base.openChatListWindow,
                        openChats = base.openChats,
                        presentedChatList = { _, _ ->
                            presentedReads.incrementAndGet()
                            val offWindowRow =
                                fixture.target.copy(
                                    groupIdHex = OFF_WINDOW_GROUP_ID,
                                    title = OFF_WINDOW_TITLE,
                                    groupName = OFF_WINDOW_TITLE,
                                    activitySortAt = OFF_WINDOW_SORT_AT,
                                    selfMembership =
                                        if (offWindowRemoved) SelfMembershipFfi.REMOVED else SelfMembershipFfi.MEMBER,
                                )
                            MarmotWindowTestFakes
                                .windowSnapshot(ChatListViewFfi.CHATS, fixture.rows + offWindowRow)
                                .rows
                        },
                    )
            },
        ) { fixture, holder ->
            val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
            composeRule.runOnIdle { holder.acceptInboundShareRequest(shareRequest(shortcutId = null)) }
            awaitOffWindowPickerRow(holder, presentedReads)
            composeRule.onNodeWithText(OFF_WINDOW_TITLE).performClick()
            offWindowRemoved = true
            composeRule
                .onNodeWithText(context.resources.getQuantityString(R.plurals.share_to_chats_count, 1, 1))
                .performClick()
            shell.awaitCondition {
                fixture.appState.toast?.title == AppText.Resource(R.string.toast_notification_conversation_unavailable)
            }
            shell.settle()
            assertEquals(REQUEST_ID, holder.pendingShareRequest.value?.requestId)
            assertNull(fixture.appState.draftStore.get(accountRef, OFF_WINDOW_GROUP_ID))
            assertNull(
                fixture.appState.shareStaging.consume(ConversationTimelineTestIds.ACCOUNT_ID, OFF_WINDOW_GROUP_ID),
            )
        }
    }

    /** Waits for the mounted picker, its account-wide read, and the off-window row, reporting which stage missed. */
    private fun awaitOffWindowPickerRow(
        holder: MainShellStateHolder,
        presentedReads: AtomicInteger,
    ) {
        shell.awaitCondition { holder.pendingShareRequest.value?.requestId == REQUEST_ID }
        shell.settle()
        shell.awaitCondition {
            composeRule.onAllNodesWithTag("share.destinations").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(
            "expected mounted share picker to trigger account-wide presentedChatList read",
            runCatching { shell.awaitCondition { presentedReads.get() > 0 } }.isSuccess,
        )
        assertTrue(
            "expected off-window row '$OFF_WINDOW_TITLE' to be composed after ${presentedReads.get()} reads",
            runCatching {
                shell.awaitCondition {
                    composeRule.onAllNodesWithText(OFF_WINDOW_TITLE).fetchSemanticsNodes().isNotEmpty()
                }
            }.isSuccess,
        )
    }

    /**
     * Mounts the shell on its ready surface, fed the holder's inbound share as the Activity feeds it, and records
     * every acknowledgement the shell sends back.
     */
    private fun withShareRoutedShell(
        customizeTarget: (ChatListRowFfi) -> ChatListRowFfi = { it },
        configureFixture: (ReturnFixture) -> Unit = {},
        exercise: (ReturnFixture, MainShellStateHolder) -> Unit,
    ) {
        val fixture =
            ReturnFixture(
                customizeRow = { index, row -> if (index == 5) customizeTarget(row) else row },
            )
        configureFixture(fixture)
        WhiteNoiseAppState::class.java
            .getDeclaredField("shareInboundStager")
            .apply { isAccessible = true }
            .set(
                fixture.appState,
                ShareInboundStager(
                    draftStore = fixture.appState.draftStore,
                    shareStaging = fixture.appState.shareStaging,
                    resolveMime = { context, uri -> shareResolveMime(context, uri) },
                ),
            )
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(fixture.appState, AppPhase.Ready)
        val import = InboundShareImportState().apply { store = SerializedPendingShareRequestStore(MemoryStore()) }
        shell.withMountedShell(
            width = mutableStateOf(COMPACT_WIDTH),
            fixture = fixture,
            shell = { holder ->
                MainShell(
                    appState = fixture.appState,
                    stateHolder = holder,
                    inboundShareRequest = holder.inboundShareRequest.value,
                    shareImport = import,
                    onShareRequestHandled = { handled ->
                        acknowledged += handled.requestId
                        holder.acknowledgeInboundShareRequest(handled.requestId)
                    },
                )
            },
            exercise = exercise,
        )
    }

    /** A text share whose private import has already finished, aimed at [shortcutId] when there is one. */
    private fun shareRequest(
        shortcutId: String?,
        requestId: String = REQUEST_ID,
    ) = ShareRequest(
        payload = SharePayload(SHARED_TEXT, emptyList(), "text/plain", importReady = true),
        shortcutId = shortcutId,
        requestId = requestId,
    )

    /** A recovery store that keeps its one entry in memory. */
    internal class MemoryStore : PendingShareRequestStore {
        private var entry: ShareRequest? = null

        /** Keeps [request] as the one entry. */
        override fun save(request: ShareRequest): Boolean {
            entry = request
            return true
        }

        /** The entry, when it is the one asked for. */
        override fun load(requestId: String): ShareRequest? = entry?.takeIf { it.requestId == requestId }

        /** Drops the entry when it is the one named. */
        override fun remove(requestId: String) {
            if (entry?.requestId == requestId) entry = null
        }

        /** Drops the entry. */
        override fun clear() {
            entry = null
        }
    }

    private companion object {
        val COMPACT_WIDTH = 660.dp
        const val OTHER_ACCOUNT_REF = "other-contract-account"
        const val REQUEST_ID = "share-1"
        const val SHARED_TEXT = "shared straight to one chat"
        val HIDDEN_ROW_GROUP_ID = "ef".repeat(16)
        val OFF_WINDOW_GROUP_ID = "de".repeat(16)
        const val OFF_WINDOW_TITLE = "Beyond the window"
        const val OFF_WINDOW_SORT_AT = 100uL
    }
}
