package dev.ipf.whitenoise.android

import android.app.ActivityManager
import android.content.ContextWrapper
import android.os.Process
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val WAIT_SECONDS = 10L

@Volatile private var probeInitialized = false

/** Records when it is initialized. */
private object InitializerProbe {
    init {
        probeInitialized = true
    }
}

/** Covers when the background class loading starts and stops, and that nothing it meets can harm the app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScreenClassPreloaderTest {
    private val loaded = mutableListOf<String>()

    /** Runs the work at once on the calling thread. */
    private fun inline(
        names: () -> List<String> = { listOf("a", "b", "c") },
        load: (String) -> Unit = { loaded += it },
    ) = ScreenClassPreloader(names, load, launch = { it() })

    /** A process that never shows a screen loads nothing, and later visits do not repeat the work. */
    @Test
    fun loadsOncePerProcessAndOnlyAfterTheAppIsVisible() {
        val preloader = inline()
        preloader.onForegroundChanged(foreground = false, changingConfigurations = false)
        assertEquals(emptyList<String>(), loaded)

        repeat(2) {
            preloader.onForegroundChanged(foreground = true, changingConfigurations = false)
            preloader.onForegroundChanged(foreground = false, changingConfigurations = false)
        }
        assertEquals(listOf("a", "b", "c"), loaded)
    }

    /** The class being loaded finishes, and the rest of the list is dropped. */
    @Test
    fun leavingTheForegroundStopsBeforeTheNextClass() {
        lateinit var preloader: ScreenClassPreloader
        preloader =
            inline(load = {
                loaded += it
                if (it == "b") preloader.onForegroundChanged(foreground = false, changingConfigurations = false)
            })
        preloader.onForegroundChanged(foreground = true, changingConfigurations = false)
        assertEquals(listOf("a", "b"), loaded)
    }

    /** Coming back while one class is still loading does not resume the rest. */
    @Test
    fun returningDuringOneLoadDoesNotResumeTheWork() {
        lateinit var preloader: ScreenClassPreloader
        preloader =
            inline(load = {
                loaded += it
                preloader.onForegroundChanged(foreground = false, changingConfigurations = false)
                preloader.onForegroundChanged(foreground = true, changingConfigurations = false)
            })
        preloader.onForegroundChanged(foreground = true, changingConfigurations = false)
        assertEquals(listOf("a"), loaded)
    }

    /** The user can leave before the new thread runs. Then even the list stays unread. */
    @Test
    fun leavingBeforeTheThreadRunsReadsNothing() {
        lateinit var work: () -> Unit
        var read = false
        val preloader =
            ScreenClassPreloader(
                readNames = {
                    read = true
                    listOf("a")
                },
                load = { loaded += it },
                launch = { work = it },
            )
        preloader.onForegroundChanged(foreground = true, changingConfigurations = false)
        preloader.onForegroundChanged(foreground = false, changingConfigurations = false)
        preloader.onForegroundChanged(foreground = true, changingConfigurations = false)
        work()
        assertFalse(read)
        assertEquals(emptyList<String>(), loaded)
    }

    /** Android stops the only activity for a moment while it recreates it. */
    @Test
    fun rotationDoesNotStopTheWork() {
        lateinit var preloader: ScreenClassPreloader
        preloader =
            inline(load = {
                loaded += it
                if (it == "a") preloader.onForegroundChanged(foreground = false, changingConfigurations = true)
            })
        preloader.onForegroundChanged(foreground = true, changingConfigurations = false)
        assertEquals(listOf("a", "b", "c"), loaded)
    }

    /** Debug and benchmark builds have no list. */
    @Test
    fun missingListLoadsNothing() {
        inline(names = { throw FileNotFoundException() })
            .onForegroundChanged(foreground = true, changingConfigurations = false)
        assertEquals(emptyList<String>(), loaded)
    }

    /** Unusable names and classes that cannot be linked are skipped. */
    @Test
    fun badEntriesDoNotStopTheRest() {
        inline(
            names = { listOf("", "\u0000PK", "no.such.Class", "broken", "kotlin.Pair") },
            load = {
                if (it == "broken") throw NoClassDefFoundError(it)
                loaded += Class.forName(it, false, javaClass.classLoader).name
            },
        ).onForegroundChanged(foreground = true, changingConfigurations = false)
        assertEquals(listOf("kotlin.Pair"), loaded)
    }

    /** Running out of memory ends the work without a crash. */
    @Test
    fun virtualMachineErrorsEndTheWork() {
        inline(load = {
            loaded += it
            if (it == "b") throw OutOfMemoryError()
        }).onForegroundChanged(foreground = true, changingConfigurations = false)
        assertEquals(listOf("a", "b"), loaded)
    }

    /** The first screen still starts when no thread can be created, and later starts do not try again. */
    @Test
    fun aThreadThatCannotStartDoesNotReachTheActivity() {
        var attempts = 0
        val preloader =
            ScreenClassPreloader(readNames = { listOf("a") }, load = { loaded += it }, launch = {
                attempts++
                throw OutOfMemoryError("pthread_create failed")
            })
        repeat(2) { preloader.onForegroundChanged(foreground = true, changingConfigurations = false) }
        assertEquals(1, attempts)
        assertEquals(emptyList<String>(), loaded)
    }

    /** The call returns while the worker is still held at its first step. */
    @Test
    fun theWorkerDoesNotBlockTheCaller() {
        val returned = CountDownLatch(1)
        val reading = CountDownLatch(1)
        var reader: Thread? = null
        var released = false
        var priority = Int.MIN_VALUE
        val preloader =
            screenClassPreloader(RuntimeEnvironment.getApplication()) {
                reader = Thread.currentThread()
                priority = Process.getThreadPriority(Process.myTid())
                reading.countDown()
                released = returned.await(WAIT_SECONDS, TimeUnit.SECONDS)
                "kotlin.Pair".byteInputStream()
            }

        preloader.onForegroundChanged(foreground = true, changingConfigurations = false)
        assertTrue(reading.await(WAIT_SECONDS, TimeUnit.SECONDS))
        assertNotNull(reader)
        assertNotSame(Thread.currentThread(), reader)
        assertEquals(Process.THREAD_PRIORITY_BACKGROUND, priority)
        returned.countDown()
        joinWorker()
        assertTrue("The caller waited for the worker", released)
    }

    /** A class that is only loaded, not initialized, leaves the rest of its preparation to Main. */
    @Test
    fun loadsAndInitializesThePackagedNames() {
        val context = RecordingContext()
        val probe = "dev.ipf.whitenoise.android.InitializerProbe"
        screenClassPreloader(context) { "$probe\nkotlin.Pair\n".byteInputStream() }
            .onForegroundChanged(foreground = true, changingConfigurations = false)
        joinWorker()
        assertEquals(listOf(probe, "kotlin.Pair"), context.requested.toList())
        assertTrue(probeInitialized)
    }

    /** Memory matters more than the first frame there, so not even the thread starts. */
    @Test
    fun lowRamDevicesStartNoThread() {
        val context = RecordingContext()
        shadowOf(context.getSystemService(ActivityManager::class.java)).setIsLowRamDevice(true)
        val started = AtomicBoolean()
        screenClassPreloader(context, lowerPriority = { started.set(true) }) { "kotlin.Pair".byteInputStream() }
            .onForegroundChanged(foreground = true, changingConfigurations = false)
        joinWorker()
        assertFalse(started.get())
        assertEquals(emptyList<String>(), context.requested.toList())
    }

    /** A failure on the running thread would otherwise end the app. */
    @Test
    fun aRefusedPriorityLoadsNothingAndDoesNotCrash() {
        val context = RecordingContext()
        val crash = AtomicReference<Throwable>()
        val refused = CountDownLatch(1)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, failure -> crash.set(failure) }
        try {
            val refuse = {
                refused.countDown()
                throw SecurityException("priority")
            }
            screenClassPreloader(context, lowerPriority = refuse) { "kotlin.Pair".byteInputStream() }
                .onForegroundChanged(foreground = true, changingConfigurations = false)
            assertTrue(refused.await(WAIT_SECONDS, TimeUnit.SECONDS))
            joinWorker()
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        assertNull(crash.get())
        assertEquals(emptyList<String>(), context.requested.toList())
    }

    private fun joinWorker() =
        Thread.getAllStackTraces().keys.filter { it.name == "wn-screen-classes" }.forEach {
            it.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
        }

    /** Records the class names asked of its class loader. */
    private class RecordingContext : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val requested = ConcurrentLinkedQueue<String>()
        private val recorder =
            object : ClassLoader(ScreenClassPreloaderTest::class.java.classLoader) {
                override fun loadClass(
                    name: String,
                    resolve: Boolean,
                ): Class<*> {
                    requested += name
                    return super.loadClass(name, resolve)
                }
            }

        override fun getClassLoader(): ClassLoader = recorder
    }
}
