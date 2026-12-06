package dev.ipf.whitenoise.android.ui.settings

import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A Manage storage video row probes its cached file off the main thread, where a cache trim can hold the lock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StoredVideoPosterProbeTest {
    /** Called from the main thread, as the row's producer is, the probe still runs on a worker thread. */
    @Test
    fun theCachedFileProbeRunsOffTheMainThread() {
        val probeThreads = mutableListOf<Boolean>()
        val poster =
            runBlocking {
                decodeStoredVideoPoster {
                    probeThreads += Looper.myLooper() == Looper.getMainLooper()
                    null
                }
            }
        assertEquals("the probe must run exactly once, off Main", listOf(false), probeThreads)
        assertNull("no cached file gives no poster", poster)
    }
}
