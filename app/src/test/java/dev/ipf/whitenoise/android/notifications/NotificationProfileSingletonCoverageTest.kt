package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The process store is published without holding its process-wide lock while a store loads its preferences.
 * A stalled load for one application must not block the lookup that another application's main thread makes
 * while drawing the chat list.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationProfileSingletonCoverageTest {
    /** A lookup for one application returns while another application's store is still loading. */
    @Test
    fun stalledLoadForOneApplicationDoesNotBlockAnother() {
        val app = RuntimeEnvironment.getApplication()
        val loading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stalled = StalledPreferencesContext(app, loading, release)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val stalledLookup =
                pool.submit<NotificationProfilePreferences> { NotificationProfilePreferences.forContext(stalled) }
            assertTrue("the stalled load never started", loading.await(WAIT_SECONDS, TimeUnit.SECONDS))
            val lookup = pool.submit<NotificationProfilePreferences> { NotificationProfilePreferences.forContext(app) }
            val store =
                try {
                    lookup.get(WAIT_SECONDS, TimeUnit.SECONDS)
                } catch (_: TimeoutException) {
                    fail("forContext waited for another application's preference load")
                    null
                }
            assertNotNull(store)
            assertSame("one application keeps one store", store, NotificationProfilePreferences.forContext(app))
            release.countDown()
            assertNotNull(stalledLookup.get(WAIT_SECONDS, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    /** A lookup for an application whose store is still loading waits for that load and gets the same store. */
    @Test
    fun concurrentLookupsForOneApplicationShareOneStore() {
        val loading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stalled = StalledPreferencesContext(RuntimeEnvironment.getApplication(), loading, release)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first =
                pool.submit<NotificationProfilePreferences> { NotificationProfilePreferences.forContext(stalled) }
            assertTrue("the stalled load never started", loading.await(WAIT_SECONDS, TimeUnit.SECONDS))
            val second =
                pool.submit<NotificationProfilePreferences> { NotificationProfilePreferences.forContext(stalled) }
            release.countDown()
            assertSame(
                "one application keeps one store",
                first.get(WAIT_SECONDS, TimeUnit.SECONDS),
                second.get(WAIT_SECONDS, TimeUnit.SECONDS),
            )
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    /** An application context whose preference reads wait until [release], after signalling [loading]. */
    private class StalledPreferencesContext(
        base: Context,
        private val loading: CountDownLatch,
        private val release: CountDownLatch,
    ) : ContextWrapper(base) {
        /** Returns this wrapper, so `forContext` keys the store on the stalled context. */
        override fun getApplicationContext(): Context = this

        /** Signals [loading], waits for [release], then returns a preferences file separate from the real app's. */
        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            loading.countDown()
            release.await(WAIT_SECONDS, TimeUnit.SECONDS)
            return super.getSharedPreferences("stalled.$name", mode)
        }
    }

    private companion object {
        const val WAIT_SECONDS = 5L
    }
}
