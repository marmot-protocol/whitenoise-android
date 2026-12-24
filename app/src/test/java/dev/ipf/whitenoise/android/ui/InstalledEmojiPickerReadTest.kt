package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.installedEmojiFixture
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** [rememberInstalledEmojiPicker] retries one failed read of the account's installed sets, then stops. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class InstalledEmojiPickerReadTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val reads = AtomicInteger()
    private var picker: InstalledEmojiPicker? = null

    @After
    fun closeDispatcher() = dispatcher.close()

    /** The sets appear without reopening the picker when only the first read fails. */
    @Test fun aFailedReadIsRetriedAndTheSetsAppear() {
        showPicker(failures = 1)
        composeRule.waitUntil(TIMEOUT_MILLIS) { picker != null }
        assertEquals(setOf(":fox:"), picker?.entries?.keys)
        assertEquals(2, reads.get())
    }

    /** A second failure ends the attempt, so an unavailable library is not read in a loop. */
    @Test fun aSecondFailureStopsTheReads() {
        showPicker(failures = Int.MAX_VALUE)
        composeRule.waitUntil(TIMEOUT_MILLIS) { reads.get() == 2 }
        repeat(QUIET_ROUNDS) {
            // The count rises before the failure reaches the loader, so let the read thread finish before time moves.
            runBlocking(dispatcher) {}
            composeRule.mainClock.advanceTimeBy(QUIET_ROUND_MILLIS)
            composeRule.waitForIdle()
        }
        assertEquals(2, reads.get())
        assertNull(picker)
    }

    /** Shows the production reader over a runtime whose first [failures] reads fail. */
    private fun showPicker(failures: Int) {
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext<Context>(),
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, "11".repeat(32))),
                activeAccountRef = ACCOUNT_REF,
                initialMarmotRuntime = AppMarmotRuntime("installed-emoji-read-test", marmot(failures)),
                marmotIoDispatcher = dispatcher,
            )
        composeRule.setContent { picker = rememberInstalledEmojiPicker(state) }
    }

    /** A runtime that counts installed-set reads and fails the first [failures] of them. */
    private fun marmot(failures: Int): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "installedCustomEmoji" -> {
                    check(reads.incrementAndGet() > failures) { "Installed sets unavailable" }
                    listOf(installedEmojiFixture("fox", "30030:${"1".repeat(64)}:forest"))
                }
                "recordHostTiming", "recordHostPerformance" -> ProductRecordResultFfi.IGNORED_DISABLED
                "toString" -> "InstalledEmojiReads"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> throw IllegalArgumentException("Marmot is not initialized")
            }
        } as MarmotInterface

    private companion object {
        const val ACCOUNT_REF = "alice"
        const val TIMEOUT_MILLIS = 5_000L
        const val QUIET_ROUNDS = 5
        const val QUIET_ROUND_MILLIS = 1_000L
    }
}
