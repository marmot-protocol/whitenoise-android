package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.spec.SecretKeySpec

class DiskByteCacheClearContentionTest {
    @get:Rule
    val temporary = TemporaryFolder()

    /** The cleared index can answer a hydrated probe while the old cache directory is still being swept. */
    @Test
    fun hydratedProbeDoesNotWaitForTheClearDirectoryScan() {
        val scanning = CountDownLatch(1)
        val releaseScan = CountDownLatch(1)
        val blockScan = AtomicBoolean(false)
        val directory =
            object : File(temporary.newFolder().path) {
                override fun listFiles(): Array<File>? {
                    if (blockScan.compareAndSet(true, false)) {
                        scanning.countDown()
                        check(releaseScan.await(20, TimeUnit.SECONDS))
                    }
                    return super.listFiles()
                }
            }
        val cache =
            DiskByteCache(
                cacheDir = directory,
                maxBytes = 1024,
                keyProvider = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32), "AES") },
            )
        cache.put("old", byteArrayOf(1, 2, 3))
        assertTrue(cache.containsAfterHydration("old"))

        blockScan.set(true)
        val clear = FutureTask { cache.clear { throw it } }
        Thread(clear, "cache-clear").start()
        try {
            assertTrue(scanning.await(5, TimeUnit.SECONDS))
            val probe = FutureTask { cache.containsAfterHydration("old") }
            Thread(probe, "cache-probe").start()
            assertFalse(probe.get(5, TimeUnit.SECONDS))
        } finally {
            releaseScan.countDown()
            clear.get(5, TimeUnit.SECONDS)
        }
    }
}
