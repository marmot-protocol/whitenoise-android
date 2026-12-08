package dev.ipf.whitenoise.android.media.sandbox

import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Idle isolated still-image workers do not outlive their use (#4906): an unclaimed clean spare retires on its own
 * clock, a memory trim retires every worker without a request while one in flight finishes, and no spare is
 * warmed while the UI is hidden. Runs through the real transport and pool against fake worker endpoints.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class)
class MediaWorkerResidencyTest {
    /** Loads Robolectric's native runtime on the test thread before any decode thread needs it. */
    @Before
    fun startShownWithNativeRuntimeLoaded() {
        MediaWorkerResidency.showUiForTest()
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), validReplyAt = { true })
        val transport = IsolatedMediaTransport(context, "images", spares = 0)
        try {
            MediaTrustScope
                .within(A) { transport.decode(byteArrayOf(1), 1, false, MediaDecodePolicy.DECODE) }
                ?.recycle()
        } finally {
            context.dieAll()
            transport.close()
        }
    }

    @After
    fun showUi() = MediaWorkerResidency.showUiForTest()

    /** A spare warmed for a new domain but never claimed retires after its idle time, with no request to prompt it. */
    @Test
    fun unclaimedCleanSpareRetiresAfterItsIdleTime() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), validReplyAt = { true })
        val transport = spareLane(context)
        try {
            finish(startDecode(transport, 1, A, sized = true))
            awaitCleanSpare(transport)
            val spare = context.bindings[SPARE_AFTER_FIRST_DECODE]
            ShadowSystemClock.advanceBy(Duration.ofMillis(MediaWorkerPool.SPARE_IDLE_MS / 2))
            assertFalse("A spare is kept while it may still be claimed", spare.remote.retired.await(QUIET_MS, MS))
            ShadowSystemClock.advanceBy(Duration.ofMillis(MediaWorkerPool.SPARE_IDLE_MS / 2 + 1))
            assertTrue("An unclaimed spare retires", spare.remote.retired.await(2, TimeUnit.SECONDS))
        } finally {
            context.dieAll()
            transport.close()
        }
    }

    /**
     * A UI-hidden trim retires the idle domain worker and the clean spare at once, while the request in flight keeps
     * its worker and still delivers its pixels.
     */
    @Test
    fun hiddenTrimRetiresIdleWorkersAndKeepsTheRequestInFlight() {
        val held = SPARE_AFTER_FIRST_DECODE
        val context =
            BindingFixture(
                ApplicationProvider.getApplicationContext(),
                replyAt = { it != held },
                validReplyAt = { it != held },
            )
        val transport = spareLane(context)
        try {
            finish(startDecode(transport, 1, A, sized = true))
            awaitCleanSpare(transport)
            // B takes the spare and waits for its reply; its dispatch warms the next spare.
            val inFlight = startDecode(transport, 2, B, sized = true)
            val serving = context.bindings[held]
            assertTrue(serving.remote.decoded.await(2, TimeUnit.SECONDS))
            awaitCleanSpare(transport)
            val idleDomain = context.bindings[0]
            val spare = context.bindings[held + 1]

            MediaWorkerResidency.trim(hidden = true)

            assertTrue("The idle domain worker retires", idleDomain.remote.retired.await(2, TimeUnit.SECONDS))
            assertTrue("The clean spare retires", spare.remote.retired.await(2, TimeUnit.SECONDS))
            assertEquals("The worker serving a request is kept", 1L, serving.remote.retired.count)
            assertTrue(withWorkerIdentity { serving.remote.deliverHeldReply(successfulPixelReply()) })
            inFlight.join()
            assertNotNull("The request in flight still delivers its pixels", inFlight.result.get())
            inFlight.result.get()?.recycle()
        } finally {
            context.dieAll()
            transport.close()
        }
    }

    /** No spare is warmed while the UI is hidden, and warming resumes once a screen starts. */
    @Test
    fun hiddenUiWarmsNoSpareUntilShownAgain() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), validReplyAt = { true })
        val transport = spareLane(context)
        try {
            MediaWorkerResidency.trim(hidden = true)
            finish(startDecode(transport, 1, A, sized = true))
            assertEquals("A hidden app binds only the worker it needs", 1, context.bindings.size)
            MediaWorkerResidency.showUiForTest()
            finish(startDecode(transport, 2, B, sized = true))
            awaitCleanSpare(transport)
            assertEquals("A shown app warms a spare again", 3, context.bindings.size)
        } finally {
            context.dieAll()
            transport.close()
        }
    }

    /**
     * While hidden, a request whose own worker is slow to start waits for it past the shown-UI grace instead of
     * starting a second process, and still starts another within its deadline when the first never connects.
     */
    @Test
    fun hiddenRequestWaitsLongerForItsStartingWorker() {
        val context =
            BindingFixture(
                ApplicationProvider.getApplicationContext(),
                connectAt = { it != 0 },
                validReplyAt = { true },
            )
        val transport =
            IsolatedMediaTransport(
                context,
                "images",
                MediaWorkerPool.DOMAIN_SPARES,
                deadlineMs = MediaDecodePolicy.DEADLINE_MS,
                liveLimit = MediaWorkerPool.MAX_LIVE_GENERATIONS,
            )
        try {
            MediaWorkerResidency.trim(hidden = true)
            val call = startDecode(transport, 1, A, sized = true)
            context.next()
            Thread.sleep(PAST_SHOWN_GRACE_MS)
            assertEquals("No second process within the shown-UI grace", 1, context.bindings.size)
            context.next()
            call.join()
            assertNotNull("The request is served by the later start", call.result.get())
            call.result.get()?.recycle()
            assertEquals("A hidden request starts no spare", 2, context.bindings.size)
        } finally {
            context.dieAll()
            transport.close()
        }
    }

    /** A spare still starting when the UI is hidden retires a second after connecting, not after its idle time. */
    @Test
    fun spareConnectingAfterHiddenTrimRetiresSoon() {
        val context =
            BindingFixture(
                ApplicationProvider.getApplicationContext(),
                connectAt = { it == 0 },
                validReplyAt = { true },
            )
        val transport = spareLane(context)
        try {
            finish(startDecode(transport, 1, A, sized = true))
            context.next()
            val spare = context.next()
            MediaWorkerResidency.trim(hidden = true)
            spare.connection.onServiceConnected(context.component, spare.remote)
            assertFalse("The spare is kept while a claim could take it", spare.remote.retired.await(QUIET_MS, MS))
            ShadowSystemClock.advanceBy(Duration.ofMillis(HIDDEN_SPARE_IDLE_MS + 1))
            assertTrue("A spare connecting while hidden retires", spare.remote.retired.await(2, TimeUnit.SECONDS))
        } finally {
            context.dieAll()
            transport.close()
        }
    }

    /** A foreground trim retires idle workers but keeps warming spares for the visible app. */
    @Test
    fun foregroundTrimKeepsSpareWarming() {
        MediaWorkerResidency.trim(hidden = false)
        assertFalse(MediaWorkerResidency.uiHidden)
        MediaWorkerResidency.trim(hidden = true)
        assertTrue(MediaWorkerResidency.uiHidden)
    }

    /** The production image lane: one spare within the three-process bound. */
    private fun spareLane(context: BindingFixture): IsolatedMediaTransport =
        IsolatedMediaTransport(
            context,
            "images",
            MediaWorkerPool.DOMAIN_SPARES,
            deadlineMs = DEADLINE_MS,
            liveLimit = MediaWorkerPool.MAX_LIVE_GENERATIONS,
        )

    /** Waits until a clean, connected spare could serve a new domain. */
    private fun awaitCleanSpare(transport: IsolatedMediaTransport) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (UNUSED !in transport.servableNow(listOf(UNUSED))) {
            check(System.nanoTime() < until) { "No clean spare was warmed" }
            Thread.sleep(POLL_MS)
        }
    }

    private fun finish(call: DecodeCall) {
        call.join()
        call.result.get()?.recycle()
    }

    private companion object {
        val A = MediaTrustDomain.Conversation("account", "a")
        val B = MediaTrustDomain.Conversation("account", "b")
        val UNUSED = MediaTrustDomain.Conversation("account", "unused")
        val MS = TimeUnit.MILLISECONDS

        /** Binding 0 serves the first domain; its dispatch warms binding 1 as the spare. */
        const val SPARE_AFTER_FIRST_DECODE = 1
        const val DEADLINE_MS = 3_000L
        const val QUIET_MS = 200L
        const val POLL_MS = 5L

        /** Far below [MediaWorkerPool.SPARE_IDLE_MS], the hidden spare idle time. */
        const val HIDDEN_SPARE_IDLE_MS = 1_000L

        /** Past the shown-UI starting grace, well before the hidden one. */
        const val PAST_SHOWN_GRACE_MS = 1_800L
    }
}
