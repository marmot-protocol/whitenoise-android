package dev.ipf.whitenoise.android.media

import org.junit.After
import org.junit.Before
import java.io.File
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

/** Shared temp directory, fixed key and builders for the [DiskByteCache] test classes. */
internal abstract class DiskByteCacheTestBase {
    protected lateinit var dir: File
    protected val keyProvider =
        DiskByteCacheKeyProvider {
            SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")
        }

    @Before
    fun createCacheDir() {
        dir = Files.createTempDirectory("disk-cache-test").toFile()
    }

    @After
    fun deleteCacheDir() {
        dir.deleteRecursively()
    }

    /** Builds a cache configured to exercise the chunked-entry and lease paths. */
    protected fun largeCache(afterLeasePlaintextWritten: () -> Unit = {}): DiskByteCache =
        DiskByteCache(
            dir,
            keyProvider = keyProvider,
            maxBytes = 2L * 1024L * 1024L,
            maxEntryBytes = 2L * 1024L * 1024L,
            availablePlaintextAllocationBytes = { Long.MAX_VALUE },
            afterLeasePlaintextWritten = afterLeasePlaintextWritten,
        )

    protected fun sha256Hex(value: String): String =
        java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
