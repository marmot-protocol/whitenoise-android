package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentPageFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NoPointer
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/** #3718: a history scan cancelled mid-return still closes each native result exactly once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NativeAttachmentHistoryOwnershipTest {
    /** Every native handle the scan opened is closed exactly once, whichever result the cancellation lands on. */
    @Test
    fun cancellationAtDispatcherReturnClosesTheNewlyOpenedHandles() =
        runBlocking {
            checkCancelledScan { state ->
                state.findNativeAttachment(AttachmentTransferRequest("account", GROUP, MESSAGE, 0))
            }
        }

    /** A cancelled category scan cannot leave an unverified version or page handle behind. */
    @Test
    fun cancelledCategoryProbeReleasesEveryOpenedHandle() =
        runBlocking {
            checkCancelledScan { state ->
                SharedAttachmentCategoryProbe(state, "account", GROUP).use { it.refresh() }
            }
        }

    /** A queued refresh retires its baseline when the dispatcher sees a replacement before recomposition. */
    @Test
    fun categoryRefreshCannotReadFromTheReplacementRuntime() =
        runBlocking {
            val original = ScriptedHistory(cancelAt = null)
            val replacement = ScriptedHistory(cancelAt = null)
            val state = emptyAppState()
            runtimeField().set(state, AppMarmotRuntime("old", original.boundary()))
            val scan =
                launch {
                    SharedAttachmentCategoryProbe(state, "account", GROUP).use { probe ->
                        assertEquals(emptySet<AttachmentCategoryFfi>(), probe.refresh())
                        assertEquals(1, original.opened.get() - original.closed.get())
                        runtimeField().set(state, AppMarmotRuntime("new", replacement.boundary()))
                        probe.refresh()
                    }
                }
            withTimeout(TIMEOUT_MS) { scan.join() }
            assertTrue("the retired probe must end cancelled", scan.isCancelled)
            assertEquals("the replacement must receive no reads", 0, replacement.opened.get())
            assertEquals("the old baseline must close", original.opened.get(), original.closed.get())
        }

    /** Cancels each dispatch step and checks that every opened handle closes once. */
    private suspend fun CoroutineScope.checkCancelledScan(read: suspend (WhiteNoiseAppState) -> Unit) {
        for (cancelAt in Step.entries) {
            val native = ScriptedHistory(cancelAt)
            val state = emptyAppState()
            runtimeField().set(state, AppMarmotRuntime("test", native.boundary()))
            val scan =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    // Set before the first native read can run on IO, which may cancel it at once.
                    native.caller = coroutineContext.job
                    read(state)
                }
            withTimeout(TIMEOUT_MS) { scan.join() }
            assertTrue("$cancelAt: the scan must end cancelled", scan.isCancelled)
            assertTrue("$cancelAt: the cancelled step must have opened a handle", native.opened.get() > 0)
            assertEquals("$cancelAt: every opened handle closes once", native.opened.get(), native.closed.get())
        }
    }

    /** The native call whose result is returned just as the scan is cancelled. */
    private enum class Step { BASELINE, PAGE, LATER_PAGE, COMPARISON }

    /** Answers history reads and cancels [caller] at [cancelAt] when configured. */
    private class ScriptedHistory(
        private val cancelAt: Step?,
    ) {
        @Volatile var caller: Job? = null
        val opened = AtomicInteger(0)
        val closed = AtomicInteger(0)
        private var versions = 0
        private var pages = 0

        /** The native boundary: only the two history reads are expected. */
        fun boundary(): MarmotInterface =
            Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
                _,
                method,
                _,
                ->
                when (method.name.substringBefore('-')) {
                    "attachmentHistoryVersion" -> {
                        versions += 1
                        version().also { cancelIf(if (versions == 1) Step.BASELINE else Step.COMPARISON) }
                    }
                    "attachmentHistoryPage" -> {
                        pages += 1
                        val more = cancelAt == Step.LATER_PAGE && pages == 1
                        AttachmentPageReadFfi
                            .Page(AttachmentPageFfi(emptyList(), version(), cursor(), hasMore = more))
                            .also { cancelIf(if (pages == 1) Step.PAGE else Step.LATER_PAGE) }
                    }
                    else -> error("Unexpected native method: ${method.name}")
                }
            } as MarmotInterface

        /** Cancels the scan while this result is still inside the MDK dispatcher. */
        private fun cancelIf(step: Step) {
            if (step == cancelAt) checkNotNull(caller).cancel()
        }

        /** A version handle that counts its open and close without a native pointer. */
        private fun version(): AttachmentHistoryVersion =
            allocate(CountedVersion::class.java).also {
                it.closed = closed
                opened.incrementAndGet()
            }

        /** A cursor handle that counts its open and close without a native pointer. */
        private fun cursor(): AttachmentHistoryCursor =
            allocate(CountedCursor::class.java).also {
                it.closed = closed
                opened.incrementAndGet()
            }
    }

    /** A history version that never changes and only counts its close. */
    private class CountedVersion : AttachmentHistoryVersion(NoPointer) {
        lateinit var closed: AtomicInteger

        /** The scripted history never changes between reads. */
        override fun changeSince(previous: AttachmentHistoryVersion) = AttachmentHistoryChangeFfi.UNCHANGED

        override fun close() {
            closed.incrementAndGet()
        }
    }

    /** A page cursor that only counts its close. */
    private class CountedCursor : AttachmentHistoryCursor(NoPointer) {
        lateinit var closed: AtomicInteger

        override fun close() {
            closed.incrementAndGet()
        }
    }

    private companion object {
        const val GROUP = "aa11bb22"
        val MESSAGE = "11".repeat(32)
        const val TIMEOUT_MS = 10_000L

        /** The app state's runtime slot, set directly so no bootstrap starts. */
        fun runtimeField(): java.lang.reflect.Field {
            val field = WhiteNoiseAppState::class.java.getDeclaredField("marmotRuntime")
            return field.apply { isAccessible = true }
        }

        /** Allocates a generated handle subclass without its constructor, which registers Android's cleaner. */
        @Suppress("UNCHECKED_CAST")
        fun <T> allocate(type: Class<T>): T {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
            return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(field.get(null), type) as T
        }
    }
}
