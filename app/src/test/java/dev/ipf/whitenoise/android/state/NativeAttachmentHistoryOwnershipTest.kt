package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentPageFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NoPointer
import dev.ipf.whitenoise.android.ui.share.emptyAppState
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
import java.util.concurrent.atomic.AtomicInteger

/** #3718: a history scan cancelled mid-return still closes each native result exactly once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NativeAttachmentHistoryOwnershipTest {
    @Test
    fun cancellationAtDispatcherReturnClosesTheNewlyOpenedHandles() =
        runBlocking {
            val runtimeField =
                WhiteNoiseAppState::class.java.getDeclaredField("marmotRuntime").apply { isAccessible = true }
            for (cancelAt in Step.entries) {
                val native = ScriptedHistory(cancelAt)
                val state = emptyAppState()
                runtimeField.set(state, AppMarmotRuntime("test", native.boundary()))
                val scan =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        // Set before the first native read can run on IO, which may cancel it at once.
                        native.caller = coroutineContext.job
                        state.findNativeAttachment(AttachmentTransferRequest("account", GROUP, MESSAGE, 0))
                    }
                withTimeout(TIMEOUT_MS) { scan.join() }
                assertTrue("$cancelAt: the scan must end cancelled", scan.isCancelled)
                assertTrue("$cancelAt: the cancelled step must have opened a handle", native.opened.get() > 0)
                assertEquals("$cancelAt: every opened handle closes once", native.opened.get(), native.closed.get())
            }
        }

    private enum class Step { BASELINE, PAGE, LATER_PAGE, COMPARISON }

    private class ScriptedHistory(
        private val cancelAt: Step,
    ) {
        @Volatile var caller: Job? = null
        val opened = AtomicInteger(0)
        val closed = AtomicInteger(0)
        private var versions = 0
        private var pages = 0

        fun boundary(): MarmotInterface =
            nativeBoundary { method, _ ->
                when (method) {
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
                    else -> error("Unexpected native method: $method")
                }
            }

        private fun cancelIf(step: Step) {
            if (step == cancelAt) checkNotNull(caller).cancel()
        }

        private fun version(): AttachmentHistoryVersion =
            allocateMediaSendNativeStub<CountedVersion>().also {
                it.closed = closed
                opened.incrementAndGet()
            }

        private fun cursor(): AttachmentHistoryCursor =
            allocateMediaSendNativeStub<CountedCursor>().also {
                it.closed = closed
                opened.incrementAndGet()
            }
    }

    private class CountedVersion : AttachmentHistoryVersion(NoPointer) {
        lateinit var closed: AtomicInteger

        override fun changeSince(previous: AttachmentHistoryVersion) = AttachmentHistoryChangeFfi.UNCHANGED

        override fun close() {
            closed.incrementAndGet()
        }
    }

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
    }
}
