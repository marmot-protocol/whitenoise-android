package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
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
import javax.crypto.spec.SecretKeySpec

/** Discovery notices an unavailable key although the inventory is kept in memory, and finishes once it is back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeInventoryRetryTest {
    private val old = "aa11"
    private val head = "bb22"

    /**
     * The inventory was read and written before its key went away, so a copy is in memory. Discovery must still fail
     * and schedule its retry, which alone finishes the move once the key is back.
     */
    @Test
    fun discoveryRetriesUntilTheInventoryKeyIsBack() =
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
private class FailableKeyProvider : SecureStoreKeyProvider {
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

    @Volatile var available = true

    /** Fails like a Keystore that is not ready until [available] is set. */
    override fun secretKey(): javax.crypto.SecretKey {
        if (!available) throw java.security.ProviderException("unavailable")
        return key
    }
}

/** Saves [account]'s Read messages aloud choice for chat [group]. */
private suspend fun WhiteNoiseAppState.saveAutoRead(
    account: String,
    group: String,
    on: Boolean?,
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
