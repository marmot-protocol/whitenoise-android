package dev.ipf.whitenoise.android.state

import android.app.NotificationChannel
import android.app.NotificationManager
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.notifications.ConversationAlertPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.OTHER_ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.conversationControllerComposerGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Verifies that successor discovery, presentation, and preferences never cross an account boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeTest {
    private val owners = InviteAcceptanceOwnerFixtures()
    private val previousId = "aa11"
    private val currentId = "bb22"
    private val original = InviteAcceptanceTestData.group(false, null).copy(groupIdHex = previousId)
    private val successor = original.copy(groupIdHex = currentId)
    private val retired =
        original.copy(
            reinitialized = true,
            successorGroupIdHex = currentId,
            successorStatus = ReInitSuccessorStatusFfi.NOT_RECEIVED,
        )

    /** Dispose conversation and chat-list subscriptions between scenarios. */
    @After
    fun release() = owners.release()

    /** A slower read may not publish its answer after the next caller has already observed a later head. */
    @Test
    fun readsOfTheSamePredecessorStayOrderedThroughPublication() =
        runTest {
            val app = appState()
            val chats = owners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
            val release = CompletableDeferred<Unit>()
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    chats.readChatUpgrade(previousId) { _, _ ->
                        release.await()
                        successor
                    }
                }
            val latest = "cc33"
            var secondRead = false
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    chats.readChatUpgrade(previousId) { _, _ ->
                        secondRead = true
                        successor.copy(groupIdHex = latest)
                    }
                }
            try {
                assertFalse(secondRead)
            } finally {
                release.complete(Unit)
            }
            first.await()
            second.await()
            assertTrue(secondRead)
            assertEquals(latest, chats.upgrades.verified[previousId])
            assertEquals(latest, app.conversationAlertPreferences.resources.entries(ACCOUNT)[previousId])
        }

    /** Late confirmations must update every foreground reference to the final known head. */
    @Test
    fun confirmedRedirectsFlattenAcrossALateMiddleHop() =
        runTest {
            val chats = owners.track(ChatsController(appState(), ACCOUNT) { _, _ -> emptyList() })
            val first = "dd44"
            val last = "cc33"
            chats.readChatUpgrade(first) { _, _ -> original }
            chats.readChatUpgrade(currentId) { _, _ -> original.copy(groupIdHex = last) }
            chats.readChatUpgrade(previousId) { _, _ -> successor }
            assertEquals(last, chats.upgrades.verified[first])
            assertEquals(last, chats.upgrades.verified[previousId])
        }

    /** A hint is insufficient, a verified old-id read moves preferences once, and newer choices win. */
    @Test
    fun preferencesMoveOnlyWhenNativeReadsReturnTheSuccessor() =
        runTest {
            val app = appState()
            val chats = owners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
            val channel = NotificationChannelSpec.REACTIONS
            val alerts = app.conversationAlertPreferences
            val modes = app.chatMutePreferences
            modes.setMode(ACCOUNT, previousId, ChatNotifyMode.MENTIONS_ONLY)
            modes.setMode(OTHER_ACCOUNT, previousId, ChatNotifyMode.MENTIONS_ONLY)
            alerts.setEnabled(ACCOUNT, previousId, channel, false)
            alerts.setEnabled(ACCOUNT, previousId, NotificationChannelSpec.MENTIONS, false)
            alerts.setEnabled(ACCOUNT, currentId, NotificationChannelSpec.MENTIONS, true)
            app.conversationVibrationPreferences.setPattern(ACCOUNT, previousId, ConversationVibrationPattern.SHORT)

            assertEquals(retired, chats.readChatUpgrade(previousId) { _, _ -> retired })
            assertNull(alerts.choice(ACCOUNT, currentId, channel))
            assertEquals(ChatNotifyMode.ALL, modes.mode(ACCOUNT, currentId))
            assertEquals(successor, chats.readChatUpgrade(previousId) { _, _ -> successor })
            assertEquals(ChatNotifyMode.MENTIONS_ONLY, modes.mode(ACCOUNT, currentId))
            assertEquals(ChatNotifyMode.ALL, modes.mode(ACCOUNT, previousId))
            assertEquals(ChatNotifyMode.MENTIONS_ONLY, modes.mode(OTHER_ACCOUNT, previousId))
            assertEquals(false, alerts.choice(ACCOUNT, currentId, channel))
            assertEquals(true, alerts.choice(ACCOUNT, currentId, NotificationChannelSpec.MENTIONS))
            assertNull(alerts.choice(ACCOUNT, previousId, channel))
            val pattern = app.conversationVibrationPreferences.pattern(ACCOUNT, currentId)
            assertEquals(ConversationVibrationPattern.SHORT, pattern)
            modes.setMode(ACCOUNT, currentId, ChatNotifyMode.ALL)
            chats.readChatUpgrade(previousId) { _, _ -> successor }
            assertEquals(ChatNotifyMode.ALL, modes.mode(ACCOUNT, currentId))
        }

    /** No screen or predecessor row survives this restart, only the category preference does. */
    @Test
    fun alertOnlyPreferenceMigratesAfterColdRestart() =
        runTest {
            val context = RuntimeEnvironment.getApplication().applicationContext
            val channel = NotificationChannelSpec.REACTIONS
            ConversationAlertPreferences(context).setEnabled(ACCOUNT, previousId, channel, false)
            val app = appState()
            val chats = owners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
            chats.groupRecordsById = mapOf(currentId to successor)
            val reads = mutableListOf<Pair<String, String>>()
            chats.upgrades.read = { owner, id ->
                reads += owner to id
                successor
            }
            chats.restoreChatUpgrades(emptyMap())
            assertEquals(listOf(ACCOUNT to previousId), reads)
            val restarted = ConversationAlertPreferences(context)
            assertEquals(setOf(currentId), restarted.groupIdsForAccount(ACCOUNT))
            assertEquals(false, restarted.choice(ACCOUNT, currentId, channel))
            assertNull(restarted.choice(ACCOUNT, previousId, channel))
        }

    /** A stale reconnect must not restore the composer or undo an acknowledged missing invitation. */
    @Test
    fun reconnectSnapshotRetainsRetirementAndDismissalForTheSameGroup() {
        val chats = owners.track(ChatsController(appState(), ACCOUNT) { _, _ -> emptyList() })
        val dismissed = retired.copy(successorStatus = ReInitSuccessorStatusFfi.DISMISSED)
        chats.groupRecordsById = mapOf(previousId to dismissed)
        chats.upgrades.read = { _, _ -> dismissed }
        for (stale in listOf(original, retired)) {
            chats.installGroupRecordSnapshot(mapOf(previousId to stale, currentId to successor))
            val preserved = chats.groupRecordsById.getValue(previousId)
            assertTrue(preserved.isRetired)
            assertEquals(ReInitSuccessorStatusFfi.DISMISSED, preserved.successorStatus)
            assertEquals(currentId, preserved.successorGroupIdHex)
            assertFalse(chats.groupRecordsById.getValue(currentId).isRetired)
        }
    }

    /** A matching row already in the snapshot can join later. Ignore spelling and unrelated changes. */
    @Test
    fun confirmationOfAnExistingSuccessorRetriesItsPredecessor() {
        val chats = owners.track(ChatsController(appState(), ACCOUNT) { _, _ -> emptyList() })
        val pending = successor.copy(pendingConfirmation = true)
        val predecessor = retired.copy(successorGroupIdHex = currentId.uppercase())
        val reads = mutableListOf<String>()
        chats.upgrades.read = { _, id ->
            reads += id
            if (reads.size == 1) predecessor else successor
        }
        chats.foldGroup(pending)
        chats.foldGroup(predecessor)
        awaitChatListCondition { reads.size == 1 }
        chats.foldGroup(pending.copy(name = "Renamed"))
        assertEquals(listOf(previousId), reads)
        chats.foldGroup(successor)
        awaitChatListCondition { chats.upgrades.verified[previousId] == currentId }
        assertEquals(listOf(previousId, previousId), reads)
    }

    /** The cached retirement has no successor id. Its live successor arrives during the first probe. */
    @Test
    fun streamedRetirementRetriesWithoutHintOrMountedConversation() {
        val app = appState()
        val chats = owners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
        val cached = retired.copy(archived = true, successorGroupIdHex = null, successorStatus = null)
        val first = CompletableDeferred<Unit>()
        val reads = mutableListOf<String>()
        app.chatMutePreferences.setMode(ACCOUNT, previousId, ChatNotifyMode.MENTIONS_ONLY)
        chats.upgrades.read = { _, id ->
            reads += id
            if (reads.size == 1) {
                first.await()
                cached
            } else {
                successor
            }
        }
        chats.foldGroup(original)
        chats.foldGroup(cached)
        awaitChatListCondition { reads.size == 1 }
        chats.foldGroup(cached)
        chats.foldGroup(successor)
        first.complete(Unit)
        awaitChatListCondition { chats.upgrades.verified[previousId] == currentId }
        chats.foldGroup(successor.copy(archived = true))
        chats.foldGroup(original.copy(groupIdHex = "cc33"))
        assertEquals(listOf(previousId, previousId), reads)
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, app.chatMutePreferences.mode(ACCOUNT, currentId))
    }

    /** No UI controller exists for this signed-in account when its first post arrives. */
    @Test
    fun headlessPostMigratesInactiveAccountAndCoalescesFurtherPostsUntilChoicesChange() =
        runTest {
            val app = appState()
            val reads = mutableListOf<Pair<String, String>>()
            val resolve: suspend (String, String) -> String? = { owner, id ->
                reads += owner to id
                currentId
            }
            app.prepareChatPreferences(OTHER_ACCOUNT, currentId, resolve)
            assertTrue(reads.isEmpty())
            app.chatMutePreferences.setMode(OTHER_ACCOUNT, previousId, ChatNotifyMode.MENTIONS_ONLY)
            val first = async { app.prepareChatPreferences(OTHER_ACCOUNT, currentId, resolve) }
            val second = async { app.prepareChatPreferences(OTHER_ACCOUNT, currentId, resolve) }
            first.await()
            second.await()
            assertEquals(listOf(OTHER_ACCOUNT to previousId), reads)
            assertEquals(ChatNotifyMode.MENTIONS_ONLY, app.chatMutePreferences.mode(OTHER_ACCOUNT, currentId))
            assertEquals(ChatNotifyMode.ALL, app.chatMutePreferences.mode(ACCOUNT, currentId))
            val channel = NotificationChannelSpec.MENTIONS
            app.conversationAlertPreferences.setEnabled(OTHER_ACCOUNT, previousId, channel, false)
            app.prepareChatPreferences(OTHER_ACCOUNT, currentId, resolve)
            assertEquals(false, app.conversationAlertPreferences.choice(OTHER_ACCOUNT, currentId, channel))
            assertEquals(2, reads.size)
        }

    /** Previous versions persisted only the hashed choice. No chat list opens for this account after sync. */
    @Test
    fun legacyBackgroundAlertSurvivesAReplacementOnlySnapshotAndFirstPush() =
        runTest {
            val context = RuntimeEnvironment.getApplication().applicationContext
            val channel = NotificationChannelSpec.GROUP_MESSAGES
            ConversationAlertPreferences(context).setEnabled(OTHER_ACCOUNT, previousId, channel, false)
            val storage =
                context.getSharedPreferences("whitenoise.conversation_alerts", android.content.Context.MODE_PRIVATE)
            val indexes = storage.all.filterValues { it is Set<*> }.keys
            indexes.forEach { storage.edit().remove(it).apply() }
            val local = appState().accounts
            val app =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore(InMemoryDraftPersistence()),
                    accountIdHexResolver = { owner -> local.single { it.label == owner }.accountIdHex },
                    accounts = emptyList(),
                    activeAccountRef = null,
                )
            val reads = mutableListOf<String>()
            app.indexLegacyAlertGroups(local) { owner ->
                reads += owner
                listOf(previousId)
            }
            assertEquals(listOf(OTHER_ACCOUNT), reads)
            assertEquals(setOf(previousId), ConversationAlertPreferences(context).groupIdsForAccount(OTHER_ACCOUNT))
            val alerts = app.conversationAlertPreferences
            assertEquals(setOf(previousId), alerts.groupIdsForAccount(OTHER_ACCOUNT, listOf(currentId)))
            assertTrue(app.accounts.isEmpty())
            assertNull(alerts.choice(OTHER_ACCOUNT, currentId, channel))
            app.prepareChatPreferences(OTHER_ACCOUNT, currentId) { owner, id ->
                if (owner == OTHER_ACCOUNT && id == previousId) currentId else null
            }
            assertEquals(false, alerts.choice(OTHER_ACCOUNT, currentId, channel))
            assertEquals(false, ConversationAlertPreferences(context).choice(OTHER_ACCOUNT, currentId, channel))
            assertNull(alerts.choice(ACCOUNT, currentId, channel))
            assertNull(alerts.choice(OTHER_ACCOUNT, previousId, channel))
            app.chatMuteOwner.upgrades.endBootstrap()
            assertNull(app.chatUpgradeOwner(OTHER_ACCOUNT))
        }

    /** Reusing the same label while a native notification read is suspended cannot transfer settings. */
    @Test
    fun suspendedNotificationCannotMovePreferencesAcrossReusedAccountLabels() =
        runTest {
            val app = appState()
            app.chatMutePreferences.setMode(OTHER_ACCOUNT, previousId, ChatNotifyMode.MENTIONS_ONLY)
            val started = CompletableDeferred<String>()
            val response = CompletableDeferred<String>()
            val pending =
                async {
                    app.prepareChatPreferences(OTHER_ACCOUNT, currentId) { account, _ ->
                        started.complete(account)
                        response.await()
                    }
                }
            assertEquals(OTHER_ACCOUNT, started.await())
            val replaced = app.accounts.map { if (it.label == OTHER_ACCOUNT) it.copy(accountIdHex = "ff") else it }
            app.publishRefreshedAccountList(Result.success(replaced))
            response.complete(currentId)
            pending.await()
            assertEquals(ChatNotifyMode.MENTIONS_ONLY, app.chatMutePreferences.mode(OTHER_ACCOUNT, previousId))
            assertEquals(ChatNotifyMode.ALL, app.chatMutePreferences.mode(OTHER_ACCOUNT, currentId))
        }

    /** Stale results are inert even if the replacement account happens to have the same group ids. */
    @Test
    fun clearedChatListCannotMovePreferences() =
        runTest {
            val app = appState()
            val chats = owners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
            app.chatMutePreferences.setMode(ACCOUNT, previousId, ChatNotifyMode.MENTIONS_ONLY)
            val result =
                chats.readChatUpgrade(previousId) { _, _ ->
                    chats.onCleared()
                    successor
                }
            assertNull(result)
            assertEquals(ChatNotifyMode.ALL, app.chatMutePreferences.mode(ACCOUNT, currentId))
        }

    /** Neither a stale roster nor a delayed success can reactivate an already retired chat. */
    @Test
    fun retirementBlocksSendsAndDismissalDoesNotReviveMembership() =
        runTest {
            val controller = owners.track(ConversationController(appState(), retired))
            controller.applyGroupStateForTest(original)
            assertFalse(controller.canSendMessages)
            assertNull(controller.textSendAccount("hello", "hello"))
            assertFalse(controller.withMutationLockResult(false) { true })
            assertEquals(ComposerGate.DISBANDED, conversationControllerComposerGate(controller, 0L))
            var calls = 0
            controller.dismissMissingSuccessor(retired) { owner, id ->
                calls++
                assertEquals(ACCOUNT, owner)
                assertEquals(previousId, id)
            }
            controller.applyGroupStateForTest(retired)
            controller.dismissMissingSuccessor(retired) { _, _ -> calls++ }
            assertEquals(1, calls)
            assertEquals(ReInitSuccessorStatusFfi.DISMISSED, controller.group.successorStatus)
            assertTrue(controller.group.reinitialized)
        }

    /** A replacement selected while MDK was working keeps its own lifecycle and composer. */
    @Test
    fun dismissalCannotMutateTheJoinedSuccessor() =
        runTest {
            val controller = owners.track(ConversationController(appState(), retired))
            controller.dismissMissingSuccessor(retired) { _, _ -> controller.applyGroupStateForTest(successor) }
            assertEquals(currentId, controller.group.groupIdHex)
            assertFalse(controller.group.isRetired)
            assertNull(controller.group.successorStatus)
        }

    /**
     * Repeat cold starts with settled notification channels perform zero chat-list reads and zero
     * Keystore writes; a channel remembered for Account A never wakes Account B; an unmatched new
     * channel triggers one read then settles; account wipe clears unmatched hashes too (#5654).
     */
    @Test
    fun settledBootstrapSkipsRepeatChatListReadsAndHandlesNewChannels() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val nm = context.getSystemService(NotificationManager::class.java)
            val acctA = AccountSummaryFfi("acct-a", "11".repeat(32), true, false, false, true, false)
            val acctB = AccountSummaryFfi("acct-b", "22".repeat(32), true, false, false, true, false)
            val coldApp = coldBootstrapAppState(context)
            createTestConversationChannel(nm, "acct-a", "aa01")
            createTestConversationChannel(nm, "acct-a", "orphan-hash")

            val boot1Reads = mutableListOf<String>()
            coldApp.indexLegacyAlertGroups(listOf(acctA, acctB)) { owner ->
                boot1Reads += owner
                if (owner == "acct-a") listOf("aa01") else listOf("bb01")
            }
            assertEquals(listOf("acct-a", "acct-b"), boot1Reads)
            assertTrue(
                coldApp.conversationAlertPreferences.resources
                    .unmatchedHashes("acct-a")
                    .isNotEmpty(),
            )

            // Boot 2: zero reads and zero Keystore writes.
            val revisionBeforeBoot2 = ChatUpgradeResources.revision
            val boot2Reads = mutableListOf<String>()
            coldApp.indexLegacyAlertGroups(listOf(acctA, acctB)) { owner ->
                boot2Reads += owner
                if (owner == "acct-a") listOf("aa01") else listOf("bb01")
            }
            assertEquals(emptyList<String>(), boot2Reads)
            assertEquals(revisionBeforeBoot2, ChatUpgradeResources.revision)

            // Account A creates a channel and remembers its group id: Account B must NOT wake.
            createTestConversationChannel(nm, "acct-a", "aa02")
            coldApp.conversationAlertPreferences.resources.remember("acct-a", listOf("aa02")) { true }
            val crossAccountReads = mutableListOf<String>()
            coldApp.indexLegacyAlertGroups(listOf(acctA, acctB)) { owner ->
                crossAccountReads += owner
                emptyList()
            }
            assertEquals(emptyList<String>(), crossAccountReads)

            // A brand-new unknown channel triggers one scan, then settles again.
            createTestConversationChannel(nm, "acct-a", "aa03")
            val newChannelReads = mutableListOf<String>()
            coldApp.indexLegacyAlertGroups(listOf(acctA, acctB)) { owner ->
                newChannelReads += owner
                if (owner == "acct-a") listOf("aa01", "aa02", "aa03") else listOf("bb01")
            }
            assertEquals(listOf("acct-a"), newChannelReads)
            val afterSettleReads = mutableListOf<String>()
            coldApp.indexLegacyAlertGroups(listOf(acctA, acctB)) { owner ->
                afterSettleReads += owner
                emptyList()
            }
            assertEquals(emptyList<String>(), afterSettleReads)

            // Wiping Account A removes its unmatched hashes too.
            assertTrue(coldApp.conversationAlertPreferences.clearAccount("acct-a"))
            assertTrue(
                coldApp.conversationAlertPreferences.resources
                    .unmatchedHashes("acct-a")
                    .isEmpty(),
            )
        }

    /** Verifies unmatched hash markers stay isolated from upgrade entries across remember, begin, and complete. */
    @Test
    fun unmatchedHashMarkersStayIsolatedAcrossResourceMutations() {
        val resources = ChatUpgradeResources(RuntimeEnvironment.getApplication())
        resources.replaceUnmatchedHashes("acct-u", setOf("c:orphan-ch", "d:orphan-dir")) { true }
        resources.remember("acct-u", listOf("old-group")) { true }
        assertEquals("new-group", resources.begin("acct-u", "old-group", "new-group") { true })
        resources.complete("acct-u", "old-group", "new-group") { true }
        assertEquals(mapOf("old-group" to "new-group"), resources.entries("acct-u"))
        assertEquals(setOf("old-group"), resources.predecessors("acct-u", "new-group"))
        assertEquals(emptySet<String>(), resources.pending("acct-u"))
        assertEquals(setOf("c:orphan-ch", "d:orphan-dir"), resources.unmatchedHashes("acct-u"))
    }

    private fun coldBootstrapAppState(context: android.content.Context): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = null,
        )

    private fun createTestConversationChannel(
        nm: NotificationManager,
        owner: String,
        groupId: String,
    ) {
        val shortcut = checkNotNull(conversationShortcutId(owner, groupId))
        val channelId =
            ConversationNotificationChannels.conversationChannelId(
                NotificationChannelSpec.GROUP_MESSAGES.id,
                shortcut,
            )
        val channel = NotificationChannel(channelId, "Chat $groupId", NotificationManager.IMPORTANCE_DEFAULT)
        channel.setConversationId(NotificationChannelSpec.GROUP_MESSAGES.id, shortcut)
        nm.createNotificationChannel(channel)
    }
}
