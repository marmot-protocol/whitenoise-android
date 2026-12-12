package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.notifications.NotificationIdentityPictureSources
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationLateLoadersTest {
    private val picture: Bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)

    @Test
    fun missingUrlPicturesLoadOnlyThroughLoaders() =
        runBlocking {
            val requested = mutableListOf<Pair<String, MediaTrustDomain>>()
            val sources =
                lateLoaders(
                    conversationUrl = GROUP_URL,
                    senderUrl = SENDER_URL,
                    row = { LateRowIdentity(null, null) },
                    encryptedGroupLoader = { error("a group picture with a URL decrypts nothing") },
                    urlLoader = { url, domain, group ->
                        assertEquals(url == GROUP_URL, group)
                        requested += url to domain
                        suspend { picture }
                    },
                )
            assertEquals(listOf(GROUP_URL to GROUP_DOMAIN, SENDER_URL to SENDER_DOMAIN), requested)
            assertSame(picture, sources.conversationLoader?.invoke())
            assertSame(picture, sources.senderLoader?.invoke())
            assertTrue("no slot falls back to its raw URL", sources.hasConversationLoader)
        }

    @Test
    fun groupPictureWithoutAUrlGetsTheEncryptedLoader() =
        runBlocking {
            val encrypted: suspend () -> Bitmap? = { picture }
            val sources = lateLoaders(encryptedGroupLoader = { encrypted })
            assertSame(encrypted, sources.conversationLoader)
        }

    @Test
    fun directChatWithoutAUrlGetsNoEncryptedLoader() =
        runBlocking {
            val sources =
                lateLoaders(isDm = true, encryptedGroupLoader = { error("a direct chat has no group picture") })
            assertNull(sources.conversationLoader)
        }

    @Test
    fun shownConversationPictureGetsNoUrlLoader() =
        runBlocking {
            val sources =
                lateLoaders(
                    conversation = picture,
                    conversationUrl = GROUP_URL,
                    encryptedGroupLoader = { error("a shown picture decrypts nothing") },
                    urlLoader = { _, _, _ -> error("a shown picture is never fetched") },
                )
            assertNull(sources.conversationLoader)
        }

    @Test
    fun rowsStoredLoaderAndPeerAreCarried() =
        runBlocking {
            val stored: suspend () -> Bitmap? = { picture }
            val withStored =
                lateLoaders(isDm = true, row = { LateRowIdentity(stored, PEER) }, encryptedGroupLoader = { null })
            val peerOnly =
                lateLoaders(isDm = true, row = { LateRowIdentity(null, PEER) }, encryptedGroupLoader = { null })
            assertSame(stored, withStored.storedConversationLoader)
            assertEquals(PEER, withStored.identityContact)
            assertFalse("no picture can change", peerOnly.mayUpdatePictures)
            assertTrue("but the peer may still need recording", peerOnly.mayRefresh)
        }

    @Test
    fun settledConversationPictureReadsNoRow() =
        runBlocking {
            for ((reaction, storedShown) in listOf(true to false, false to true)) {
                val sources =
                    lateLoaders(
                        senderUrl = SENDER_URL,
                        reactorOnly = reaction,
                        storedShown = storedShown,
                        row = { error("a settled conversation picture reads no row") },
                        encryptedGroupLoader = { error("a settled conversation picture decrypts nothing") },
                        urlLoader = { _, _, _ -> suspend { picture } },
                    )
                assertNull(sources.storedConversationLoader)
                assertNull(sources.identityContact)
                assertSame(picture, sources.senderLoader?.invoke())
            }
        }

    @Test
    fun lockCheckedLoaderStartsNothingWhileLocked() =
        runBlocking {
            val loader =
                lockCheckedPictureLoader(SENDER_URL, SENDER_DOMAIN, locked = { true }) { _, _ ->
                    error("nothing starts behind the lock")
                }
            assertNull(loader())
        }

    @Test
    fun lockCheckedLoaderDropsAPictureThatFinishesBehindTheLock() =
        runBlocking {
            var locked = false
            val lockedMidLoad =
                lockCheckedPictureLoader(SENDER_URL, SENDER_DOMAIN, locked = { locked }) { _, _ ->
                    locked = true
                    picture
                }
            assertNull(lockedMidLoad())
            locked = false
            val unlocked = lockCheckedPictureLoader(SENDER_URL, SENDER_DOMAIN, locked = { locked }) { _, _ -> picture }
            assertSame(picture, unlocked())
        }

    private suspend fun lateLoaders(
        conversation: Bitmap? = null,
        conversationUrl: String? = null,
        senderUrl: String? = null,
        isDm: Boolean = false,
        reactorOnly: Boolean = false,
        storedShown: Boolean = false,
        row: suspend () -> LateRowIdentity? = { null },
        encryptedGroupLoader: suspend () -> (suspend () -> Bitmap?)? = { null },
        urlLoader: (String, MediaTrustDomain, Boolean) -> suspend () -> Bitmap? =
            { _, _, _ -> error("no URL to load") },
    ) = NotificationIdentityPictureSources(
        conversationBitmap = conversation,
        conversationUrl = conversationUrl,
        senderBitmap = null,
        senderUrl = senderUrl,
        conversationDomain = GROUP_DOMAIN,
        senderDomain = SENDER_DOMAIN,
    ).withLateLoaders(isDm, reactorOnly, storedShown, row, encryptedGroupLoader, urlLoader)

    private companion object {
        const val GROUP_URL = "https://example.invalid/group.png"
        const val SENDER_URL = "https://example.invalid/sender.png"
        val PEER = "a".repeat(64)
        val GROUP_DOMAIN = MediaTrustDomain.conversation("account-a", "group-a")
        val SENDER_DOMAIN = MediaTrustDomain.publicProfiles("account-a")
    }
}
