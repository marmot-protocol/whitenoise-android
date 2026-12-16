package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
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
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.stageInboundShareForFirstFrame
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.share.SHARE_CHAT_PICKER_SCREEN_TEST_TAG
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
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
                fixture.appState.selectAccountForTest(OTHER_ACCOUNT_REF)
            }
            shell.awaitCondition { holder.pendingShareRequest.value == null }
            shell.settle()
            assertEquals(listOf(REQUEST_ID), acknowledged.toList())
            assertNull(holder.selectedChat.value)
        }
    }

    /** Closing after Review must leave the destination untouched even after pending picker work settles. */
    @Test fun closingAfterReviewDoesNotStageOrOpenTheChat() {
        withOffWindowPicker { fixture, holder ->
            reviewHiddenSelection()
            val close = ApplicationProvider.getApplicationContext<Context>().getString(R.string.close)
            composeRule.onNodeWithContentDescription(close).performClick()
            shell.awaitCondition { holder.pendingShareRequest.value == null }
            shell.settle()
            assertNull(holder.pendingStagedShareOpen)
            assertNull(holder.selectedChat.value)
            val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
            assertNull(fixture.appState.draftStore.get(accountRef, OFF_WINDOW_GROUP_ID))
        }
    }

    /** Filters out the selected chat and reveals it again through Review. */
    private fun reviewHiddenSelection() {
        val picker = hasAnyAncestor(hasTestTag(SHARE_CHAT_PICKER_SCREEN_TEST_TAG))
        composeRule.onNode(hasSetTextAction() and picker).performTextInput("no matching chat")
        composeRule.onNodeWithText(OFF_WINDOW_TITLE).assertDoesNotExist()
        val review = ApplicationProvider.getApplicationContext<Context>().getString(R.string.review_selection)
        composeRule.onNodeWithText(review).performClick()
        shell.settle()
        composeRule.onNodeWithText(OFF_WINDOW_TITLE).assertExists()
    }

    /** Reviewing a hidden destination must leave the request pending until the user confirms it. */
    @Test fun reviewingAnOlderChatWaitsForConfirmationBeforeStaging() {
        withOffWindowPicker { fixture, holder ->
            val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
            reviewHiddenSelection()
            assertEquals(REQUEST_ID, holder.pendingShareRequest.value?.requestId)
            assertNull(holder.selectedChat.value)
            assertNull(fixture.appState.draftStore.get(accountRef, OFF_WINDOW_GROUP_ID))
            confirmSelection(1)
            shell.awaitCondition { holder.selectedChat.value?.id == OFF_WINDOW_GROUP_ID }
            shell.settle()
            assertNull(holder.pendingShareRequest.value)
            assertEquals(SHARED_TEXT, fixture.appState.draftStore.get(accountRef, OFF_WINDOW_GROUP_ID))
            assertEquals(listOf(REQUEST_ID), acknowledged.toList())
        }
    }

    /** Choose an off-window chat first and a retained chat second. Each receives the text once. */
    @Test fun explicitPickerStagesOffWindowConversationThroughRealShellWiring() {
        withOffWindowPicker { fixture, holder ->
            val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
            val second = fixture.rows.first()
            val destination = hasAnyAncestor(hasTestTag("share.destinations"))
            composeRule.onNode(hasText(second.title) and destination).performClick()
            confirmSelection(2)
            shell.awaitCondition { holder.selectedChat.value?.id == OFF_WINDOW_GROUP_ID }
            shell.settle()
            assertNull(holder.pendingShareRequest.value)
            assertNull(holder.pendingStagedShareOpen)
            assertNull(fixture.appState.toast)
            assertEquals(SHARED_TEXT, fixture.appState.draftStore.get(accountRef, OFF_WINDOW_GROUP_ID))
            assertEquals(SHARED_TEXT, fixture.appState.draftStore.get(accountRef, second.groupIdHex))
            assertEquals(listOf(REQUEST_ID), acknowledged.toList())
        }
    }

    /** Exercise the account-switch handoff against the destination's newly bound controller. */
    @Test fun stagedShareOpensOffWindowChatOnlyAfterItsAccountBecomesActive() {
        val other = UiOtherFixtures.account(OTHER_ACCOUNT_REF, "a1".repeat(32))
        val fixture = ReturnFixture(additionalAccounts = listOf(other), inMemoryShareDrafts = true)
        fixture.installOffWindowRow(
            lookup = { account, row ->
                assertEquals(OTHER_ACCOUNT_REF, account)
                row
            },
        )
        withShareRoutedShell(fixture = fixture) { _, holder ->
            val app = fixture.appState
            val request = shareRequest(null)
            val staged =
                runBlocking {
                    app.stageInboundShareForFirstFrame(other.label, listOf(OFF_WINDOW_GROUP_ID), request.payload)
                }
            assertTrue(staged)
            composeRule.runOnIdle {
                holder.pendingStagedShareOpen =
                    PendingStagedShareOpen(
                        requestId = request.requestId,
                        accountRef = other.label,
                        groupIdHex = OFF_WINDOW_GROUP_ID,
                        otherChatCount = 0,
                        accountIdHex = other.accountIdHex,
                        runtimeGeneration = app.runtimeGeneration,
                    )
            }
            shell.settle()
            assertNull(holder.selectedChat.value)
            composeRule.runOnIdle {
                app.selectAccountForTest(other.label)
            }
            shell.awaitCondition { holder.selectedChat.value?.id == OFF_WINDOW_GROUP_ID }
            shell.settle()
            assertNull(holder.pendingStagedShareOpen)
            assertNull(app.toast)
            assertEquals(SHARED_TEXT, app.draftStore.get(other.label, OFF_WINDOW_GROUP_ID))
            assertNull(app.draftStore.get(ConversationTimelineTestIds.ACCOUNT_REF, OFF_WINDOW_GROUP_ID))
        }
    }

    /** A lookup that never answers must leave one draft and show feedback within the navigation deadline. */
    @Test fun stalledDestinationDoesNotHoldTheShareOpen() {
        val reading = CompletableDeferred<Unit>()
        withOffWindowPicker(
            lookup = { _, _ ->
                reading.complete(Unit)
                awaitCancellation()
            },
        ) { fixture, holder ->
            confirmSelection(1)
            shell.awaitCondition { reading.isCompleted }
            composeRule.mainClock.advanceTimeBy(6_000)
            awaitUnavailable(fixture)
            assertNull(holder.pendingStagedShareOpen)
            assertNull(holder.selectedChat.value)
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            assertEquals(SHARED_TEXT, fixture.appState.draftStore.get(account, OFF_WINDOW_GROUP_ID))
            assertEquals(listOf(REQUEST_ID), acknowledged.toList())
        }
    }

    /** Settings owns navigation as soon as the user opens it, even during a delayed lookup. */
    @Test fun settingsRetiresThePendingOpen() {
        withDelayedOpen { _, holder, release ->
            composeRule.runOnIdle {
                holder.dispatchShellNav(ShellNavEvent.OpenSettings(null))
                assertNull(holder.pendingStagedShareOpen)
                release.complete(Unit)
            }
            shell.settle()
            assertNull(holder.selectedChat.value)
        }
    }

    /** Leaving a still-loading account must not replay its destination on a later return. */
    @Test fun switchingAwayWhileLoadingRetiresThePendingOpen() {
        val other = UiOtherFixtures.account(OTHER_ACCOUNT_REF, "a1".repeat(32))
        val destination = ReturnFixture(additionalAccounts = listOf(other), inMemoryShareDrafts = true)
        withShareRoutedShell(fixture = destination) { fixture, holder ->
            val app = fixture.appState
            val account = requireNotNull(app.activeAccountRef)
            val group = fixture.target.groupIdHex
            composeRule.runOnIdle {
                requireNotNull(holder.retainedChatsController(account, app.runtimeGeneration)).isLoading = true
                holder.openAfterStagedShare(app, REQUEST_ID, account, listOf(group))
            }
            shell.settle()
            assertEquals(group, holder.pendingStagedShareOpen?.groupIdHex)
            composeRule.runOnIdle { app.selectAccountForTest(other.label) }
            shell.awaitCondition { holder.pendingStagedShareOpen == null }
            composeRule.runOnIdle { app.selectAccountForTest(account) }
            shell.awaitCondition { holder.retainedChatsController(account, app.runtimeGeneration) != null }
            shell.settle()
            assertNull(holder.selectedChat.value)
        }
    }

    /** A runtime replacement invalidates the destination even if its account label has not changed. */
    @Test fun runtimeReplacementDuringLookupDropsTheOldResult() {
        withDelayedOpen { fixture, holder, release ->
            composeRule.runOnIdle {
                val app = fixture.appState
                WhiteNoiseAppState::class.java
                    .getDeclaredMethod("setRuntimeGeneration", Int::class.javaPrimitiveType!!)
                    .apply { isAccessible = true }
                    .invoke(app, app.runtimeGeneration + 1)
            }
            shell.awaitCondition { holder.pendingStagedShareOpen == null }
            release.complete(Unit)
            shell.settle()
            assertNull(holder.selectedChat.value)
        }
    }

    /** Publishes an active account change to the mounted shell independently of the real switch tests. */
    private fun WhiteNoiseAppState.selectAccountForTest(account: String) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setActiveAccountRef", String::class.java)
            .apply { isAccessible = true }
            .invoke(this, account)
    }

    /** A changed window invalidates the first read, even when the selected chat is still eligible. */
    @Test fun unrelatedWindowChangeRetriesOnlyThePendingOpen() {
        withDelayedOpen { fixture, holder, release ->
            composeRule.runOnIdle {
                val app = fixture.appState
                val chats = requireNotNull(holder.retainedChatsController(app.activeAccountRef, app.runtimeGeneration))
                chats.applyChatListRow(fixture.target.copy(groupIdHex = "fd".repeat(16)))
                release.complete(Unit)
            }
            shell.awaitCondition { holder.selectedChat.value?.id == OFF_WINDOW_GROUP_ID }
            shell.settle()
            assertEquals(listOf(REQUEST_ID), acknowledged.toList())
        }
    }

    /** A later intent owns navigation even if the previous share already wrote its draft. */
    @Test fun replacementDuringOffWindowLookupRetiresOnlyTheOldOpen() {
        withDelayedOpen { _, holder, release ->
            composeRule.runOnIdle {
                holder.acceptInboundShareRequest(shareRequest(null, "newer"))
                release.complete(Unit)
            }
            shell.awaitCondition { holder.pendingShareRequest.value?.requestId == "newer" }
            shell.settle()
            assertNull(holder.selectedChat.value)
        }
    }

    /** A deliberate chat tap takes precedence over delayed share navigation. */
    @Test fun newerChatTapWinsWhileTheStagedDestinationIsLoading() {
        withDelayedOpen { fixture, holder, release ->
            shell.openTarget(fixture, holder)
            assertNull(holder.pendingStagedShareOpen)
            release.complete(Unit)
            shell.settle()
            assertEquals(fixture.target.groupIdHex, holder.selectedChat.value?.id)
        }
    }

    /** Holds the keyed read after staging and checks that navigation never repeats the draft. */
    private fun withDelayedOpen(exercise: (ReturnFixture, MainShellStateHolder, CompletableDeferred<Unit>) -> Unit) {
        val release = CompletableDeferred<Unit>()
        val reading = CompletableDeferred<Unit>()
        withOffWindowPicker(
            lookup = { _, row ->
                reading.complete(Unit)
                release.await()
                row
            },
        ) { fixture, holder ->
            confirmSelection(1)
            shell.awaitCondition { reading.isCompleted }
            shell.settle()
            exercise(fixture, holder, release)
            assertNull(holder.pendingStagedShareOpen)
            assertNull(fixture.appState.toast)
            val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
            assertEquals(SHARED_TEXT, fixture.appState.draftStore.get(accountRef, OFF_WINDOW_GROUP_ID))
        }
    }

    /** A removal queued between lookup completion and navigation must win over the earlier projection. */
    @Test fun membershipRemovalAfterLookupPreventsOpeningTheChat() {
        withShareRoutedShell { fixture, holder ->
            val app = fixture.appState
            val chats = holder.chatsController(ConversationTimelineTestIds.ACCOUNT_REF, app.runtimeGeneration)
            val id = fixture.target.groupIdHex
            composeRule.runOnIdle {
                val target = requireNotNull(runBlocking { chats.stagedShareTarget(id) { true } })
                assertEquals(id, target.eligibleRow()?.group?.groupIdHex)
                chats.applyChatListRow(fixture.target.copy(selfMembership = SelfMembershipFfi.REMOVED))
                app.finishStagedShareOpen(target.eligibleRow(), 0) { error("Opened a removed group") }
                assertEquals(AppText.Resource(R.string.toast_notification_conversation_unavailable), app.toast?.title)
            }
            assertNull(holder.selectedChat.value)
        }
    }

    /** A stale picker snapshot cannot authorize opening a now removed group or trigger staging again. */
    @Test fun removedDuringOffWindowOpenLeavesOneDraftAndNoConversation() {
        withOffWindowPicker(
            lookup = { _, row -> row.copy(selfMembership = SelfMembershipFfi.REMOVED) },
        ) { fixture, holder ->
            confirmSelection(1)
            awaitUnavailable(fixture)
            assertNull(holder.pendingShareRequest.value)
            assertNull(holder.pendingStagedShareOpen)
            assertNull(holder.selectedChat.value)
            val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
            assertEquals(SHARED_TEXT, fixture.appState.draftStore.get(accountRef, OFF_WINDOW_GROUP_ID))
        }
    }

    /** A selection that turns ineligible before commit keeps the picker open without writing a draft. */
    @Test fun ineligibleExplicitPickerSelectionShowsConversationUnavailableAndKeepsPickerOpen() {
        var removed = false
        withOffWindowPicker(removed = { removed }) { fixture, holder ->
            removed = true
            confirmSelection(1)
            awaitUnavailable(fixture)
            assertEquals(REQUEST_ID, holder.pendingShareRequest.value?.requestId)
            assertNull(fixture.appState.draftStore.get(ConversationTimelineTestIds.ACCOUNT_REF, OFF_WINDOW_GROUP_ID))
            val accountId = ConversationTimelineTestIds.ACCOUNT_ID
            assertNull(fixture.appState.shareStaging.consume(accountId, OFF_WINDOW_GROUP_ID))
        }
    }

    /** Waits for the unavailable conversation message before checking the saved state. */
    private fun awaitUnavailable(fixture: ReturnFixture) {
        shell.awaitCondition {
            fixture.appState.toast?.title == AppText.Resource(R.string.toast_notification_conversation_unavailable)
        }
        shell.settle()
    }

    /** Confirms the requested number of destinations through the visible picker button. */
    private fun confirmSelection(count: Int) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val button = context.resources.getQuantityString(R.plurals.share_to_chats_count, count, count)
        composeRule.onNodeWithText(button).performClick()
    }

    /** Selects a chat that only the account-wide picker can see. */
    private fun withOffWindowPicker(
        removed: () -> Boolean = { false },
        lookup: suspend (String, ChatListRowFfi) -> ChatListRowFfi = { _, row -> row },
        exercise: (ReturnFixture, MainShellStateHolder) -> Unit,
    ) {
        val fixture = ReturnFixture(inMemoryShareDrafts = true)
        val reads = fixture.installOffWindowRow(removed, lookup)
        withShareRoutedShell(fixture = fixture) { _, holder ->
            composeRule.runOnIdle { holder.acceptInboundShareRequest(shareRequest(shortcutId = null)) }
            awaitOffWindowPickerRow(holder, reads)
            composeRule.onNodeWithText(OFF_WINDOW_TITLE).performClick()
            exercise(fixture, holder)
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
        shell.awaitCondition { presentedReads.get() > 0 }
        shell.awaitCondition {
            composeRule.onAllNodesWithText(OFF_WINDOW_TITLE).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /**
     * Mounts the shell on its ready surface, fed the holder's inbound share as the Activity feeds it, and records
     * every acknowledgement the shell sends back.
     */
    private fun withShareRoutedShell(
        customizeTarget: (ChatListRowFfi) -> ChatListRowFfi = { it },
        fixture: ReturnFixture =
            ReturnFixture(
                inMemoryShareDrafts = true,
                customizeRow = { index, row -> if (index == 5) customizeTarget(row) else row },
            ),
        exercise: (ReturnFixture, MainShellStateHolder) -> Unit,
    ) {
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
    }
}

private val OFF_WINDOW_GROUP_ID = "de".repeat(16)
private const val OFF_WINDOW_TITLE = "Beyond the window"
private const val OFF_WINDOW_SORT_AT = 100uL

/** Keeps the selected row out of the loaded window and scripts the later keyed read. */
private fun ReturnFixture.installOffWindowRow(
    removed: () -> Boolean = { false },
    lookup: suspend (String, ChatListRowFfi) -> ChatListRowFfi,
): AtomicInteger {
    val reads = AtomicInteger()
    val base = requireNotNull(appState.liveSubscriptionOverrides.chatList)
    val offWindow =
        target.copy(
            groupIdHex = OFF_WINDOW_GROUP_ID,
            title = OFF_WINDOW_TITLE,
            groupName = OFF_WINDOW_TITLE,
            activitySortAt = OFF_WINDOW_SORT_AT,
        )
    appState.liveSubscriptionOverrides.chatList =
        ChatListLiveSubscriptions(
            openChatListWindow = { _, view ->
                ReturnWindow(view, if (view == ChatListViewFfi.CHATS) rows else emptyList())
            },
            openChats = base.openChats,
            presentedRowByGroup = { account, id ->
                if (id == OFF_WINDOW_GROUP_ID) {
                    val row = lookup(account, offWindow)
                    MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, listOf(row)).rows.single()
                } else {
                    null
                }
            },
            presentedChatList = { _, _ ->
                reads.incrementAndGet()
                val row = if (removed()) offWindow.copy(selfMembership = SelfMembershipFfi.REMOVED) else offWindow
                MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, rows + row).rows
            },
        )
    return reads
}
