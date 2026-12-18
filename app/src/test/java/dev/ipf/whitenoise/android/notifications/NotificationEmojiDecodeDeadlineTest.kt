package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

private const val EMOJI_ARTWORK_DEADLINE_MS = 250L

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationEmojiDecodeDeadlineTest {
    /** Advances the notification's deadline while the real interruptible decode call is waiting. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun blockedImageIpcCannotDelayFirstTextPostUntilTheCodecDeadline() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val manager = context.getSystemService(NotificationManager::class.java)
            val started = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            val release = CountDownLatch(1)
            IsolatedMediaDecoder.installTestTransport(blockedTransport(started, interrupted, release))
            shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            manager.cancelAll()
            try {
                val presenter =
                    LocalNotificationPresenter(
                        context,
                        groupReconciliation = {},
                        enrichmentLauncher = {},
                        emojiArtworkPreparer = { _, _ ->
                            decodeNotificationEmojiInterruptibly(byteArrayOf(1))
                            null
                        },
                        emojiArtworkTimeoutMs = EMOJI_ARTWORK_DEADLINE_MS,
                    )
                presenter.ensureChannels()
                val update = alertBudgetUpdate("a".repeat(64), 1L).copy(previewText = "Hello :custom:")
                val post = async { presenter.show(update, shortNpub = { "npub1fixture" }) }
                runCurrent()
                started.awaitSignal("the optional emoji decoder never started")

                advanceTimeBy(EMOJI_ARTWORK_DEADLINE_MS)
                runCurrent()
                interrupted.awaitSignal("the artwork deadline did not interrupt the decoder")
                assertTrue(post.await())
                assertEquals(1, manager.activeNotifications.size)
                val style =
                    requireNotNull(
                        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(
                            manager.activeNotifications.single().notification,
                        ),
                    )
                assertTrue(
                    style.messages
                        .last()
                        .text
                        .toString()
                        .contains("Hello"),
                )
            } finally {
                release.countDown()
                manager.cancelAll()
                IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
            }
        }

    /** Holds the blocking decode until timeout interrupts it or the test tears down. */
    private fun blockedTransport(
        started: CountDownLatch,
        interrupted: CountDownLatch,
        release: CountDownLatch,
    ): MediaDecodeTransport =
        object : MediaDecodeTransport by TestMediaDecodeTransport {
            override fun decode(
                bytes: ByteArray,
                edge: Int,
                oriented: Boolean,
                operation: Int,
            ): Bitmap? {
                started.countDown()
                try {
                    release.await()
                } catch (error: InterruptedException) {
                    interrupted.countDown()
                    throw error
                }
                return null
            }
        }
}
