package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.state.KeystoreSecureStore
import dev.ipf.whitenoise.android.state.MessageHidePreferences
import dev.ipf.whitenoise.android.state.MessageHideSecureStore
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import dev.ipf.whitenoise.android.state.encodeJsonStringSet
import dev.ipf.whitenoise.android.state.hiddenMessageIdsInGroupOrNull
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.security.ProviderException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** A mounted message search lists a chat's matches once its unreadable "Delete for me" list opens again (#5909). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class GlobalSearchHideListRecoveryTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val scope = TestScope()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val securePreferences =
        context.getSharedPreferences(MessageHideSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val keystoreLocked = AtomicBoolean(false)
    private val keyProvider =
        object : SecureStoreKeyProvider {
            private val key = SecretKeySpec(ByteArray(32) { (it + 71).toByte() }, "AES")

            override fun secretKey(): SecretKey = if (keystoreLocked.get()) throw ProviderException("locked") else key
        }

    /** Installs the switchable key and starts from an empty hidden-message store. */
    @Before
    fun installSwitchableKey() {
        securePreferences.edit().clear().commit()
        MessageHideSecureStore.installKeyProvider(keyProvider)
    }

    /** Ends the fixture scope, removes the sealed payload and restores the shared test keys. */
    @After
    fun restoreKeys() {
        scope.cancel()
        securePreferences.edit().clear().commit()
        installLocalStoreTestKeys()
    }

    /** A search that found nothing while the hide list was unreadable lists the match once it recovers, same query. */
    @Test
    fun mountedSearchListsTheMatchOnceTheHideListRecovers() {
        sealHideListOutsideReadCache(hidden = "e7".repeat(32))
        keystoreLocked.set(true)
        val model = OffWindowActionFixture(scope, nativeFolderReads = true)
        val match = timelineRecord(MATCH, 20uL, "Quarterly report").copy(groupIdHex = ACTION_TARGET)
        model.timelineResults = timelinePage(match)
        var session: GlobalSearchResultsController? = null
        rule.setContent {
            val results =
                rememberGlobalSearchResults(
                    appState = model.state,
                    account = ACTION_ACCOUNT,
                    query = GlobalSearchResultsQuery(needle = "report"),
                    enabled = true,
                )
            SideEffect { session = results }
        }
        awaitReads { session?.state?.let { it.batches > 0 && it.inFlight == null } == true }
        // The empty first page's probe and the change observer's open retries all recheck while the store is still
        // locked, so none of them can stand in for the recovery.
        pump(LOCKED_PUMP_STEPS)
        assertTrue("an unreadable hide list withholds the match", checkNotNull(session).state.results.isEmpty())
        val queriesBeforeRecovery = model.timelineQueries.size

        keystoreLocked.set(false)
        // Another reader opening the store publishes the pending list at once, so the recheck must follow within a
        // few steps, well before any unrelated periodic pass could list the match instead.
        rule.runOnIdle { model.state.hiddenMessageIdsInGroupOrNull(ACTION_ACCOUNT, ACTION_TARGET) }
        awaitReads(RECOVERY_MAX_STEPS) { checkNotNull(session).state.results.isNotEmpty() }

        assertEquals(listOf(MATCH), checkNotNull(session).state.results.map { it.messageIdHex })
        assertTrue("the recovery rechecked the same query", model.timelineQueries.size > queriesBeforeRecovery)
    }

    /** Seals a hide list for the search's chat straight into the store's preferences, so no read has it cached. */
    private fun sealHideListOutsideReadCache(hidden: String) {
        val scratch = context.getSharedPreferences(SEAL_FILE, Context.MODE_PRIVATE)
        val sealer =
            KeystoreSecureStore(
                context = null,
                fileName = SEAL_FILE,
                keyProvider = keyProvider,
                backingPreferences = scratch,
            )
        val key = checkNotNull(MessageHidePreferences.preferenceKey(ACTION_ACCOUNT, ACTION_TARGET))
        assertTrue(sealer.replaceAllDurably(mapOf(key to checkNotNull(encodeJsonStringSet(setOf(hidden))))))
        val payload = checkNotNull(scratch.getString(PAYLOAD_KEY, null))
        scratch.edit().clear().commit()
        securePreferences.edit().putString(PAYLOAD_KEY, payload).commit()
    }

    /** Pumps the fixture, the main looper and the Compose clock for [steps] steps, whatever happens meanwhile. */
    private fun pump(steps: Int) {
        repeat(steps) {
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper(STEP_MILLIS, TimeUnit.MILLISECONDS)
            rule.mainClock.advanceTimeBy(STEP_MILLIS)
            rule.waitForIdle()
        }
    }

    /**
     * Pumps the fixture, the main looper and the Compose clock one step at a time, at most [maxSteps], until [ready]
     * holds. Every step advances both clocks, so progress counts steps rather than wall time and a slow machine still
     * reaches each coalescing delay. A short sleep lets a read on the IO dispatcher land.
     */
    private fun awaitReads(
        maxSteps: Int = AWAIT_MAX_STEPS,
        ready: () -> Boolean,
    ) {
        repeat(maxSteps) {
            pump(1)
            if (ready()) return
            Thread.sleep(IO_SETTLE_MILLIS)
        }
        throw AssertionError("condition not reached within $maxSteps steps")
    }

    private companion object {
        val MATCH = "d8".repeat(32)
        const val SEAL_FILE = "global-search-hide-list-seal"
        const val PAYLOAD_KEY = "payload"
        const val STEP_MILLIS = 250L
        const val LOCKED_PUMP_STEPS = 72

        const val AWAIT_MAX_STEPS = 120

        /** Two seconds of steps: the recheck's 750 ms coalescing plus its read, far below an unrelated pass. */
        const val RECOVERY_MAX_STEPS = 8
        const val IO_SETTLE_MILLIS = 5L
    }
}
