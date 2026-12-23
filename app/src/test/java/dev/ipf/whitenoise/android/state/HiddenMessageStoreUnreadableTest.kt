package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.security.ProviderException
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Messages removed with "Delete for me" stay hidden while the encrypted hidden-message store cannot be read, and the
 * real hide list applies on its own once the store opens again (#5909).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class HiddenMessageStoreUnreadableTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val securePreferences =
        context.getSharedPreferences(MessageHideSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val keystoreLocked = AtomicBoolean(false)
    private val keyProvider =
        object : SecureStoreKeyProvider {
            private val key = SecretKeySpec(ByteArray(32) { (it + 59).toByte() }, "AES")

            override fun secretKey(): SecretKey = if (keystoreLocked.get()) throw ProviderException("locked") else key
        }
    private val groupId = conversationTimelineTestGroup().groupIdHex
    private val visible = hydratedRecord(hexId(1), 10uL, "still here")
    private val hidden = hydratedRecord(hexId(2), 20uL, "deleted for me")

    /** Installs the switchable key and starts from an empty hidden-message store. */
    @Before
    fun installSwitchableKey() {
        securePreferences.edit().clear().commit()
        MessageHideSecureStore.installKeyProvider(keyProvider)
    }

    /** Removes the sealed payload and restores the shared test keys. */
    @After
    fun restoreKeys() {
        securePreferences.edit().clear().commit()
        installLocalStoreTestKeys()
    }

    /** A cold, unreadable store withholds the timeline, and the first reread publishes it filtered, with no event. */
    @Test
    fun unreadableStoreNeverPublishesHiddenRowAndRecoversWithoutNewEvent() =
        runBlocking {
            val payload = sealHideListOutsideReadCache(hidden.messageIdHex)
            keystoreLocked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                controller.appState.attachConversationController(controller)
                assertNull(controller.appState.hiddenMessageIdsInGroupOrNull(ACCOUNT, groupId))
                assertTrue(controller.timelineIds().isEmpty())

                keystoreLocked.set(false)
                idleMainLooperUntil(Duration.ofSeconds(1)) { visible.messageIdHex in controller.timelineIds() }

                assertEquals(listOf(visible.messageIdHex), controller.timelineIds())
                val recovered = controller.appState.hiddenMessageIdsInGroupOrNull(ACCOUNT, groupId)
                assertEquals(setOf(hidden.messageIdHex), recovered)
                assertEquals(payload, securePreferences.getString(PAYLOAD_KEY, null))
            }
        }

    /** A store that never opens keeps the hidden row out after the retry gives up, and keeps its payload intact. */
    @Test
    fun permanentlyUnreadableStoreKeepsHiddenRowOutAndPayloadIntact() =
        runBlocking {
            val payload = sealHideListOutsideReadCache(hidden.messageIdHex)
            keystoreLocked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                controller.appState.attachConversationController(controller)
                val everyRetry = Duration.ofMillis(HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS.sum())
                shadowOf(Looper.getMainLooper()).idleFor(everyRetry)
                shadowOf(Looper.getMainLooper()).idle()

                assertTrue(hidden.messageIdHex !in controller.timelineIds())
                assertNull(controller.appState.hiddenMessageIdsInGroupOrNull(ACCOUNT, groupId))
                assertEquals(payload, securePreferences.getString(PAYLOAD_KEY, null))
            }
        }

    /** A mounted conversation keeps rereading after the first retry budget, so a longer outage still recovers. */
    @Test
    fun mountedConversationRecoversAfterTheFirstRetryBudget() =
        runBlocking {
            sealHideListOutsideReadCache(hidden.messageIdHex)
            keystoreLocked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                controller.appState.attachConversationController(controller)
                exhaustFirstRetryBudget()
                assertTrue(controller.timelineIds().isEmpty())

                keystoreLocked.set(false)
                idleMainLooperUntil(Duration.ofMillis(HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS.last())) {
                    visible.messageIdHex in controller.timelineIds()
                }

                assertEquals(listOf(visible.messageIdHex), controller.timelineIds())
            }
        }

    /** Once the retry has stopped, the next read that opens a pending key publishes its list to observers. */
    @Test
    fun successfulReadOfAPendingKeyPublishesTheRecoveredList() =
        runBlocking {
            sealHideListOutsideReadCache(hidden.messageIdHex)
            keystoreLocked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                val appState = controller.appState
                val key = checkNotNull(MessageHidePreferences.preferenceKey(ACCOUNT, groupId))
                exhaustFirstRetryBudget()
                assertNull(appState.hiddenMessageIdsByAccountGroup[key])

                keystoreLocked.set(false)
                assertEquals(setOf(hidden.messageIdHex), appState.hiddenMessageIdsInGroupOrNull(ACCOUNT, groupId))
                idleMainLooperUntil(Duration.ZERO) { appState.hiddenMessageIdsByAccountGroup[key] != null }

                assertEquals(setOf(hidden.messageIdHex), appState.hiddenMessageIdsByAccountGroup[key]?.value)
            }
        }

    /** With nothing stored, a locked Keystore is never consulted, so the chat opens at once. */
    @Test
    fun emptyStoreOpensTimelineWithoutKeystore() =
        runBlocking {
            keystoreLocked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                assertEquals(listOf(visible.messageIdHex, hidden.messageIdHex), controller.timelineIds())
            }
        }

    /**
     * Seals a hide list holding [messageIdHex] through a non-caching store and copies it into the real store file,
     * so the process-wide decrypted cache has never seen this ciphertext and the next read must open it.
     */
    private fun sealHideListOutsideReadCache(messageIdHex: String): String {
        val scratch = context.getSharedPreferences("hidden-message-unreadable-seal", Context.MODE_PRIVATE)
        val sealer =
            KeystoreSecureStore(
                context = null,
                fileName = "hidden-message-unreadable-seal",
                keyProvider = keyProvider,
                backingPreferences = scratch,
            )
        val key = checkNotNull(MessageHidePreferences.preferenceKey(ACCOUNT, groupId))
        assertTrue(sealer.replaceAllDurably(mapOf(key to checkNotNull(encodeJsonStringSet(setOf(messageIdHex))))))
        val payload = checkNotNull(scratch.getString(PAYLOAD_KEY, null))
        scratch.edit().clear().commit()
        securePreferences.edit().putString(PAYLOAD_KEY, payload).commit()
        return payload
    }

    /** The published timeline's message ids in display order. */
    private fun ConversationController.timelineIds(): List<String> = timeline.map { it.record.messageIdHex }

    /**
     * Steps through every delay of the first retry round and lets each reread land before the next, so the round has
     * really run out. One long idle would race ahead of rereads still on the IO dispatcher.
     */
    private fun exhaustFirstRetryBudget() {
        for (delayMillis in HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(delayMillis))
            repeat(REREAD_SETTLE_POLLS) {
                Thread.sleep(POLL_MILLIS)
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    /** Advances the main looper by [advance], then lets the reread's background read land until [condition] holds. */
    private fun idleMainLooperUntil(
        advance: Duration,
        condition: () -> Boolean,
    ) {
        shadowOf(Looper.getMainLooper()).idleFor(advance)
        val deadline = System.currentTimeMillis() + WAIT_MILLIS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "hidden-message store did not recover" }
            Thread.sleep(POLL_MILLIS)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private companion object {
        const val ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
        const val PAYLOAD_KEY = "payload"
        const val WAIT_MILLIS = 5_000L
        const val POLL_MILLIS = 5L
        const val REREAD_SETTLE_POLLS = 20
    }
}
