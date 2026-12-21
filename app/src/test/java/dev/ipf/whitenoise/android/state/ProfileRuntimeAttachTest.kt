package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.appModuleSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** Name readers that ran before the native runtime existed warm their generated names once it attaches. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ProfileRuntimeAttachTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val violations = AtomicInteger()
    private val pseudonymCalls = AtomicInteger()
    private val native =
        threadAssertingRuntime(
            syncMainViolations = violations,
            onNpub = { PEER_NPUB },
            onAccountIdHex = { null },
            onDefaultPseudonym = {
                pseudonymCalls.incrementAndGet()
                PSEUDONYM
            },
        )
    private val host = DetachedHost(scope)
    private val profiles =
        AppProfilePresentations(
            appContext = ApplicationProvider.getApplicationContext(),
            registry = ScopedCacheRegistry(),
            marmotIoDispatcher = Dispatchers.IO,
            accountIdHexResolver = null,
            profileReader = null,
            profileDisplayNameReader = null,
            npubPresentationReader = null,
            profileRefreshRequest = null,
            host = host,
        )

    /** Cancels background warms and fails on any native call made from Main. */
    @After
    fun tearDown() {
        scope.cancel()
        assertEquals("No native identity call ran on Main", 0, violations.get())
    }

    /** A cold reader without a runtime publishes the generated name after the runtime attaches. */
    @Test
    fun coldReaderWarmsPseudonymOnceRuntimeAttaches() {
        assertNull(profiles.cachedDefaultPseudonym(PEER_HEX))
        assertNull(runBlocking { profiles.readCoalescedNpubPresentation(PEER_HEX, includeDefaultPseudonym = true) })
        assertEquals(0, pseudonymCalls.get())

        val runtimeSeenByInvalidation = CopyOnWriteArrayList<Boolean>()
        val observer =
            Snapshot.registerGlobalWriteObserver { runtimeSeenByInvalidation += profiles.hasMarmotRuntime() }
        val before = profiles.revisions.global
        val beforeRetained = profiles.revisions.retainedAvatarResetEpoch
        try {
            profiles.attachRuntime(coldAttach = true) { host.runtime = native }
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            observer.dispose()
        }
        assertTrue("Cold attach invalidates name readers", profiles.revisions.global > before)
        assertEquals("Cold attach keeps retained avatars", beforeRetained, profiles.revisions.retainedAvatarResetEpoch)
        assertTrue(runtimeSeenByInvalidation.isNotEmpty())
        assertTrue("Readers invalidated before the runtime was visible", runtimeSeenByInvalidation.all { it })

        // The invalidated reader recomposes, misses again and schedules a warm that can now reach the runtime.
        assertNull(profiles.cachedDefaultPseudonym(PEER_HEX))
        awaitOnMain { profiles.cachedDefaultPseudonym(PEER_HEX) == PSEUDONYM }
        assertEquals(1, pseudonymCalls.get())
    }

    /** Off-main cold attach posts revision invalidation to Main instead of mutating Compose state on IO. */
    @Test
    fun offMainColdAttachPostsInvalidationToMainThread() {
        val writeThreads = CopyOnWriteArrayList<Thread>()
        val observer = Snapshot.registerGlobalWriteObserver { writeThreads += Thread.currentThread() }
        val before = profiles.revisions.global
        val beforeRetained = profiles.revisions.retainedAvatarResetEpoch
        val attached = CountDownLatch(1)
        try {
            Thread {
                profiles.attachRuntime(coldAttach = true) { host.runtime = native }
                attached.countDown()
            }.start()
            assertTrue(attached.await(5, TimeUnit.SECONDS))
            assertEquals(
                "Off-main attach must not mutate Compose state synchronously",
                before,
                profiles.revisions.global,
            )
            assertTrue("No snapshot writes may occur on the worker thread", writeThreads.isEmpty())

            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            observer.dispose()
        }
        assertTrue("Draining Main invalidates profile revisions", profiles.revisions.global > before)
        assertEquals(beforeRetained, profiles.revisions.retainedAvatarResetEpoch)
        assertTrue(writeThreads.isNotEmpty())
        assertTrue("All revision writes must run on Main", writeThreads.all { it === Looper.getMainLooper().thread })
    }

    /** Pre-attach identity warms return early without reserving a doomed flight that post-attach readers could join. */
    @Test
    fun detachedWarmNeverReservesDoomedFlightBeforeRuntimeAttaches() {
        val dispatchedWhileDetached = AtomicInteger()
        val pausedDispatcher =
            object : CoroutineDispatcher() {
                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) {
                    if (!host.hasMarmotRuntime()) dispatchedWhileDetached.incrementAndGet()
                    Dispatchers.IO.dispatch(context, block)
                }
            }
        val detachedProfiles =
            AppProfilePresentations(
                appContext = ApplicationProvider.getApplicationContext(),
                registry = ScopedCacheRegistry(),
                marmotIoDispatcher = pausedDispatcher,
                accountIdHexResolver = null,
                profileReader = null,
                profileDisplayNameReader = null,
                npubPresentationReader = DefaultTestNpubPresentationReader,
                profileRefreshRequest = null,
                host = host,
            )

        detachedProfiles.scheduleNpubWarm(PEER_HEX, includeDefaultPseudonym = true)
        assertNull(
            runBlocking {
                detachedProfiles.readCoalescedNpubPresentation(PEER_HEX, includeDefaultPseudonym = true)
            },
        )
        assertEquals("Detached warm must not reserve or launch a doomed flight", 0, dispatchedWhileDetached.get())

        detachedProfiles.attachRuntime(coldAttach = true) { host.runtime = native }
        shadowOf(Looper.getMainLooper()).idle()
        val resolved =
            runBlocking {
                detachedProfiles.readCoalescedNpubPresentation(PEER_HEX, includeDefaultPseudonym = true)
            }
        assertEquals(PEER_NPUB, resolved)
        assertEquals(PSEUDONYM, detachedProfiles.defaultPseudonyms.get(PEER_HEX))
        assertEquals(1, pseudonymCalls.get())
    }

    /** Replacing a live runtime leaves profile revisions alone. */
    @Test
    fun warmAttachKeepsRevisions() {
        host.runtime = native
        val before = profiles.revisions.global
        profiles.attachRuntime(coldAttach = false) { host.runtime = native }
        assertEquals(before, profiles.revisions.global)
    }

    /** The app state attaches through the ordered helper, never invalidating before it assigns the runtime. */
    @Test
    fun appStatePublishesRuntimeThroughOrderedAttach() {
        val source = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
        val publish = source.substringAfter("private fun publishMarmotRuntime(").substringBefore("\n    }\n")
        val orderedAttach =
            "publishMarmotRuntimeWithProfileAttach(coldAttach = marmotRuntime == null) { marmotRuntime = runtime }"
        assertTrue(publish.contains(orderedAttach))
        assertFalse(publish.contains("invalidateAll("))
    }

    /** Drains posted revision bumps on Main until [condition] holds, with a bounded real-time wait. */
    private fun awaitOnMain(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Condition not reached before timeout", condition())
    }

    /** A profile host whose runtime starts detached, matching app start before native bootstrap. */
    private class DetachedHost(
        override val profileScope: CoroutineScope,
    ) : AppProfilePresentationHost {
        @Volatile var runtime: MarmotInterface? = null
        override val accounts = emptyList<AccountSummaryFfi>()
        override val activeAccountRef: String? = null
        override val profileCacheLifetime = StalenessGuard()

        /** Throws like the app state while no runtime is attached. */
        override fun marmot(): MarmotInterface = checkNotNull(runtime) { "runtime not attached" }

        /** Reflects the current attachment. */
        override fun hasMarmotRuntime(): Boolean = runtime != null

        /** Runs native reads on IO against the attached runtime. */
        override suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T {
            val attached = marmot()
            return withContext(Dispatchers.IO) { attached.block() }
        }

        /** Traced reads behave like untraced ones here. */
        override suspend fun <T> marmotIo(
            traceSection: String,
            block: suspend MarmotInterface.() -> T,
        ): T = marmotIo(block)

        /** Performance tracing is outside these cases. */
        override fun beginHostPerformance(operation: HostPerformanceOperationFfi): HostPerformanceAttempt {
            error("not used by these cases")
        }

        /** Presentation callbacks are outside these cases. */
        override fun onProfilePresentationChanged(
            accountIdHex: String,
            presentation: ProfilePresentation,
        ) = Unit
    }

    private companion object {
        const val PSEUDONYM = "Quiet Otter"
        val PEER_HEX = "ab".repeat(32)
        const val PEER_NPUB = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
    }
}
