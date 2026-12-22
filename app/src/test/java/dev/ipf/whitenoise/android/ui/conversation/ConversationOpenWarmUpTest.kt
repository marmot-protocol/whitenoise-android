package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The warm-up is optional work: once per process, off the main thread, and never a reason to fail. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationOpenWarmUpTest {
    /** Each idle chat list asks for it, and only the first request does the work. */
    @Test fun runsOnceAwayFromTheMainThread() {
        val started = AtomicBoolean(false)
        val threads = CopyOnWriteArrayList<Thread>()
        runBlocking { repeat(3) { warmConversationOpenOnce(started) { threads += Thread.currentThread() } } }
        assertNotSame(Looper.getMainLooper().thread, threads.single())
    }

    /** A class that will not load must not cancel the chat list's own work in the same scope. */
    @Test fun failureStaysInsideTheWarmUp() {
        val listWork = AtomicInteger()
        runBlocking {
            warmConversationOpenOnce(AtomicBoolean(false)) { throw NoClassDefFoundError("missing") }
            listWork.incrementAndGet()
        }
        assertEquals(1, listWork.get())
    }

    /** Every listed class and function works without an account, a chat or an open screen. */
    @Test fun productionWarmUpCompletes() = warmConversationOpen()
}
