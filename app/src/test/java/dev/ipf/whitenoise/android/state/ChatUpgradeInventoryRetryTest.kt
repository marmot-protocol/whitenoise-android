package dev.ipf.whitenoise.android.state

import android.app.NotificationChannel
import android.app.NotificationManager
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.notifications.NotificationProfile
import dev.ipf.whitenoise.android.notifications.NotificationProfileChat
import dev.ipf.whitenoise.android.notifications.NotificationProfilePreferences
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
import kotlinx.coroutines.CompletableDeferred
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

/** A chat upgrade that could not be saved finishes by itself in the same session. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeInventoryRetryTest {
    private val old = "aa11"
    private val head = "bb22"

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
            val chats = attachedChats(app)
            try {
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

    /**
     * A recorded move resumes from memory while the key is unavailable, but its custom channel needs a new inventory
     * entry first. The backoff alone must copy that channel once the key is back.
     */
    @Test
    fun aChannelTheInventoryCouldNotRecordIsCopiedOnceTheKeyIsBack() =
        runTest {
            val provider = FailableKeyProvider()
            ChatUpgradeResources.installKeyProvider(provider)
            val app = appState()
            val manager = checkNotNull(app.appContext.getSystemService(NotificationManager::class.java))
            NotificationChannels.ensureChannels(app.appContext)
            val parent = NotificationChannelSpec.REACTIONS.id
            val source = checkNotNull(conversationShortcutId(ACCOUNT, old))
            val target = checkNotNull(conversationShortcutId(ACCOUNT, head))
            val custom =
                NotificationChannel(
                    ConversationNotificationChannels.conversationChannelId(parent, source),
                    "Source",
                    NotificationManager.IMPORTANCE_LOW,
                )
            custom.setConversationId(parent, source)
            manager.createNotificationChannel(custom)
            val replacement = ConversationNotificationChannels.conversationChannelId(parent, target)
            val resources = app.conversationAlertPreferences.resources
            assertEquals(head, resources.begin(ACCOUNT, old, head) { true })
            val chats = attachedChats(app)
            try {
                provider.available = false
                chats.restoreChatUpgrades(emptyMap())
                assertNull(manager.getNotificationChannel(replacement))
                assertTrue(chats.upgrades.hasScheduledDiscoveryRetry())

                provider.available = true
                // The channel appears before its entry is saved as done, so wait for the entry.
                awaitOnMainLooper { old !in resources.pending(ACCOUNT) }
                awaitOnMainLooper { !chats.upgrades.hasScheduledDiscoveryRetry() }
                assertEquals(
                    NotificationManager.IMPORTANCE_LOW,
                    manager.getNotificationChannel(replacement).importance,
                )
            } finally {
                provider.available = true
                app.attachChatsController(null)
                chats.onCleared()
                installLocalStoreTestKeys()
            }
        }

    /**
     * A recorded move resumes from memory, and so does the profile that allows the old chat. Saving that profile is
     * the first step that needs a key, so its failure alone must keep the retry, however long the key is away.
     */
    @Test
    fun aNotificationProfileThatCouldNotBeSavedIsMovedOnceTheKeyIsBack() =
        runTest {
            val profile =
                NotificationProfile(
                    id = "work",
                    name = "Work",
                    allowedChats = setOf(NotificationProfileChat(ACCOUNT, old)),
                    allowMentions = false,
                    schedule = null,
                    createdAtMs = 1L,
                )
            assertMoveFinishesAfterOutage(
                install = NotificationProfilePreferences::installKeyProvider,
                prepare = { app -> assertTrue(app.notificationProfiles.save(profile)) },
                chat = { app ->
                    app.notificationProfiles.state.value.profiles
                        .single { it.id == profile.id }
                        .allowedChats
                        .single()
                        .groupIdHex
                },
            )
        }

    /** Folders are read from memory as well, and their failure ends the move before any later step runs. */
    @Test
    fun aFolderThatCouldNotBeSavedIsMovedOnceTheKeyIsBack() =
        runTest {
            var folder = ""
            assertMoveFinishesAfterOutage(
                install = ChatFolderSecureStore::installKeyProvider,
                prepare = { app ->
                    folder = checkNotNull(app.chatFolderPreferences.createFolder(ACCOUNT, "Private")).id
                    app.chatFolderPreferences.setChatInFolder(ACCOUNT, folder, old, true)
                },
                chat = { app -> app.chatFolderPreferences.membershipFor(ACCOUNT, folder).single() },
            )
        }

    /** Records the move, makes the key of one more store unavailable for longer than the limited retries last. */
    private suspend fun assertMoveFinishesAfterOutage(
        install: (SecureStoreKeyProvider?) -> Unit,
        prepare: suspend (WhiteNoiseAppState) -> Unit,
        chat: (WhiteNoiseAppState) -> String,
    ) {
        val provider = FailableKeyProvider()
        ChatUpgradeResources.installKeyProvider(provider)
        install(provider)
        val app = appState()
        prepare(app)
        assertEquals(head, app.conversationAlertPreferences.resources.begin(ACCOUNT, old, head) { true })
        val chats = attachedChats(app)
        try {
            val attempts = AtomicInteger()
            chats.upgrades.discoveryRetryDelayMillis = {
                attempts.incrementAndGet()
                1L
            }
            provider.available = false
            chats.restoreChatUpgrades(emptyMap())
            assertTrue(chats.upgrades.hasScheduledDiscoveryRetry())
            awaitOnMainLooper { attempts.get() > 9 }
            assertEquals(old, chat(app))

            provider.available = true
            // The chat moves before the entry is saved as done, so wait for both.
            awaitOnMainLooper { chat(app) == head }
            awaitOnMainLooper { old !in app.conversationAlertPreferences.resources.pending(ACCOUNT) }
            awaitOnMainLooper { !chats.upgrades.hasScheduledDiscoveryRetry() }
        } finally {
            provider.available = true
            app.attachChatsController(null)
            chats.onCleared()
            installLocalStoreTestKeys()
        }
    }

    /** Once the key is back, the first retry cannot read the old chat. The next one must still finish the move. */
    @Test
    fun aFailedReadDuringARetryKeepsTheRetry() =
        runTest {
            val provider = FailableKeyProvider()
            ChatUpgradeResources.installKeyProvider(provider)
            val app = appState()
            app.saveAutoRead(ACCOUNT, old, true)
            app.conversationAlertPreferences.resources.remember(ACCOUNT, listOf(old)) { true }
            val chats = attachedChats(app)
            try {
                provider.available = false
                chats.restoreChatUpgrades(emptyMap())
                assertTrue(chats.upgrades.hasScheduledDiscoveryRetry())

                provider.available = true
                val readsAfterwards = AtomicInteger()
                val answer = chats.upgrades.read
                chats.upgrades.read = { account, id ->
                    if (readsAfterwards.getAndIncrement() == 0) throw MarmotKitException.GroupHydrationPending(id)
                    answer(account, id)
                }
                awaitOnMainLooper { app.autoReadAt(ACCOUNT, head) == true }
                assertEquals(2, readsAfterwards.get())
                awaitOnMainLooper { !chats.upgrades.hasScheduledDiscoveryRetry() }
            } finally {
                provider.available = true
                app.attachChatsController(null)
                chats.onCleared()
                installLocalStoreTestKeys()
            }
        }

    /** A chat that stays unreadable must not be read forever, and one that is gone needs no second read. */
    @Test
    fun readsThatKeepFailingAreRetriedOnlyAFewTimes() =
        runTest {
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            app.saveAutoRead(ACCOUNT, old, true)
            val chats = attachedChats(app)
            val reads = AtomicInteger()
            var failure: (String) -> Exception = { MarmotKitException.UnknownGroup(it) }
            chats.upgrades.read = { _, id ->
                reads.incrementAndGet()
                throw failure(id)
            }
            try {
                chats.restoreChatUpgrades(emptyMap())
                assertEquals(1, reads.get())
                assertFalse(chats.upgrades.hasScheduledDiscoveryRetry())

                failure = { MarmotKitException.GroupHydrationPending(it) }
                chats.restoreChatUpgrades(emptyMap())
                assertTrue(chats.upgrades.hasScheduledDiscoveryRetry())
                awaitOnMainLooper { !app.chatMuteOwner.upgrades.needsDiscoveryRetry(ACCOUNT, owner) }
                assertEquals("one read, then seven retries", 1 + 8, reads.get())
                assertFalse(chats.upgrades.hasScheduledDiscoveryRetry())
            } finally {
                app.attachChatsController(null)
                chats.onCleared()
            }
        }

    /** Reads can fail for longer than the limited retries last, but a move that was not saved must not be given up. */
    @Test
    fun readsThatKeepFailingDoNotEndTheRetryOfAnUnsavedMove() =
        runTest {
            val provider = FailableKeyProvider()
            ChatUpgradeResources.installKeyProvider(provider)
            val app = appState()
            app.saveAutoRead(ACCOUNT, old, true)
            app.conversationAlertPreferences.resources.remember(ACCOUNT, listOf(old)) { true }
            val chats = attachedChats(app)
            chats.upgrades.discoveryRetryDelayMillis = { 1L }
            try {
                provider.available = false
                chats.restoreChatUpgrades(emptyMap())
                assertTrue(chats.upgrades.hasScheduledDiscoveryRetry())

                provider.available = true
                val failedReads = AtomicInteger()
                val answer = chats.upgrades.read
                chats.upgrades.read = { account, id ->
                    if (failedReads.getAndIncrement() < 20) throw MarmotKitException.GroupHydrationPending(id)
                    answer(account, id)
                }
                awaitOnMainLooper { app.autoReadAt(ACCOUNT, head) == true }
                awaitOnMainLooper { !chats.upgrades.hasScheduledDiscoveryRetry() }
            } finally {
                provider.available = true
                app.attachChatsController(null)
                chats.onCleared()
                installLocalStoreTestKeys()
            }
        }

    /** Each full snapshot starts its own pass, so a slow earlier one may finish after a later one has failed. */
    @Test
    fun anEarlierPassKeepsTheRetryOfALaterPassThatFailed() =
        runTest {
            val provider = FailableKeyProvider()
            ChatUpgradeResources.installKeyProvider(provider)
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            // Reads take a lock picked by the id, and this one does not share the lock of [old].
            val other = "cd35"
            app.saveAutoRead(ACCOUNT, other, true)
            val chats = attachedChats(app)
            val otherRead = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val answer = chats.upgrades.read
            chats.upgrades.read = { account, id ->
                if (id == other && otherRead.complete(Unit)) release.await()
                answer(account, id)
            }
            try {
                val earlier = async(start = CoroutineStart.UNDISPATCHED) { chats.restoreChatUpgrades(emptyMap()) }
                otherRead.await()
                app.saveAutoRead(ACCOUNT, other, null)
                app.saveAutoRead(ACCOUNT, old, true)
                app.conversationAlertPreferences.resources.remember(ACCOUNT, listOf(old)) { true }
                provider.available = false
                chats.restoreChatUpgrades(emptyMap())
                assertTrue(chats.upgrades.hasScheduledDiscoveryRetry())

                release.complete(Unit)
                earlier.await()
                assertTrue(app.chatMuteOwner.upgrades.needsDiscoveryRetry(ACCOUNT, owner))
                assertTrue(chats.upgrades.hasScheduledDiscoveryRetry())

                provider.available = true
                awaitOnMainLooper { app.autoReadAt(ACCOUNT, head) == true }
                awaitOnMainLooper { !app.chatMuteOwner.upgrades.needsDiscoveryRetry(ACCOUNT, owner) }
            } finally {
                provider.available = true
                app.attachChatsController(null)
                chats.onCleared()
                installLocalStoreTestKeys()
            }
        }

    /** A bound chat list that only knows [head], reads it as the successor of [old], and retries quickly. */
    private fun attachedChats(app: WhiteNoiseAppState): ChatsController {
        val successor = InviteAcceptanceTestData.group(false, null).copy(groupIdHex = head)
        val chats = ChatsController(app, ACCOUNT) { _, _ -> emptyList() }
        app.attachChatsController(chats)
        chats.groupRecordsById = mapOf(head to successor)
        chats.upgrades.read = { _, id ->
            if (id == old) successor else InviteAcceptanceTestData.group(false, null).copy(groupIdHex = id)
        }
        chats.upgrades.discoveryRetryDelayMillis = { 25L }
        return chats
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
}

/** A key that can become unavailable, like Android Keystore after a fault. */
internal class FailableKeyProvider : SecureStoreKeyProvider {
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

    @Volatile var available = true

    /** Fails like a Keystore that is not ready until [available] is set. */
    override fun secretKey(): javax.crypto.SecretKey {
        if (!available) throw java.security.ProviderException("unavailable")
        return key
    }
}

/** Saves [account]'s Read messages aloud choice for chat [group]. */
internal suspend fun WhiteNoiseAppState.saveAutoRead(
    account: String,
    group: String,
    on: Boolean?,
) = saveSetting(TTS_AUTO_READ_SETTING, chatOf(account, group), on).getOrThrow()

/** [account]'s own Read messages aloud choice for chat [group], or null when it inherits. */
internal fun WhiteNoiseAppState.autoReadAt(
    account: String,
    group: String,
) = scopedSettings.explicit(TTS_AUTO_READ_SETTING, chatOf(account, group))

private fun WhiteNoiseAppState.chatOf(
    account: String,
    group: String,
) = SettingScope.Chat(checkNotNull(settingOwner(account)), group)
