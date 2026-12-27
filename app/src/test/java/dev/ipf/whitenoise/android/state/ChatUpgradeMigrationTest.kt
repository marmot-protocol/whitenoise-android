package dev.ipf.whitenoise.android.state

import android.app.NotificationChannel
import android.app.NotificationManager
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.media.sandbox.localStoreTestKey
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.ConversationNotificationRoutingPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationScope
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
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
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    /**
     * The inventory is served from memory while its key is unavailable, so discovery finds the old chat but the move
     * cannot be saved. The backoff alone must finish it once the key is back.
     */
    @Test
    fun aMoveTheInventoryCouldNotSaveIsRetriedUntilTheKeyIsBack() =
        runTest {
            val provider = FailableKeyProvider()
            ChatUpgradeResources.installKeyProvider(provider)
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            app.saveAutoRead(ACCOUNT, old, true)
            app.conversationAlertPreferences.resources.remember(ACCOUNT, listOf(old)) { true }
            val successor = InviteAcceptanceTestData.group(false, null).copy(groupIdHex = head)
            val chats = ChatsController(app, ACCOUNT) { _, _ -> emptyList() }
            app.attachChatsController(chats)
            try {
                chats.groupRecordsById = mapOf(head to successor)
                chats.upgrades.read = { _, id ->
                    if (id == old) successor else InviteAcceptanceTestData.group(false, null).copy(groupIdHex = id)
                }
                val attempts = CopyOnWriteArrayList<Int>()
                chats.upgrades.discoveryRetryDelayMillis = { attempt ->
                    attempts += attempt
                    25L
                }
                provider.available = false
                chats.restoreChatUpgrades(emptyMap())
                assertTrue(app.chatMuteOwner.upgrades.needsDiscoveryRetry(ACCOUNT, owner))
                assertTrue(chats.upgrades.hasScheduledDiscoveryRetry())
                assertNull(app.autoReadAt(ACCOUNT, head))
                // A retry that fails as well keeps growing the backoff instead of starting over.
                awaitOnMainLooper { attempts.size >= 3 }
                assertEquals(listOf(0, 1, 2), attempts.take(3))

                provider.available = true
                awaitOnMainLooper { app.autoReadAt(ACCOUNT, head) == true }
                awaitOnMainLooper { !app.chatMuteOwner.upgrades.needsDiscoveryRetry(ACCOUNT, owner) }
                assertNull(app.autoReadAt(ACCOUNT, old))
                assertFalse(chats.upgrades.hasScheduledDiscoveryRetry())
            } finally {
                provider.available = true
                app.attachChatsController(null)
                chats.onCleared()
                installLocalStoreTestKeys()
            }
        }

    /** Transient read and write failures must leave the notification receiver able to retry. */
    @Test
    fun notificationSessionRetriesUnavailableInventoryAndFailedMove() =
        runTest {
            val provider = FailableKeyProvider()
            try {
                // Saved by an earlier process, so this one has nothing cached when the key is unavailable.
                ChatUpgradeResources.installKeyProvider(localStoreTestKey(0))
                ChatUpgradeResources(appState().appContext).remember(OTHER_ACCOUNT, listOf(old)) { true }
                ChatUpgradeResources.installKeyProvider(provider)
                val app = appState()
                val resources = app.conversationAlertPreferences.resources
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

    /** The inventory stays readable from memory when its key fails, but nothing moves before the move is saved. */
    @Test
    fun unavailableKeyStopsANewMoveEvenWhenTheInventoryIsInMemory() =
        runTest {
            val provider = FailableKeyProvider()
            ChatUpgradeResources.installKeyProvider(provider)
            try {
                val app = appState()
                val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
                val resources = app.conversationAlertPreferences.resources
                resources.remember(ACCOUNT, listOf(old)) { true }
                app.saveAutoRead(ACCOUNT, old, true)

                provider.available = false
                assertFalse(app.moveChatPreferences(owner, old, head))
                assertEquals(mapOf(old to old), resources.entries(ACCOUNT))
                assertEquals(true, app.autoReadAt(ACCOUNT, old))
                assertNull(app.autoReadAt(ACCOUNT, head))

                provider.available = true
                assertTrue(app.moveChatPreferences(owner, old, head))
                assertEquals(true, app.autoReadAt(ACCOUNT, head))
                assertTrue(resources.pending(ACCOUNT).isEmpty())
            } finally {
                installLocalStoreTestKeys()
            }
        }

    /** A move saved earlier may continue without the key, but stays pending until its completion is saved. */
    @Test
    fun recordedMoveStaysPendingUntilTheKeyReturns() =
        runTest {
            val provider = FailableKeyProvider()
            ChatUpgradeResources.installKeyProvider(provider)
            try {
                val app = appState()
                val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
                val resources = app.conversationAlertPreferences.resources
                app.saveAutoRead(ACCOUNT, old, true)
                assertEquals(head, resources.begin(ACCOUNT, old, head) { true })

                provider.available = false
                app.moveChatPreferences(owner, old, head)
                assertEquals(setOf(old), resources.pending(ACCOUNT))
                assertEquals(true, app.autoReadAt(ACCOUNT, head))

                provider.available = true
                app.saveAutoRead(ACCOUNT, head, false)
                assertTrue(app.moveChatPreferences(owner, old, head))
                assertEquals(false, app.autoReadAt(ACCOUNT, head))
                assertTrue(resources.pending(ACCOUNT).isEmpty())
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

    /** A key that can become unavailable, like Android Keystore after a fault. */
    private class FailableKeyProvider : SecureStoreKeyProvider {
        private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

        @Volatile var available = true

        /** Fails like a Keystore that is not ready until [available] is set. */
        override fun secretKey(): javax.crypto.SecretKey {
            if (!available) throw java.security.ProviderException("unavailable")
            return key
        }
    }

    /** Lets background work and delayed main-thread tasks run until [condition] holds. */
    private fun awaitOnMainLooper(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            shadowOf(RuntimeEnvironment.getApplication().mainLooper).idleFor(Duration.ofMillis(10L))
            assertTrue("Timed out waiting for main looper condition", System.nanoTime() < deadline)
            Thread.sleep(10L)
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
