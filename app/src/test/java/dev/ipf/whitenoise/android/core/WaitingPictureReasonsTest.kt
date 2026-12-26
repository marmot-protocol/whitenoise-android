package dev.ipf.whitenoise.android.core

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.os.Looper
import android.os.PowerManager
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.BandwidthSaverPolicy
import dev.ipf.whitenoise.android.ui.chats.HeldPictureDownloads
import dev.ipf.whitenoise.android.ui.chats.PendingInviteAvatarFetchGuardTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Several places can wait for one picture, each with a reason of its own to contact its host (#6279). The download may
 * start only if one of these reasons still holds when its turn comes, so nobody's place in the queue is worth more to
 * the others than that reason. [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WaitingPictureReasonsTest {
    /** Everybody who can wait for a person's picture. */
    private enum class Waiter {
        /** A row, a page or a search result. They draw the picture with the same call, each with its own permission. */
        PLACE,

        /** A notification's late picture, which has download slots of its own. */
        NOTIFICATION,

        /** A picture that is loaded before anything shows it. A saver forbids that whatever else is allowed. */
        PRE_WARM,

        /** The user's own profile, which may load at any time. */
        OWN_PROFILE,
    }

    /** A [waiter] and whether its own reason still holds at the picture's turn. */
    private data class Caller(
        val waiter: Waiter,
        val keepsReason: Boolean,
    )

    /** When a saver of the device is on. */
    private enum class Saving { NEVER, FROM_THE_START, SINCE_THE_PICTURE_WAITS }

    /** What makes the app save data or battery, by the system or by its own switch. */
    private enum class Saver { LOW_DATA, BATTERY_SAVER, DATA_SAVER }

    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val elsewhere = HeldPictureDownloads(scope)
    private val requests = CopyOnWriteArrayList<String>()
    private val questionsOnTheMainThread = CopyOnWriteArrayList<String>()

    /** Records every request, and every question about a saver that the main thread had to wait for. */
    @Before
    fun recordRequests() {
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            requests += url
            elsewhere.answer(url)
        }
        AvatarPreWarmPolicy.attach(RecordingContext())
    }

    /** Lets the held downloads end and restores the process-wide loaders and savers. */
    @After
    fun restoreLoaders() {
        elsewhere.release()
        scope.cancel()
        Saver.entries.forEach { save(it, on = false) }
        AvatarPreWarmPolicy.attach(app)
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        GroupAvatarImageLoader.clear()
    }

    /** Every pair of callers in both orders, with and without a reason that lasts, whatever the device saves. */
    @Test
    fun aPersonsPictureNeedsOneCallerWhoseReasonHolds() {
        val callers =
            Waiter.entries.flatMap { waiter -> listOf(true, false).map { Caller(waiter, it) } } -
                Caller(Waiter.OWN_PROFILE, keepsReason = false)
        val cases =
            Saving.entries.flatMap { saving ->
                callers.flatMap { first -> callers.map { second -> Triple(saving, first, second) } }
            }
        val wrong =
            cases.filter { (saving, first, second) ->
                val holds = listOf(first, second).any { it.reasonHolds(saving) }
                asksForPicture(saving, first, second) != holds
            }
        assertEquals(emptyList<Any>(), wrong)
        assertEquals("the savers are asked off the main thread", emptyList<String>(), questionsOnTheMainThread)
    }

    /** The user leaves the chat that waits for the picture, and only the attempt to load it ahead is left. */
    @Test
    fun aPictureThatIsOnlyLoadedAheadFollowsEverySaver() {
        val left = Caller(Waiter.PLACE, keepsReason = false)
        val ahead = Caller(Waiter.PRE_WARM, keepsReason = true)
        Saver.entries.forEach { saver ->
            val asked = Saving.entries.filter { asksForPicture(it, left, ahead, saver = saver) }
            assertEquals("$saver", listOf(Saving.NEVER), asked)
        }
    }

    /** A group's own image waits twice, for the app's slot and for MDK's. Its callers are asked after both. */
    @Test
    fun aGroupsImageNeedsOneCallerWhoseReasonHolds() {
        val reasons = listOf(true, false)
        val cases = reasons.flatMap { first -> reasons.flatMap { second -> reasons.map { Triple(first, second, it) } } }
        val wrong =
            cases.filter { (first, second, inMdk) -> asksForGroupImage(first, second, inMdk) != (first || second) }
        assertEquals(emptyList<Any>(), wrong)
    }

    /** Whether this caller alone would be enough to request the picture. */
    private fun Caller.reasonHolds(saving: Saving): Boolean =
        keepsReason && (waiter != Waiter.PRE_WARM || saving == Saving.NEVER)

    /** Whether the picture's host is contacted after [callers] waited for the same picture, one after the other. */
    private fun asksForPicture(
        saving: Saving,
        vararg callers: Caller,
        saver: Saver = Saver.BATTERY_SAVER,
    ): Boolean {
        takeEverySlot()
        save(saver, on = saving == Saving.FROM_THE_START)
        val lost = AtomicBoolean(false)
        val waiting = callers.map { caller -> wait { ask(caller.waiter) { caller.keepsReason || !lost.get() } } }
        save(saver, on = saving != Saving.NEVER)
        lost.set(true)
        elsewhere.release()
        await { waiting.all { it.isCompleted } && !isUnderway() }
        return PICTURE in requests
    }

    /**
     * Whether MDK contacts the group image's host for two callers whose reasons last or end, before the download has
     * its slot or, with [inMdk], while it waits in MDK.
     */
    private fun asksForGroupImage(
        firstKeepsReason: Boolean,
        secondKeepsReason: Boolean,
        inMdk: Boolean,
    ): Boolean {
        takeEverySlot()
        val lost = AtomicBoolean(false)
        val reachedMdk = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        val waiting =
            listOf(firstKeepsReason, secondKeepsReason).map { keepsReason ->
                wait {
                    GroupAvatarImageLoader.load(PICTURE, { keepsReason || !lost.get() }) { mayStart ->
                        reachedMdk.complete(Unit)
                        answered.await()
                        if (mayStart()) requests += PICTURE
                        null
                    }
                }
            }
        if (inMdk) elsewhere.release().also { await { reachedMdk.isCompleted } }
        lost.set(true)
        elsewhere.release()
        answered.complete(Unit)
        await { waiting.all { it.isCompleted } }
        return PICTURE in requests
    }

    /** Forgets every picture and lets downloads from elsewhere take all slots, while no saver is on. */
    private fun takeEverySlot() {
        elsewhere.release()
        await { !AvatarImageLoader.isInFlightForTest() && !GroupAvatarImageLoader.isInFlightForTest() }
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
        Saver.entries.forEach { save(it, on = false) }
        requests.clear()
        elsewhere.hold(notifications = true)
        await { elsewhere.holdEverySlot }
    }

    /** Starts [asking] on the main thread, as the app does, so its place in the queue is taken on return. */
    private fun wait(asking: suspend () -> Unit) = scope.launch(start = CoroutineStart.UNDISPATCHED) { asking() }

    /** Asks for the picture the way [waiter] does, with its own [reason]. */
    private suspend fun ask(
        waiter: Waiter,
        reason: () -> Boolean,
    ) {
        val domain = MediaTrustDomain.Unique
        when (waiter) {
            Waiter.PLACE -> AvatarImageLoader.load(PICTURE, domain, allowRemoteFetch = reason)
            Waiter.NOTIFICATION -> AvatarImageLoader.loadBitmap(PICTURE, domain, allowRemoteFetch = reason)
            Waiter.PRE_WARM -> AvatarImageLoader.preWarm(PICTURE, domain, allowRemoteFetch = reason)
            Waiter.OWN_PROFILE -> AvatarImageLoader.load(PICTURE, domain, allowRemoteFetch = null)
        }
    }

    /** Whether the shared picture still waits or downloads. */
    private fun isUnderway(): Boolean =
        AvatarImageLoader.isPreWarmQueuedForTest(PICTURE) || AvatarImageLoader.isInFlightForTest(PICTURE)

    /** Turns [saver] on or off, on a metered network. */
    private fun save(
        saver: Saver,
        on: Boolean,
    ) {
        when (saver) {
            Saver.LOW_DATA ->
                app
                    .getSharedPreferences(BandwidthSaverPolicy.HOST_PREFERENCES_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(BandwidthSaverPolicy.LOW_DATA_MODE_KEY, on)
                    .commit()
            Saver.BATTERY_SAVER ->
                shadowOf(app.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(on)
            Saver.DATA_SAVER ->
                shadowOf(app.getSystemService(ConnectivityManager::class.java)).setRestrictBackgroundStatus(
                    if (on) {
                        ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
                    } else {
                        ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED
                    },
                )
        }
    }

    /** Waits until [condition] holds, which must stay true once it is. */
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + HANGS_AFTER_SECONDS * 1_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out" }
            Thread.sleep(1L)
        }
    }

    /** The app as the saver rule sees it. Each answer can take a call to the system, so the main thread never asks. */
    private inner class RecordingContext : ContextWrapper(app) {
        /** Keeps the rule on this context. */
        override fun getApplicationContext(): Context = this

        /** Answers for Battery Saver and Data Saver. */
        override fun getSystemService(name: String): Any? = super.getSystemService(name).also { record(name) }

        /** Answers for Low data mode. */
        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences = super.getSharedPreferences(name, mode).also { record(name) }

        /** Notes a question that the main thread asks. */
        private fun record(name: String) {
            if (Looper.myLooper() == Looper.getMainLooper()) questionsOnTheMainThread += name
        }
    }

    private companion object {
        const val PICTURE = "https://profiles.example/shared.png"

        /** Far more than any step takes. It only ends a run that hangs. */
        const val HANGS_AFTER_SECONDS = 20L
    }
}
