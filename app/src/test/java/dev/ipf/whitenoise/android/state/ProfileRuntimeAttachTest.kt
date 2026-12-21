package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.appModuleSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

        val runtimeSeenByInvalidation = mutableListOf<Boolean>()
        val observer =
            Snapshot.registerGlobalWriteObserver { runtimeSeenByInvalidation += profiles.hasMarmotRuntime() }
        val before = profiles.revisions.global
        try {
            profiles.attachRuntime(coldAttach = true) { host.runtime = native }
        } finally {
            observer.dispose()
        }
        assertTrue("Cold attach invalidates name readers", profiles.revisions.global > before)
        assertTrue(runtimeSeenByInvalidation.isNotEmpty())
        assertTrue("Readers invalidated before the runtime was visible", runtimeSeenByInvalidation.all { it })

        // The invalidated reader recomposes, misses again and schedules a warm that can now reach the runtime.
        assertNull(profiles.cachedDefaultPseudonym(PEER_HEX))
        awaitOnMain { profiles.cachedDefaultPseudonym(PEER_HEX) == PSEUDONYM }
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
        val orderedAttach = "profiles.attachRuntime(coldAttach = marmotRuntime == null) { marmotRuntime = runtime }"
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
