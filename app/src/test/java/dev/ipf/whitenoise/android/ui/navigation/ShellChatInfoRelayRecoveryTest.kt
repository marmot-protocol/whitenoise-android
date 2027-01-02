package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.test.espresso.Espresso
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.ChatFolderSecureStore
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.FolderCommitRecordingPreferences
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.emptyTimelinePage
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.chats.RelayHealthObservation
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_TOP_BAR_TAG
import dev.ipf.whitenoise.android.ui.group.CHAT_ENCRYPTION_STATUS_TAG
import dev.ipf.whitenoise.android.ui.settings.health
import dev.ipf.whitenoise.android.ui.settings.healthRow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w840dp-h800dp-mdpi")
class ShellChatInfoRelayRecoveryTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val shell = MountedContractShell(composeRule)

    /** The warning leaves the phone's conversation pane for account Relays and Back returns to Chats. */
    @Test
    @Config(qualifiers = "en-w360dp-h800dp-mdpi")
    fun recoveryOpensAccountRelaysOnPhone() = openRelays(360.dp)

    /** A full-width conversation on a large window also yields to account Relays. */
    @Test fun recoveryOpensAccountRelaysFromChatOnly() = openRelays(840.dp, chatOnly = true)

    /** A Relays page opened by the Chats notice keeps its original Back destination during recovery. */
    @Test fun recoveryPreservesChatsBackFromAnOpenRelayNotice() {
        shell.withMountedShell(mutableStateOf(840.dp), ReturnFixture(rowCount = 1)) { fixture, holder ->
            prepareRetiredChat(fixture, holder)
            val removed = "wss://old.example"
            val added = "wss://new.example"
            val notices =
                composeRule.runOnIdle {
                    holder.paneStops.chosen = ChatPaneStop.Both
                    val accountNotices =
                        holder.relayNotices.forAccount(
                            fixture.appState.activeAccountRef,
                            fixture.appState.runtimeGeneration,
                        )
                    composeRule.activity.lifecycleScope.launch {
                        accountNotices.readHealth { RelayHealthObservation(health(rows = listOf(healthRow(removed)))) }
                        accountNotices.readHealth { RelayHealthObservation(health(rows = listOf(healthRow(added)))) }
                    }
                    accountNotices
                }
            shell.awaitCondition { notices.pendingChanges.isNotEmpty() }
            shell.settle()
            composeRule.onNodeWithTag("chats.relay.review").assertIsDisplayed().performClick()
            shell.settle()
            assertEquals(settingsChain(SettingsDetail.Relays), holder.sectionState.settingsStack)
            val review = composeRule.runOnIdle { notices.review }
            assertInboxChanges(added, removed)
            confirmRecovery()
            shell.settle()
            composeRule.runOnIdle { assertEquals(review, notices.review) }
            assertInboxChanges(added, removed)
            assertRelaysThenReturnToChats(holder)
            composeRule.runOnIdle { assertNull(notices.review) }
        }
    }

    /** In split view the Relays action puts the existing Profile editor behind it in the Settings stack. */
    @Test fun recoveryPreservesAnUnsavedProfileDraftInSplitView() {
        shell.withMountedShell(mutableStateOf(840.dp), ReturnFixture(rowCount = 1)) { fixture, holder ->
            prepareRetiredChat(fixture, holder)
            composeRule.runOnIdle {
                holder.paneStops.chosen = ChatPaneStop.Both
                holder.dispatchShellNav(ShellNavEvent.OpenSettings(SettingsDetail.Profile))
            }
            shell.settle()
            composeRule.onNodeWithTag("profile.edit").assertIsDisplayed().performClick()
            val name = composeRule.onNodeWithTag("profile.name_field")
            name.performScrollTo().performTextReplacement("Weekend profile draft")
            confirmRecovery()
            shell.settle()
            val profile = settingsChain(SettingsDetail.Profile)
            assertEquals(CHATS_ROOT + profile + ShellRoute.Settings(SettingsDetail.Relays), holder.shellNavigator.stack)
            Espresso.pressBack()
            shell.settle()
            assertEquals(CHATS_ROOT + profile, holder.shellNavigator.stack)
            name.performScrollTo().assertTextContains("Weekend profile draft")
            composeRule.onNodeWithTag("profile.save").assertIsDisplayed()
        }
    }

    /**
     * Checks that Keep editing preserves the unsaved folder in split view and that explicitly discarding it
     * opens Relays and clears the draft before Back returns to the folder list.
     */
    @Test fun recoveryRequiresDiscardingAnUnsavedNewFolderInSplitView() {
        shell.withMountedShell(mutableStateOf(840.dp), ReturnFixture(rowCount = 1)) { fixture, holder ->
            prepareRetiredChat(fixture, holder)
            openNewFolderInSplitView(holder)
            val name = composeRule.onNodeWithTag("folder.name")
            name.performTextReplacement("Weekend folder draft")
            confirmRecovery()
            val keepEditing = composeRule.activity.getString(R.string.folder_keep_editing)
            composeRule.onNodeWithText(keepEditing).assertIsDisplayed().performClick()
            shell.settle()
            name.assertTextContains("Weekend folder draft")

            confirmOpenRelays()
            val discard = composeRule.activity.getString(R.string.folder_discard)
            composeRule.onNodeWithText(discard).assertIsDisplayed().performClick()
            shell.settle()
            assertEquals(
                CHATS_ROOT + settingsChain(SettingsDetail.Relays, parents = settingsChain(SettingsDetail.ChatFolders)),
                holder.shellNavigator.stack,
            )

            Espresso.pressBack()
            shell.settle()
            assertEquals(CHATS_ROOT + settingsChain(SettingsDetail.ChatFolders), holder.shellNavigator.stack)
            composeRule
                .onNodeWithContentDescription(composeRule.activity.getString(R.string.folder_new_title))
                .performClick()
            shell.settle()
            name.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        }
    }

    /** Checks that confirming discard after the conversation closes keeps the folder draft and skips navigation. */
    @Test fun delayedFolderDiscardDoesNotOpenRelaysAfterTheConversationCloses() {
        shell.withMountedShell(mutableStateOf(840.dp), ReturnFixture(rowCount = 1)) { fixture, holder ->
            prepareRetiredChat(fixture, holder)
            openNewFolderInSplitView(holder)
            val name = composeRule.onNodeWithTag("folder.name")
            name.performTextReplacement("Weekend folder draft")
            confirmRecovery()
            composeRule.runOnIdle { holder.dispatchShellNav(ShellNavEvent.BackFrom(ShellPane.Content)) }
            shell.settle()
            composeRule
                .onNodeWithText(composeRule.activity.getString(R.string.folder_discard))
                .assertIsDisplayed()
                .performClick()
            shell.settle()
            assertEquals(CHATS_ROOT + settingsChain(SettingsDetail.ChatFolders), holder.shellNavigator.stack)
            name.assertTextContains("Weekend folder draft")
        }
    }

    /** Chat Info's toolbar Back leaves the transcript open and supersedes a pending relay recovery. */
    @Test fun delayedFolderSaveDoesNotOpenRelaysAfterChatInfoBack() {
        val fixture = ReturnFixture(rowCount = 1)
        val context = composeRule.activity.applicationContext
        val preferences =
            FolderCommitRecordingPreferences(
                context.getSharedPreferences(ChatFolderSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE),
            )
        val store = ChatFolderPreferences(context, preferences, asyncOnMain = true)
        WhiteNoiseAppState::class.java
            .getDeclaredField("chatFolderPreferences")
            .apply { isAccessible = true }
            .set(fixture.appState, store)
        shell.withMountedShell(mutableStateOf(840.dp), fixture) { mounted, holder ->
            prepareRetiredChat(mounted, holder)
            openFoldersInSplitView(holder)
            val folder = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
            composeRule.onNodeWithTag("folder.row.$folder").assertIsDisplayed().performClick()
            val name = composeRule.onNodeWithTag("folder.name")
            name.performTextReplacement("Weekend folder rename")
            shell.settle()
            store.awaitPendingWrites()
            val committing = CountDownLatch(1)
            val completeCommit = CountDownLatch(1)
            preferences.beforeCommit = {
                committing.countDown()
                check(completeCommit.await(15, TimeUnit.SECONDS))
            }
            try {
                confirmRecovery()
                assertTrue(committing.await(5, TimeUnit.SECONDS))
                val destinationRevision = holder.shellNavigator.destinationRevision
                composeRule
                    .onNode(hasTestTag(WHITE_NOISE_TOP_BAR_BACK_TAG) and !hasAnyAncestor(hasTestTag(TWO_PANE_LIST_TAG)))
                    .assertIsDisplayed()
                    .performClick()
                shell.settle()
                composeRule.onNodeWithTag(CONVERSATION_TOP_BAR_TAG).assertIsDisplayed()
                assertEquals(destinationRevision, holder.shellNavigator.destinationRevision)
            } finally {
                preferences.beforeCommit = null
                completeCommit.countDown()
            }
            store.awaitPendingWrites()
            shell.settle()
            assertEquals(fixture.target.groupIdHex, holder.selectedChat.value?.id)
            name.assertTextContains("Weekend folder rename")

            confirmRecovery()
            shell.awaitCondition {
                holder.sectionState.settingsStack
                    .lastOrNull()
                    ?.detail == SettingsDetail.Relays
            }
        }
    }

    /** Reopening a restored default folder after relay recovery must use the current store values. */
    @Test fun recoveryDoesNotRestoreAnExistingFolderDraftOverNewStoreValues() {
        shell.withMountedShell(mutableStateOf(840.dp), ReturnFixture(rowCount = 1)) { fixture, holder ->
            prepareRetiredChat(fixture, holder)
            openFoldersInSplitView(holder)
            val account = requireNotNull(fixture.appState.activeAccountRef)
            val store = fixture.appState.chatFolderPreferences
            val folder = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
            val row = composeRule.onNodeWithTag("folder.row.$folder")
            val addDescription = composeRule.onNodeWithTag("folder.addDescription")
            val description = composeRule.onNodeWithTag("folder.description")
            row.assertIsDisplayed().performClick()
            addDescription.performScrollTo().performClick()
            val oldDescription = "Weekend folder draft"
            description.performTextReplacement(oldDescription)
            shell.awaitCondition { store.foldersFor(account).single { it.id == folder }.description == oldDescription }

            confirmRecovery()
            shell.awaitCondition {
                holder.sectionState.settingsStack
                    .lastOrNull()
                    ?.detail == SettingsDetail.Relays
            }
            shell.settle()
            Espresso.pressBack()
            shell.settle()
            assertEquals(CHATS_ROOT + settingsChain(SettingsDetail.ChatFolders), holder.shellNavigator.stack)
            composeRule.runOnIdle {
                assertTrue(store.deleteFolder(account, folder))
                assertTrue(store.restoreDefaultFolders(account))
                assertEquals("", store.foldersFor(account).single { it.id == folder }.description)
            }
            shell.settle()
            row.assertIsDisplayed().performClick()
            shell.settle()

            assertEquals("", store.foldersFor(account).single { it.id == folder }.description)
            addDescription.performScrollTo().assertIsDisplayed()
        }
    }

    /**
     * Checks that recovery returns to the existing Relays list and Back from a subsequent relay detail
     * returns to the same list.
     */
    @Test fun recoveryPopsExistingRelayDetailsBackToTheirListInSplitView() {
        recoveryPopsExistingRelayDetails(SettingsDetail.Relays)
    }

    @Test fun recoveryPreservesSupportRelayListAndItsBackStack() {
        recoveryPopsExistingRelayDetails(SettingsDetail.SupportRelays)
    }

    private fun recoveryPopsExistingRelayDetails(list: SettingsDetail) {
        shell.withMountedShell(mutableStateOf(840.dp), ReturnFixture(rowCount = 1)) { fixture, holder ->
            prepareRetiredChat(fixture, holder)
            val relay = "wss://detail.example"
            val otherRelay = "wss://other.example"
            composeRule.runOnIdle {
                holder.paneStops.chosen = ChatPaneStop.Both
                holder.dispatchShellNav(ShellNavEvent.OpenSettings(list))
                val next = settingsChain(list) + ShellRoute.Settings(SettingsDetail.RelayDetails, relay)
                holder.dispatchShellNav(settingsStackChange(next))
            }
            shell.settle()
            confirmRecovery()
            assertEquals(CHATS_ROOT + settingsChain(list), holder.shellNavigator.stack)
            composeRule.runOnIdle {
                val next = settingsChain(list) + ShellRoute.Settings(SettingsDetail.RelayDetails, otherRelay)
                holder.dispatchShellNav(settingsStackChange(next))
            }
            shell.settle()
            Espresso.pressBack()
            shell.settle()
            assertEquals(CHATS_ROOT + settingsChain(list), holder.shellNavigator.stack)
            if (list == SettingsDetail.SupportRelays) {
                Espresso.pressBack()
                shell.settle()
                assertEquals(CHATS_ROOT + settingsChain(SettingsDetail.Support), holder.shellNavigator.stack)
                Espresso.pressBack()
                shell.settle()
                assertEquals(CHATS_ROOT + settingsChain(SettingsDetail.HelpSupport), holder.shellNavigator.stack)
            }
        }
    }

    /** An older tap awaiting an exact row cannot take over after the user explicitly chooses Relays. */
    @Test
    @Config(qualifiers = "en-w360dp-h800dp-mdpi")
    fun recoveryRetiresAnInconclusiveNotificationBeforeItsRowArrives() {
        val accountRef = ConversationTimelineTestIds.ACCOUNT_REF
        val groupId = "0a".repeat(16)
        val exactReads = AtomicInteger()
        val inbound = mutableStateOf<NotificationTarget?>(null)
        val requestId = 581L
        val fixture =
            ReturnFixture(
                rowCount = 1,
                distinctGroupsPerRow = true,
                timelineScripts = List(2) { ScriptedConversationTimelineSubscription(emptyTimelinePage()) },
                beforeChatListRow = {
                    if (it == groupId) {
                        exactReads.incrementAndGet()
                        error("Exact notification row temporarily unavailable")
                    }
                },
            )
        shell.withMountedShell(
            width = mutableStateOf(360.dp),
            fixture = fixture,
            shell = { holder ->
                MainShell(
                    appState = fixture.appState,
                    stateHolder = holder,
                    inboundNotificationTarget = inbound.value,
                    inboundNotificationRequestId = requestId,
                    onNotificationTargetHandled = { target, handledId ->
                        if (inbound.value == target && handledId == requestId) inbound.value = null
                    },
                )
            },
        ) { mounted, holder ->
            prepareRetiredChat(mounted, holder)
            val chats = holder.chatsController(accountRef, mounted.appState.runtimeGeneration)
            val arrivingRow = mounted.target.copy(groupIdHex = groupId, title = "Late notification chat")
            val notification = NotificationTarget(accountRef, groupId, null, NotificationTargetKind.MESSAGE)
            val readsBeforeTap = exactReads.get()
            composeRule.runOnIdle { inbound.value = notification }
            shell.awaitCondition {
                exactReads.get() > readsBeforeTap && holder.notificationFirstFrame.gateFor(requestId) == null
            }
            assertEquals(notification, inbound.value)
            confirmRecovery()
            assertNull(inbound.value)
            mounted.activeWindow.replaceRows(mounted.rows + arrivingRow)
            // Relays covers the Chats list, so wait for the live row before testing the Back route.
            shell.awaitCondition { chats.containsGroup(groupId) }
            assertNull(inbound.value)
            assertRelaysThenReturnToChats(holder)
            shell.awaitCondition { chats.items.any { it.id == groupId } }
            assertEquals(CHATS_ROOT, holder.shellNavigator.stack)
        }
    }

    /** Opens the warning in a real conversation, then exercises the complete Settings and Back route. */
    private fun openRelays(
        width: Dp,
        chatOnly: Boolean = false,
    ) {
        val message = timelineRecord("ef".repeat(32), 1uL).copy(plaintext = "Weekend trail plans")
        val fixture =
            ReturnFixture(
                rowCount = 1,
                timelineScripts = listOf(ScriptedConversationTimelineSubscription(timelinePage(message))),
            )
        shell.withMountedShell(mutableStateOf(width), fixture) { mounted, holder ->
            prepareRetiredChat(mounted, holder)
            if (chatOnly) composeRule.runOnIdle { holder.paneStops.chosen = ChatPaneStop.ConversationOnly }
            shell.settle()
            confirmRecovery()
            assertRelaysThenReturnToChats(holder)
        }
    }

    /** Feeds the missing-invitation state through the existing group projection of a mounted conversation. */
    private fun prepareRetiredChat(
        fixture: ReturnFixture,
        holder: MainShellStateHolder,
    ) {
        shell.openTarget(fixture, holder)
        shell.awaitCondition {
            fixture.appState
                .attachedConversationControllers()
                .singleOrNull()
                ?.hasPublishedAuthoritativeTimeline == true
        }
        composeRule.runOnIdle {
            val controller = fixture.appState.attachedConversationControllers().single()
            controller.group =
                controller.group.copy(reinitialized = true, successorStatus = ReInitSuccessorStatusFfi.NOT_RECEIVED)
        }
        shell.settle()
    }

    /** Uses the visible Chat Info action and the alert's confirmation control. */
    private fun confirmRecovery() {
        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        composeRule.onNode(hasClickAction() and heading).performClick()
        shell.awaitCondition {
            composeRule.onAllNodes(hasTestTag(CHAT_ENCRYPTION_STATUS_TAG)).fetchSemanticsNodes().isNotEmpty()
        }
        confirmOpenRelays()
    }

    /** Taps the visible warning and confirms its relay recovery dialog with Chat Info open. */
    private fun confirmOpenRelays() {
        composeRule.onNodeWithTag("chat_info.relay_recovery").performScrollTo().performClick()
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed().performClick()
        shell.settle()
    }

    /** Opens the Settings New folder action while the conversation remains open beside it in split view. */
    private fun openNewFolderInSplitView(holder: MainShellStateHolder) {
        openFoldersInSplitView(holder)
        composeRule
            .onNodeWithContentDescription(composeRule.activity.getString(R.string.folder_new_title))
            .performClick()
        shell.settle()
    }

    private fun openFoldersInSplitView(holder: MainShellStateHolder) {
        composeRule.runOnIdle {
            holder.paneStops.chosen = ChatPaneStop.Both
            holder.dispatchShellNav(ShellNavEvent.OpenSettings(SettingsDetail.ChatFolders))
        }
        shell.settle()
    }

    /** Check both displayed address labels, not just the stack entry or the presence of a review. */
    private fun assertInboxChanges(
        added: String,
        removed: String,
    ) {
        val addedText = composeRule.activity.getString(R.string.relay_review_added, added)
        val removedText = composeRule.activity.getString(R.string.relay_review_removed, removed)
        composeRule.onNodeWithTag("relay.review.Inbox").assertIsDisplayed()
        composeRule.onNodeWithText(addedText, substring = true).assertIsDisplayed()
        composeRule.onNodeWithText(removedText, substring = true).assertIsDisplayed()
    }

    /** From Chats the recovery path has no previous Settings screen to return to. */
    private fun assertRelaysThenReturnToChats(holder: MainShellStateHolder) {
        assertEquals(CHATS_ROOT + settingsChain(SettingsDetail.Relays), holder.shellNavigator.stack)
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.relays)).assertIsDisplayed()
        Espresso.pressBack()
        shell.settle()
        assertEquals(CHATS_ROOT, holder.shellNavigator.stack)
        composeRule.onNodeWithTag("chats.list").assertIsDisplayed()
    }
}
