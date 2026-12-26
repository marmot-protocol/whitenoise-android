package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.ui.chats.HeldPictureDownloads
import dev.ipf.whitenoise.android.ui.chats.PendingInviteAvatarFetchGuardTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Two places that want the same picture share one download, and only one of them may belong to a chat the user leaves
 * while it waits (#6279). The download runs while at least one of its callers may still have the picture.
 * [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SharedPictureDownloadTest(
    private val route: Route,
) {
    /** Every way the app downloads a picture that other downloads can delay. */
    enum class Route {
        PROFILE_PICTURE,
        BANNER,
        GROUP_IMAGE,

        /** Two chats load a picture ahead that neither of them shows yet. */
        PRE_WARM,

        /** The second chat loads a picture ahead that the first one already shows. */
        PRE_WARM_OF_A_SHOWN_PICTURE,
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val elsewhere = HeldPictureDownloads(scope)
    private val requests = CopyOnWriteArrayList<String>()

    /** Records every request and takes all download slots. */
    @Before
    fun holdEverySlot() {
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { url, _ -> serve(url) }
        elsewhere.hold()
        await { elsewhere.holdEverySlot }
    }

    /** Lets the held downloads end and restores the process-wide loaders. */
    @After
    fun restoreLoaders() {
        elsewhere.release()
        scope.cancel()
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        GroupAvatarImageLoader.clear()
    }

    /** The left chat asked first, and a joined chat or a neutral place still waits for the same picture. */
    @Test
    fun theSecondCallerStillGetsThePicture() {
        var joined = true
        val left = ask { joined }
        val other = ask(allowRemoteFetch = null)
        joined = false
        elsewhere.release()
        assertNotNull(other.result())
        left.result()
        assertEquals(listOf(PICTURE), asked())
    }

    /** The other way round: the left chat joined a download that somebody else had started. */
    @Test
    fun theFirstCallerStillGetsThePicture() {
        var joined = true
        val other = ask { true }
        val left = ask { joined }
        joined = false
        elsewhere.release()
        assertNotNull(other.result())
        left.result()
        assertEquals(listOf(PICTURE), asked())
    }

    /** Nobody may have it any more, so it is not requested. That is no failure, and the next caller gets it at once. */
    @Test
    fun aPictureNobodyMayHaveIsNotRequestedAndNotAFailure() {
        var joined = true
        val callers = List(2) { ask { joined } }
        joined = false
        elsewhere.release()
        callers.forEach { assertNull(it.result()) }
        assertEquals(emptyList<String>(), asked())

        joined = true
        assertNotNull(ask(awaitQueued = false) { joined }.result())
        assertEquals(listOf(PICTURE), asked())
    }

    /** Somebody who joins the download at the very moment the others are turned down is not turned down with them. */
    @Test
    fun aCallerThatArrivesWhileTheOthersAreTurnedDownGetsThePicture() {
        var joined = true
        var late: Deferred<Any?>? = null
        val left =
            ask {
                if (!joined && late == null) late = ask(awaitQueued = false, allowRemoteFetch = null)
                joined
            }
        joined = false
        elsewhere.release()
        left.result()
        assertNotNull(checkNotNull(late).result())
        assertEquals(listOf(PICTURE), asked())
    }

    /**
     * Asks for the picture on this [route] and waits until the download has its place in the queue. A caller that asks
     * once the slots are free passes [awaitQueued] as false, because its download can be over before anyone looks.
     */
    private fun ask(
        awaitQueued: Boolean = true,
        allowRemoteFetch: (() -> Boolean)?,
    ): Deferred<Any?> =
        scope
            .async(start = CoroutineStart.UNDISPATCHED) {
                when (route) {
                    Route.PROFILE_PICTURE ->
                        AvatarImageLoader.load(PICTURE, UNIQUE, allowRemoteFetch = allowRemoteFetch)
                    Route.BANNER ->
                        AvatarImageLoader.loadBanner(PICTURE, BANNER_WIDTH, UNIQUE, allowRemoteFetch = allowRemoteFetch)
                    Route.GROUP_IMAGE ->
                        GroupAvatarImageLoader.load(PICTURE, allowRemoteFetch) { mayStart ->
                            if (mayStart()) serve(PICTURE) else null
                        }
                    Route.PRE_WARM -> preWarmed(allowRemoteFetch)
                    Route.PRE_WARM_OF_A_SHOWN_PICTURE ->
                        if (waits()) {
                            preWarmed(allowRemoteFetch)
                        } else {
                            AvatarImageLoader.load(PICTURE, UNIQUE, allowRemoteFetch = allowRemoteFetch)
                        }
                }
            }.also { if (awaitQueued) await(::waits) }

    /** Loads the picture ahead, which tells its caller nothing, and returns what is there once nobody waits for it. */
    private suspend fun preWarmed(allowRemoteFetch: (() -> Boolean)?): Any? {
        AvatarImageLoader.preWarm(PICTURE, UNIQUE, allowRemoteFetch = allowRemoteFetch)
        while (waits()) delay(5L)
        return AvatarImageLoader.peek(PICTURE)
    }

    /** Whether the shared download is queued. */
    private fun waits(): Boolean =
        when (route) {
            Route.PROFILE_PICTURE -> AvatarImageLoader.isInFlightForTest(PICTURE)
            Route.PRE_WARM, Route.PRE_WARM_OF_A_SHOWN_PICTURE ->
                AvatarImageLoader.isPreWarmQueuedForTest(PICTURE) || AvatarImageLoader.isInFlightForTest(PICTURE)
            Route.BANNER ->
                AvatarImageLoader.isInFlightForTest(bannerRequest(PICTURE, BANNER_WIDTH, UNIQUE).cacheKey)
            Route.GROUP_IMAGE -> GroupAvatarImageLoader.isInFlightForTest(PICTURE)
        }

    /** Records a request for [url] and answers it with a small image. */
    private fun serve(url: String): ByteArray {
        requests += url
        return elsewhere.answer(url)
    }

    /** The requests besides those that hold the slots. */
    private fun asked(): List<String> = requests - HeldPictureDownloads.urls

    /** The outcome of one caller. */
    private fun Deferred<Any?>.result(): Any? = runBlocking { withTimeout(HANGS_AFTER_MILLIS) { await() } }

    /** Waits until [condition] holds, which must stay true once it is. */
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + HANGS_AFTER_MILLIS * 1_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out" }
            Thread.sleep(5L)
        }
    }

    companion object {
        private const val PICTURE = "https://profiles.example/shared.png"
        private const val BANNER_WIDTH = 720

        /** Far more than any step takes. It only ends a run that hangs. */
        private const val HANGS_AFTER_MILLIS = 20_000L
        private val UNIQUE = MediaTrustDomain.Unique

        /** One run per [Route]. */
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun routes(): List<Route> = Route.entries
    }
}
