package dev.ipf.whitenoise.android.state

import android.app.NotificationChannel
import android.app.NotificationManager
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.media.sandbox.localStoreTestKey
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.ConversationNotificationRoutingPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationScope
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.InMemorySharedPreferences
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationChannelWriteGuard
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.notifications.OverridableConversationNotificationCategory
import dev.ipf.whitenoise.android.notifications.PinnedConversationTokens
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.setPinnedConversationTestKey
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.OTHER_ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyStoreException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

/** A complete snapshot may be the first time this installation sees the successor. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeMigrationTest {
    private val old = "aa11"
    private val head = "bb22"

    /** An edit queued behind a replacement must not restore the predecessor on the next launch. */
    @Test
    fun queuedFolderSnapshotCannotUndoTheTransfer() =
        runTest {
            val context = appState().appContext
            val initial = ChatFolderPreferences(context)
            val first = checkNotNull(initial.createFolder(ACCOUNT, "First")).id
            val other = checkNotNull(initial.createFolder(ACCOUNT, "Second")).id
            initial.setChatInFolder(ACCOUNT, first, old, true)
            val folders = ChatFolderPreferences(context, asyncOnMain = true)
            folders.warm(listOf(ACCOUNT))
            val release = CountDownLatch(1)
            folders.secureStore.enqueueWrite { release.await(10, TimeUnit.SECONDS) }
            val move =
                async(start = CoroutineStart.UNDISPATCHED) {
                    folders.moveChatFolders(ACCOUNT, old, head)
                }
            try {
                assertTrue(folders.setChatInFolder(ACCOUNT, other, "dd44", true))
                assertTrue(folders.activeWarms.isNotEmpty())
            } finally {
                release.countDown()
            }
            move.await()
            folders.awaitPendingWrites()
            assertEquals(setOf(head), ChatFolderPreferences(context).membershipFor(ACCOUNT, first))
            // A later UI edit gets its own fence and must reach disk as usual.
            assertTrue(folders.setChatInFolder(ACCOUNT, other, "ee55", true))
            folders.awaitPendingWrites()
            val after = ChatFolderPreferences(context)
            assertEquals(setOf(head), after.membershipFor(ACCOUNT, first))
            assertEquals(setOf("dd44", "ee55"), after.membershipFor(ACCOUNT, other))
        }

    /** A write queued behind an earlier folder edit must respect cancellation before it starts. */
    @Test
    fun cancelledFolderMoveDoesNotPublishAfterItsWriteDequeues() =
        runTest {
            val context = appState().appContext
            val folders = ChatFolderPreferences(context)
            val folder = checkNotNull(folders.createFolder(ACCOUNT, "Private")).id
            folders.setChatInFolder(ACCOUNT, folder, old, true)
            folders.awaitPendingWrites()
            val release = CountDownLatch(1)
            folders.secureStore.enqueueWrite { release.await(10, TimeUnit.SECONDS) }
            try {
                val move =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        folders.moveChatFolders(ACCOUNT, old, head)
                    }
                move.cancel()
            } finally {
                release.countDown()
            }
            folders.awaitPendingWrites()
            assertEquals(setOf(old), ChatFolderPreferences(context).membershipFor(ACCOUNT, folder))
        }

    /** The UI can use an empty fallback, but the move has to retry a failed store read. */
    @Test
    fun unreadableFoldersDoNotCountAsAnEmptyMigration() =
        runTest {
            val context = appState().appContext
            val initial = ChatFolderPreferences(context)
            val folder = checkNotNull(initial.createFolder(ACCOUNT, "Private")).id
            initial.setChatInFolder(ACCOUNT, folder, old, true)
            try {
                ChatFolderSecureStore.installKeyProvider(
                    object : SecureStoreKeyProvider {
                        override fun secretKey(): Nothing = throw java.security.ProviderException("unavailable")
                    },
                )
                val store = ChatFolderPreferences(context)
                val attempt = runCatching { store.moveChatFolders(ACCOUNT, old, head) }
                assertTrue(attempt.isFailure)
            } finally {
                installLocalStoreTestKeys()
            }
            ChatFolderPreferences(context).moveChatFolders(ACCOUNT, old, head)
            assertEquals(setOf(head), ChatFolderPreferences(context).membershipFor(ACCOUNT, folder))
        }

    /** A failed member mute write must keep the original migration available for retry. */
    @Test
    fun failedMemberMuteWriteKeepsTheUpgradePending() =
        runTest {
            val key = MigrationWriteKey(5)
            MemberMutePreferences.installKeyProvider(key)
            try {
                val app = appState()
                val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
                val member = "cc44"
                app.memberMutePreferences.setMuted(ACCOUNT, old, member, muted = true)
                app.memberMutePreferences.awaitPendingWrites()
                assertTrue(MemberMutePreferences(app.appContext).isMuted(ACCOUNT, old, member))

                key.available = false
                val moved = app.moveChatPreferences(owner, old, head)
                assertTrue("member mute persistence was attempted", key.rejections.get() > 0)
                assertTrue(app.memberMutePreferences.isMuted(ACCOUNT, old, member))
                assertFalse(app.memberMutePreferences.isMuted(ACCOUNT, head, member))
                assertFalse("a failed member mute write must leave the move unfinished", moved)
                assertEquals(setOf(old), app.conversationAlertPreferences.resources.pending(ACCOUNT))
            } finally {
                installLocalStoreTestKeys()
            }
        }

    @Test
    fun persistedSuccessorUnmuteWinsOverAPredecessorRetry() =
        runTest {
            val key = MigrationWriteKey(5)
            MemberMutePreferences.installKeyProvider(key)
            try {
                val app = appState()
                val mutes = app.memberMutePreferences
                val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
                val changed = "cc44"
                val unchanged = "dd55"
                mutes.setMuted(ACCOUNT, old, changed, muted = true)
                mutes.setMuted(ACCOUNT, old, unchanged, muted = true)
                mutes.awaitPendingWrites()
                key.available = false
                assertFalse(app.moveChatPreferences(owner, old, head))
                assertEquals(setOf(old), app.conversationAlertPreferences.resources.pending(ACCOUNT))

                key.available = true
                mutes.setMuted(ACCOUNT, head, changed, muted = true)
                mutes.setMuted(ACCOUNT, head, changed, muted = false)
                mutes.awaitPendingWrites()
                MemberMutePreferences(app.appContext).moveMemberMutes(ACCOUNT, old, head)

                val restored = MemberMutePreferences(app.appContext)
                assertFalse(restored.isMuted(ACCOUNT, head, changed))
                assertTrue(restored.isMuted(ACCOUNT, head, unchanged))
                assertFalse(restored.isMuted(ACCOUNT, old, changed))
            } finally {
                installLocalStoreTestKeys()
            }
        }

    /** The chat list can still contain the predecessor while a failed move waits to retry. */
    @Test
    fun failedFolderWriteRetriesWhilePredecessorIsStillListed() =
        runTest {
            val key = MigrationWriteKey(3)
            ChatFolderSecureStore.installKeyProvider(key)
            val app = appState()
            val chats = ChatsController(app, ACCOUNT) { _, _ -> emptyList() }
            app.attachChatsController(chats)
            try {
                val folders = app.chatFolderPreferences
                val folder = checkNotNull(folders.createFolder(ACCOUNT, "Private")).id
                assertTrue(folders.setChatInFolder(ACCOUNT, folder, old, true))
                folders.awaitPendingWrites()
                val predecessor = InviteAcceptanceTestData.group(false, null).copy(groupIdHex = old)
                val successor = predecessor.copy(groupIdHex = head)
                chats.groupRecordsById = mapOf(old to predecessor, head to successor)
                chats.upgrades.read = { _, id ->
                    check(id == old)
                    successor
                }
                key.available = false
                assertEquals(head, chats.readChatUpgrade(old)?.groupIdHex)
                assertTrue("folder persistence was attempted", key.rejections.get() > 0)
                assertEquals(setOf(old), folders.membershipFor(ACCOUNT, folder))
                assertEquals(setOf(old), app.conversationAlertPreferences.resources.pending(ACCOUNT))

                key.available = true
                awaitChatUpgradeMigration("the folder moves while the predecessor is still listed") {
                    folders.membershipFor(ACCOUNT, folder) == setOf(head)
                }
                assertTrue(old in chats.groupRecordsById)
                assertEquals(setOf(head), ChatFolderPreferences(app.appContext).membershipFor(ACCOUNT, folder))
            } finally {
                key.available = true
                app.attachChatsController(null)
                chats.onCleared()
                installLocalStoreTestKeys()
            }
        }

    /** A single push for a background account is sufficient after each notification store recovers. */
    @Test
    fun notificationWriteFailuresRetryWithoutAnotherPush() =
        runTest {
            val stores =
                listOf(
                    "whitenoise.conversation_notification_routing",
                    "whitenoise.chat_mute",
                    "whitenoise.conversation_alerts",
                    "whitenoise.conversation_vibration",
                ).associateWith { InMemorySharedPreferences() }
            val app = appWithChatUpgradeNotificationStores(stores)
            val account = OTHER_ACCOUNT
            stores.values.forEachIndexed { index, store ->
                val previous = "aa1$index"
                val target = "bb2$index"
                val channel = NotificationChannelSpec.REACTIONS
                val choice = OverridableConversationNotificationCategory.REACTIONS
                val from = checkNotNull(conversationShortcutId(account, previous))
                val to = checkNotNull(conversationShortcutId(account, target))
                val replacement = ConversationNotificationChannels.conversationChannelId(channel.id, to)
                val manager = seedUpgradeChannel(app, channel, from)
                val routes = ConversationNotificationRoutingPreferences(app.appContext)
                assertTrue(routes.set(from, choice, ConversationNotificationScope.CUSTOM_FOR_THIS_CHAT))
                app.chatMutePreferences.setMode(account, previous, ChatNotifyMode.MENTIONS_ONLY)
                assertTrue(app.conversationAlertPreferences.setEnabled(account, previous, channel, false))
                app.conversationVibrationPreferences.setPattern(account, previous, ConversationVibrationPattern.LONG)

                val failures = store.failedCommitCalls
                val resources = app.conversationAlertPreferences.resources
                store.failCommits = true
                try {
                    app.prepareChatPreferences(account, target) { label, id ->
                        target.takeIf { label == account && id == previous }
                    }
                    assertTrue("notification store $index reports failure", store.failedCommitCalls > failures)
                    assertTrue(previous in resources.pending(account))
                } finally {
                    store.failCommits = false
                }

                awaitChatUpgradeMigration("the push retries without another event") {
                    previous !in resources.pending(account)
                }
                assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(replacement).importance)
                assertEquals(ConversationNotificationScope.CUSTOM_FOR_THIS_CHAT, routes.get(to, choice))
                assertEquals(ChatNotifyMode.MENTIONS_ONLY, app.chatMutePreferences.mode(account, target))
                assertEquals(false, app.conversationAlertPreferences.choice(account, target, channel))
                val vibration = app.conversationVibrationPreferences.pattern(account, target)
                assertEquals(ConversationVibrationPattern.LONG, vibration)
                assertEquals(ChatNotifyMode.ALL, app.chatMutePreferences.mode(ACCOUNT, target))
            }
        }

    /** The durable pending record resumes after process loss while both rows are still present. */
    @Test
    fun restartRetriesConfirmedMoveWithBothRowsStillListed() =
        runTest {
            val key = MigrationWriteKey(3)
            ChatFolderSecureStore.installKeyProvider(key)
            try {
                val app = appState()
                val folders = app.chatFolderPreferences
                val folder = checkNotNull(folders.createFolder(ACCOUNT, "Retained")).id
                folders.setChatInFolder(ACCOUNT, folder, old, true)
                folders.awaitPendingWrites()
                key.available = false
                val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
                assertFalse(app.moveChatPreferences(owner, old, head))
                assertTrue(key.rejections.get() > 0)
                assertEquals(setOf(old), ChatUpgradeResources(app.appContext).pending(ACCOUNT))

                key.available = true
                val restarted = appState()
                val predecessor = InviteAcceptanceTestData.group(false, null).copy(groupIdHex = old)
                val successor = predecessor.copy(groupIdHex = head)
                val chats = ChatsController(restarted, ACCOUNT) { _, _ -> emptyList() }
                restarted.attachChatsController(chats)
                try {
                    chats.groupRecordsById = mapOf(old to predecessor, head to successor)
                    val reads = AtomicInteger()
                    chats.upgrades.read = { label, id ->
                        assertEquals(ACCOUNT to old, label to id)
                        check(reads.incrementAndGet() > 1) { "temporarily unavailable successor" }
                        successor
                    }
                    chats.restoreChatUpgrades(emptyMap())
                    awaitChatUpgradeMigration("restart retries the recorded transfer after one failed native read") {
                        old !in ChatUpgradeResources(restarted.appContext).pending(ACCOUNT)
                    }
                    val persisted = ChatFolderPreferences(restarted.appContext)
                    assertEquals(setOf(head), persisted.membershipFor(ACCOUNT, folder))
                    assertTrue(ChatUpgradeResources(restarted.appContext).pending(ACCOUNT).isEmpty())
                } finally {
                    restarted.attachChatsController(null)
                    chats.onCleared()
                }
            } finally {
                installLocalStoreTestKeys()
            }
        }

    /** A round trip through another selection invalidates a queued move even after switching back. */
    @Test
    fun switchingAwayAndBackDiscardsTheScheduledMove() =
        runTest {
            assertStoppedRetry { app ->
                app.switchMediaSessionForTest(OTHER_ACCOUNT)
                app.switchMediaSessionForTest(ACCOUNT)
            }
        }

    /** A signed-out owner cannot publish settings after its account inventory is refreshed. */
    @Test
    fun signedOutAccountCannotResumeTheScheduledMove() =
        runTest {
            assertStoppedRetry { app ->
                app.publishRefreshedAccountList(
                    Result.success(app.accounts.map { if (it.label == ACCOUNT) it.copy(signedOut = true) else it }),
                )
            }
        }

    /** A wiped owner's channel cleanup fence rejects previously admitted work. */
    @Test
    fun wipedAccountCannotRecreateTheScheduledMove() =
        runTest {
            assertStoppedRetry { app ->
                synchronized(UserEventNotificationGroup.mutationLock) {
                    NotificationChannelWriteGuard.recordAccountCleanup(ACCOUNT, includeUnscopedLegacy = false)
                }
                assertTrue(app.conversationAlertPreferences.clearAccount(ACCOUNT))
            }
        }

    /** Transient read and write failures must leave the notification receiver able to retry. */
    @Test
    fun notificationSessionRetriesUnavailableInventoryAndFailedMove() =
        runTest {
            val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
            val provider =
                object : SecureStoreKeyProvider {
                    @Volatile var available = true

                    override fun secretKey(): javax.crypto.SecretKey {
                        if (!available) throw java.security.ProviderException("unavailable")
                        return key
                    }
                }
            ChatUpgradeResources.installKeyProvider(provider)
            try {
                val app = appState()
                val resources = app.conversationAlertPreferences.resources
                resources.remember(OTHER_ACCOUNT, listOf(old)) { true }
                val reads = mutableListOf<String>()
                provider.available = false
                app.prepareChatPreferences(OTHER_ACCOUNT, head) { _, id ->
                    reads += id
                    head
                }
                assertTrue(reads.isEmpty())
                provider.available = true
                app.prepareChatPreferences(OTHER_ACCOUNT, head) { _, id ->
                    reads += id
                    provider.available = false
                    head
                }
                assertEquals(listOf(old), reads)
                provider.available = true
                assertEquals(setOf(old), resources.pending(OTHER_ACCOUNT))
                app.prepareChatPreferences(OTHER_ACCOUNT, head) { _, id ->
                    reads += id
                    head
                }
                assertEquals(listOf(old, old), reads)
                assertEquals(setOf(old), resources.predecessors(OTHER_ACCOUNT, head))
            } finally {
                installLocalStoreTestKeys()
            }
        }

    /** Retry between store writes, including a newer head preference and a second account. */
    @Test
    fun interruptedMigrationResumesFromRemainingChoices() =
        runTest {
            val app = appState()
            val folders = app.chatFolderPreferences
            val manual = checkNotNull(folders.createFolder(ACCOUNT, "Manual")).id
            val smart = checkNotNull(folders.createFolder(ACCOUNT, "Smart")).id
            val newer = checkNotNull(folders.createFolder(ACCOUNT, "Newer")).id
            folders.setChatInFolder(ACCOUNT, manual, old, true)
            folders.excludeChat(ACCOUNT, smart, old)
            folders.setChatInFolder(ACCOUNT, newer, old, true)
            folders.excludeChat(ACCOUNT, newer, head)
            app.saveAutoRead(ACCOUNT, old, true)
            app.saveAutoRead(OTHER_ACCOUNT, old, false)
            folders.moveChatFolders(ACCOUNT, old, head)
            val restarted = appState()
            val owner = checkNotNull(restarted.chatUpgradeOwner(ACCOUNT))
            val scoped = restarted.scopedSettings.chatIds(SettingOwner(owner.label, owner.accountId))
            assertTrue(old in restarted.chatPreferenceIds(ACCOUNT, emptyList()) + scoped)
            restarted.moveChatPreferences(owner, old, head)
            restarted.saveAutoRead(ACCOUNT, head, false)
            restarted.moveChatPreferences(owner, old, head)
            val persisted = ChatFolderPreferences(app.appContext)
            assertEquals(setOf(head), persisted.membershipFor(ACCOUNT, manual))
            assertEquals(setOf(head), persisted.excludedChats(ACCOUNT, smart))
            assertEquals(setOf(head), persisted.excludedChats(ACCOUNT, newer))
            assertTrue(persisted.membershipFor(ACCOUNT, newer).isEmpty())
            val reloaded = appState()
            assertNull(reloaded.autoReadAt(ACCOUNT, old))
            assertEquals(false, reloaded.autoReadAt(ACCOUNT, head))
            assertEquals(false, reloaded.autoReadAt(OTHER_ACCOUNT, old))
        }

    /** Explicit inheritance must survive even if Android retains a dormant custom channel. */
    @Test
    fun platformSettingsSurviveReplayAndRespectNewerChoices() =
        runTest {
            val app = appState()
            val context = app.appContext
            NotificationChannels.ensureChannels(context)
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            val source = checkNotNull(conversationShortcutId(ACCOUNT, old))
            val target = checkNotNull(conversationShortcutId(ACCOUNT, head))
            val category = OverridableConversationNotificationCategory.REACTIONS
            val parent = NotificationChannelSpec.REACTIONS.id
            val original = ConversationNotificationChannels.conversationChannelId(parent, source)
            val replacement = ConversationNotificationChannels.conversationChannelId(parent, target)
            val channel = NotificationChannel(original, "Source", NotificationManager.IMPORTANCE_LOW)
            channel.setConversationId(parent, source)
            channel.setShowBadge(false)
            manager.createNotificationChannel(channel)
            val prefs = ConversationNotificationRoutingPreferences(context)
            prefs.set(source, category, ConversationNotificationScope.USE_GLOBAL_DEFAULT)
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            app.moveChatPreferences(owner, old, head)
            val child = checkNotNull(manager.getNotificationChannel(replacement))
            assertEquals(NotificationManager.IMPORTANCE_LOW, child.importance)
            assertFalse(child.canShowBadge())
            assertEquals(ConversationNotificationScope.USE_GLOBAL_DEFAULT, prefs.get(target, category))
            assertNull(prefs.get(source, category))
            prefs.set(target, category, ConversationNotificationScope.CUSTOM_FOR_THIS_CHAT)
            app.moveChatPreferences(owner, old, head)
            assertEquals(ConversationNotificationScope.CUSTOM_FOR_THIS_CHAT, prefs.get(target, category))
        }

    /** Losing the optional migration index cannot suppress an otherwise deliverable message. */
    @Test
    fun channelCreationSurvivesAnUnavailableInventoryKey() {
        val context = appState().appContext
        NotificationChannels.ensureChannels(context)
        val shortcut = checkNotNull(conversationShortcutId(OTHER_ACCOUNT, old))
        val parent = NotificationChannelSpec.GROUP_MESSAGES.id
        try {
            ChatUpgradeResources.installKeyProvider(
                object : SecureStoreKeyProvider {
                    override fun secretKey(): Nothing = throw java.security.ProviderException("unavailable")
                },
            )
            val child =
                ConversationNotificationChannels.ensureConversationChannel(
                    context,
                    parent,
                    shortcut,
                    accountRef = OTHER_ACCOUNT,
                    groupIdHex = old,
                )
            assertEquals(ConversationNotificationChannels.conversationChannelId(parent, shortcut), child)
        } finally {
            installLocalStoreTestKeys()
        }
    }

    /** A channel created after bootstrap is the only local choice when the first background push arrives. */
    @Test
    fun firstHeadlessPostUsesOldChannelCreatedAfterStartup() =
        runTest {
            val app = appState()
            val context = app.appContext
            NotificationChannels.ensureChannels(context)
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            val parent = NotificationChannelSpec.GROUP_MESSAGES
            app.prepareChatPreferences(OTHER_ACCOUNT, old) { _, _ -> error("No predecessor yet") }

            fun post(id: String) =
                app.conversationNotificationRouting
                    .resolveForPost(
                        channel = parent,
                        conversationShortcutId = checkNotNull(conversationShortcutId(OTHER_ACCOUNT, id)),
                        conversationTitle = "Background",
                        primaryVibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
                        accountRef = OTHER_ACCOUNT,
                        groupIdHex = id,
                    ).channelId

            val original = post(old)
            val quiet = checkNotNull(manager.getNotificationChannel(original))
            quiet.importance = NotificationManager.IMPORTANCE_LOW
            manager.createNotificationChannel(quiet)
            assertEquals(setOf(old), ChatUpgradeResources(context).pending(OTHER_ACCOUNT))
            assertTrue(ChatUpgradeResources(context).pending(ACCOUNT).isEmpty())
            val reads = mutableListOf<Pair<String, String>>()
            app.prepareChatPreferences(OTHER_ACCOUNT, head) { account, id ->
                reads += account to id
                head
            }
            assertEquals(listOf(OTHER_ACCOUNT to old), reads)
            val child = post(head)
            assertTrue(child != original && child != parent.id)
            assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(child).importance)
            assertEquals(setOf(head), ChatUpgradeResources(context).pending(OTHER_ACCOUNT))
        }

    /** The original pin is valid across two upgrades, but its credentials die before the head is removed. */
    @Test
    fun oldLauncherAuthorityIsNeverRetargetedAndIsRevokedOnRemoval() =
        runTest {
            setPinnedConversationTestKey(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
            try {
                val app = appState()
                val tokens = PinnedConversationTokens.create(app.appContext)
                val first = old.repeat(8)
                val second = head.repeat(8)
                val last = "cc33".repeat(8)
                val pin = checkNotNull(tokens.issue(ACCOUNT, first))
                val peer = checkNotNull(tokens.issue(OTHER_ACCOUNT, first))
                val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
                app.moveChatPreferences(owner, first, second)
                app.moveChatPreferences(owner, second, last)
                val index = ChatUpgradeResources(app.appContext)
                assertEquals(setOf(first, second), index.predecessors(ACCOUNT, last))
                assertTrue(tokens.isValid(pin))
                app.withRevokedPinnedTarget(ACCOUNT, last) { assertFalse(tokens.isValid(pin)) }
                app.removePinnedConversationShortcuts(ACCOUNT, last)
                assertTrue(index.entries(ACCOUNT).isEmpty())
                assertTrue(tokens.isValid(peer))
            } finally {
                setPinnedConversationTestKey(null)
            }
        }

    /** Local removal between lookup and migration prevents recreating state for a deleted group. */
    @Test
    fun removedHeadRejectsLateLookup() =
        runTest {
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            val epoch = NotificationChannelWriteGuard.captureEpoch()
            val shortcut = checkNotNull(conversationShortcutId(ACCOUNT, head))
            app.saveAutoRead(ACCOUNT, old, true)
            synchronized(UserEventNotificationGroup.mutationLock) {
                NotificationChannelWriteGuard.recordConversationCleanup(setOf(shortcut))
            }
            app.moveChatPreferences(owner, old, head, epoch)
            assertNull(app.autoReadAt(ACCOUNT, head))
            assertTrue(ChatUpgradeResources(app.appContext).entries(ACCOUNT).isEmpty())
        }

    /** A slow first probe can finish after the second replacement has already been verified. */
    @Test
    fun lateFirstProbeMovesChoicesAllTheWayToLatestChat() =
        runTest {
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            val folder = checkNotNull(app.chatFolderPreferences.createFolder(ACCOUNT, "Late")).id
            app.chatFolderPreferences.setChatInFolder(ACCOUNT, folder, old, true)
            app.saveAutoRead(ACCOUNT, old, true)
            val latest = "cc33"
            app.moveChatPreferences(owner, head, latest)
            app.moveChatPreferences(owner, old, head)
            assertEquals(setOf(latest), ChatFolderPreferences(app.appContext).membershipFor(ACCOUNT, folder))
            assertTrue(appState().ttsAutoReadInGroup(latest, ACCOUNT))
            assertTrue(ChatUpgradeResources(app.appContext).pending(ACCOUNT).isEmpty())
        }

    /** Cleanup must follow the final head even if an older transfer is waiting for the recorder. */
    @Test
    fun pendingAliasesSurviveOutOfOrderReadsButNeverReturnAfterWipe() {
        val index = ChatUpgradeResources(appState().appContext)
        val final = "ccee"
        index.remember(ACCOUNT, listOf(old)) { false }
        assertTrue(index.entries(ACCOUNT).isEmpty())
        assertEquals(final, index.begin(ACCOUNT, head, final) { true })
        assertEquals(final, index.begin(ACCOUNT, old, head) { true })
        assertEquals(setOf(old, head), index.predecessors(ACCOUNT, final))
        assertEquals(setOf(old, head), index.pending(ACCOUNT))
        index.complete(ACCOUNT, old, head) { true }
        assertTrue(old in index.pending(ACCOUNT))
        index.complete(ACCOUNT, old, final) { true }
        assertEquals(setOf(head), index.pending(ACCOUNT))
        assertTrue(index.forget(ACCOUNT, setOf(old, head)))
        index.complete(ACCOUNT, head, final) { true }
        assertNull(index.begin(ACCOUNT, old, final) { false })
        assertTrue(index.entries(ACCOUNT).isEmpty())
    }

    /** Either folder map alone must be enough to find a retired id. */
    @Test
    fun exclusionsAndManualChatsAreDiscoverableAfterRestart() =
        runTest {
            val app = appState()
            val folders = app.chatFolderPreferences
            val id = checkNotNull(folders.createFolder(ACCOUNT, "Example")).id
            folders.excludeChat(ACCOUNT, id, old)
            folders.setChatInFolder(ACCOUNT, id, head, true)
            assertEquals(setOf(old, head), appState().chatPreferenceIds(ACCOUNT, emptyList()))
            assertTrue(app.chatPreferenceIds(OTHER_ACCOUNT, emptyList()).isEmpty())
        }

    /** Create a quiet Android conversation channel whose successor must inherit its importance. */
    private fun seedUpgradeChannel(
        app: WhiteNoiseAppState,
        parent: NotificationChannelSpec,
        shortcut: String,
    ): NotificationManager {
        val context = app.appContext
        NotificationChannels.ensureChannels(context)
        val channelId = ConversationNotificationChannels.conversationChannelId(parent.id, shortcut)
        val channel = NotificationChannel(channelId, "Before upgrade", NotificationManager.IMPORTANCE_LOW)
        channel.setConversationId(parent.id, shortcut)
        return checkNotNull(context.getSystemService(NotificationManager::class.java)).also {
            it.createNotificationChannel(channel)
        }
    }

    /** Wait for the admitted job to finish and verify retirement stopped the durable move. */
    private suspend fun assertStoppedRetry(invalidate: (WhiteNoiseAppState) -> Unit) {
        val app = appState()
        val scope = checkNotNull(app.mutationsScope.coroutineContext[Job])
        val key = MigrationWriteKey(5)
        MemberMutePreferences.installKeyProvider(key)
        try {
            val member = "cc44"
            app.memberMutePreferences.setMuted(ACCOUNT, old, member, muted = true)
            app.memberMutePreferences.awaitPendingWrites()
            val before = scope.children.toSet()
            key.available = false
            app.prepareChatPreferences(ACCOUNT, head) { _, id -> head.takeIf { id == old } }
            assertTrue(key.rejections.get() > 0)
            val retries = scope.children.toSet() - before
            assertEquals("the failed move must schedule one retry", 1, retries.size)
            val scheduled = retries.single()
            invalidate(app)
            key.available = true
            awaitChatUpgradeMigration("retired work exits") { scheduled.isCompleted }
            assertFalse(app.memberMutePreferences.isMuted(ACCOUNT, head, member))
        } finally {
            installLocalStoreTestKeys()
        }
    }

    /** Fails a single store after its original choice has been persisted. */
    private class MigrationWriteKey(
        seed: Byte,
    ) : SecureStoreKeyProvider {
        private val workingKey = localStoreTestKey(seed)
        val rejections = AtomicInteger()

        @Volatile
        var available = true

        /** Records that the migration reached the disabled store. */
        override fun secretKey(): javax.crypto.SecretKey {
            if (!available) {
                rejections.incrementAndGet()
                throw KeyStoreException("migration test rejects the write")
            }
            return workingKey.secretKey()
        }
    }

    /** Saves [account]'s Read messages aloud choice for chat [group]. */
    private suspend fun WhiteNoiseAppState.saveAutoRead(
        account: String,
        group: String,
        on: Boolean,
    ) = saveSetting(TTS_AUTO_READ_SETTING, chatOf(account, group), on).getOrThrow()

    /** [account]'s own Read messages aloud choice for chat [group], or null when it inherits. */
    private fun WhiteNoiseAppState.autoReadAt(
        account: String,
        group: String,
    ) = scopedSettings.explicit(TTS_AUTO_READ_SETTING, chatOf(account, group))

    private fun WhiteNoiseAppState.chatOf(
        account: String,
        group: String,
    ) = SettingScope.Chat(checkNotNull(settingOwner(account)), group)
}
