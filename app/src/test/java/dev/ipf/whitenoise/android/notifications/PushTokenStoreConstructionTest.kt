package dev.ipf.whitenoise.android.notifications

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Main-thread construction must not queue behind another thread's first store operation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PushTokenStoreConstructionTest {
    private lateinit var context: Context

    /** Installs an in-process AES key in place of the platform Keystore. */
    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        PushTokenStore.installKeyProvider(
            object : SecureStoreKeyProvider {
                /** Supplies the fixture key. */
                override fun secretKey(): SecretKey = key
            },
        )
    }

    /** Restores the production key boundary. */
    @After
    fun tearDown() {
        PushTokenStore.installKeyProvider(null)
    }

    /** A first operation stalled inside the Keystore open does not block constructing another store. */
    @Test
    fun createDoesNotWaitForAnotherThreadsFirstOperation() {
        val inKeystore = CountDownLatch(1)
        val release = CountDownLatch(1)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        PushTokenStore.installKeyProvider(
            object : SecureStoreKeyProvider {
                /** Parks the first caller while it holds the process-wide store lock. */
                override fun secretKey(): SecretKey {
                    inKeystore.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    return key
                }
            },
        )
        val first = Thread { PushTokenStore.create(context).lastToken() }.apply { start() }
        assertTrue(inKeystore.await(10, TimeUnit.SECONDS))
        var constructed = false
        val second = Thread { constructed = PushTokenStore.create(context) != null }.apply { start() }
        second.join(5_000)
        val finishedWhileHeld = !second.isAlive
        release.countDown()
        first.join(10_000)
        second.join(10_000)
        assertTrue("create() waited on the store lock", finishedWhileHeld)
        assertTrue(constructed)
    }
}
