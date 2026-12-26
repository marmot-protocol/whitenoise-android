package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pictures from elsewhere that take every download slot, so whatever a chat asks for has to wait for its turn. Their
 * hosts answer only after [release].
 */
internal class HeldPictureDownloads(
    private val scope: CoroutineScope,
) {
    @Volatile private var answered = CountDownLatch(0)

    @Volatile private var started = CountDownLatch(0)

    /**
     * Whether every slot is taken. Until then a chat's own picture can still find a free one, start and finish, and
     * a test that waits for it to queue would never see it.
     */
    val holdEverySlot: Boolean get() = started.count == 0L

    private val kept = AtomicInteger()

    /** How many background threads these downloads keep while they wait. */
    val keptThreads: Int get() = kept.get()

    /** Whether these downloads still wait for [release]. */
    val holding: Boolean get() = answered.count > 0L

    /** The image of [url], which waits while [url] is one of the pictures from elsewhere. */
    fun answer(url: String): ByteArray {
        if (url in urls) await()
        return ChatPictureStage.pictureBytes
    }

    /**
     * Starts the downloads from elsewhere, for people's pictures and for groups' own images, and with [notifications]
     * also for the slots that only notifications use. They hold the slots only once [holdEverySlot] says so.
     */
    fun hold(notifications: Boolean = false) {
        val pictures = PLACE_URLS.size + if (notifications) NOTIFICATION_URLS.size else 0
        answered = CountDownLatch(1)
        started = CountDownLatch(pictures + 1)
        val any = MediaTrustDomain.Unique
        PLACE_URLS.forEach { url -> scope.launch { AvatarImageLoader.load(url, any, publicUrl = true) } }
        if (notifications) {
            NOTIFICATION_URLS.forEach { url ->
                scope.launch { AvatarImageLoader.loadBitmap(url, any, publicUrl = true) }
            }
        }
        // A key of its own each time, because the loader keeps the image of an earlier hold.
        val group = "elsewhere ${System.nanoTime()}"
        scope.launch(Dispatchers.IO) {
            GroupAvatarImageLoader.load(group) {
                await()
                ChatPictureStage.pictureBytes
            }
        }
    }

    /** Lets the downloads from elsewhere finish, so the next ones in the queue get their turn. */
    fun release() = answered.countDown()

    /** Takes the slot of the calling download until [release], and no longer than a test may take. */
    private fun await() {
        val released = answered
        kept.incrementAndGet()
        started.countDown()
        try {
            check(released.await(MAX_WAIT_SECONDS, TimeUnit.SECONDS)) { "the held downloads were never released" }
        } finally {
            kept.decrementAndGet()
        }
    }

    companion object {
        /** As many addresses as the loader downloads people's pictures at once, for places and for notifications. */
        private val PLACE_URLS = setOf("https://elsewhere.example/one.png", "https://elsewhere.example/two.png")
        private val NOTIFICATION_URLS = setOf("https://elsewhere.example/n1.png", "https://elsewhere.example/n2.png")

        /** Every address of these downloads. */
        val urls = PLACE_URLS + NOTIFICATION_URLS
        private const val MAX_WAIT_SECONDS = 30L
    }
}
