package dev.ipf.whitenoise.android.state

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The legacy auto-read file: its oldest-format conversion, and the upgrade and cleanup kept until its import. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsAutoReadPreferencesTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext
    private val file
        get() = context.getSharedPreferences(TtsAutoReadPreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)

    @Before
    fun clearPreferences() {
        file.edit().clear().commit()
    }

    /** Chats from the original enabled set become On records, and the old set is removed. */
    @Test
    fun legacyEnabledKeysBecomeOnRecords() {
        file
            .edit()
            .putStringSet(TtsAutoReadPreferences.KEY_LEGACY_ENABLED, setOf("account-a|group-a", "account-a|group-b"))
            .commit()
        val prefs = TtsAutoReadPreferences(context)
        val expected = mapOf("account-a|group-a" to ON, "account-a|group-b" to ON)
        assertEquals(expected, prefs.state.value.overrides)
        val reloaded = TtsAutoReadPreferences(context)
        assertEquals(expected, reloaded.state.value.overrides)
        assertNull(reloaded.preferencesForTest().getStringSet(TtsAutoReadPreferences.KEY_LEGACY_ENABLED, null))
    }

    /** Converting the original set keeps any On or Off record a chat already has. */
    @Test
    fun legacyConversionKeepsExistingRecords() {
        file
            .edit()
            .putStringSet("autoReadConversations", setOf("acct|legacy-on", "acct|existing-off"))
            .putStringSet("overrideOnConversations", setOf("acct|existing-on"))
            .putStringSet("overrideOffConversations", setOf("acct|existing-off"))
            .putBoolean("legacyBinaryMigrated", false)
            .commit()
        val expected = mapOf("acct|legacy-on" to ON, "acct|existing-on" to ON, "acct|existing-off" to OFF)
        assertEquals(expected, TtsAutoReadPreferences(context).state.value.overrides)
    }

    /** Blank or malformed keys in the original set are dropped, and group IDs are lowercased. */
    @Test
    fun malformedLegacyKeysAreDropped() {
        file
            .edit()
            .putStringSet(
                TtsAutoReadPreferences.KEY_LEGACY_ENABLED,
                setOf("", "|group", "account|", "bad", "account-a|GROUP-A"),
            ).commit()
        assertEquals(mapOf("account-a|group-a" to ON), TtsAutoReadPreferences(context).state.value.overrides)
    }

    /** Loading the file from many threads at once converts it exactly once. */
    @Test
    fun conversionIsIdempotentAcrossConcurrentLoads() {
        file.edit().putStringSet(TtsAutoReadPreferences.KEY_LEGACY_ENABLED, setOf("account-a|group-a")).commit()
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(8)
        val futures =
            (0 until 16).map {
                executor.submit {
                    start.await()
                    TtsAutoReadPreferences(context).state.value
                }
            }
        try {
            start.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
        assertEquals(mapOf("account-a|group-a" to ON), TtsAutoReadPreferences(context).state.value.overrides)
    }

    /** An upgraded chat takes its predecessor's record unless it already has its own. */
    @Test
    fun upgradeMoveKeepsTheSuccessorsOwnChoice() {
        file
            .edit()
            .putStringSet("overrideOnConversations", setOf("account-a|old-1", "account-a|old-2"))
            .putStringSet("overrideOffConversations", setOf("account-a|head-2"))
            .putBoolean("legacyBinaryMigrated", true)
            .commit()
        val prefs = TtsAutoReadPreferences(context)
        prefs.moveConversationOverride("account-a", "old-1", "head-1")
        prefs.moveConversationOverride("account-a", "old-2", "head-2")
        val expected = mapOf("account-a|head-1" to ON, "account-a|head-2" to OFF)
        assertEquals(expected, prefs.state.value.overrides)
        assertEquals(expected, TtsAutoReadPreferences(context).state.value.overrides)
    }

    /** Removing one account keeps every other account's records. */
    @Test
    fun removingAnAccountKeepsOtherAccountsRecords() {
        file
            .edit()
            .putStringSet("overrideOnConversations", setOf("account-a|group-a", "account-b|group-a"))
            .putBoolean("legacyBinaryMigrated", true)
            .commit()
        val prefs = TtsAutoReadPreferences(context)
        prefs.removeAccounts { it == "account-a" }
        assertEquals(mapOf("account-b|group-a" to ON), prefs.state.value.overrides)
        assertEquals(mapOf("account-b|group-a" to ON), TtsAutoReadPreferences(context).state.value.overrides)
    }

    private companion object {
        val ON = TtsAutoReadOverride.ON
        val OFF = TtsAutoReadOverride.OFF
    }
}
