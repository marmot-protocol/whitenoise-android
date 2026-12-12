package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Verifies Sign Out & Wipe and post-crash reconciliation durably remove legacy drafts and all six
 * account-scoped preference stores without disturbing surviving accounts (#5132).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountResidueWipeGapsTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val keyProvider =
        object : SecureStoreKeyProvider {
            override fun secretKey(): SecretKey = SecretKeySpec(ByteArray(32) { 11 }, "AES")
        }

    @Before
    fun setUp() {
        LegacyDraftMigrationSource.installKeyProvider(keyProvider)
        resetSharedSignInAlertsForTest()
        clearBackingPrefs()
    }

    @After
    fun tearDown() {
        LegacyDraftMigrationSource.installKeyProvider(null)
        resetSharedSignInAlertsForTest()
        clearBackingPrefs()
    }

    @Test
    fun wipeAndCrashReconciliationDurablyClearLegacyDraftsAndSixPreferenceStores() =
        runBlocking {
            val state = appState()
            seedAll(state, LEAVING)
            seedAll(state, STAYING)

            state.clearWipedAccountResidue(
                LEAVING,
                wipedShareAccount = accountId(LEAVING),
                knownGroupIds = setOf(GROUP),
            )
            assertResidue(state, LEAVING, present = false)
            assertResidue(state, STAYING, present = true)

            // Re-seed LEAVING as if a crash killed the process after native wipe committed.
            seedAll(state, LEAVING)
            val token = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(account(STAYING)), token)
            withTimeout(5_000L) {
                while (legacyDraftKey(LEAVING) in state.legacyDraftMigrationSource.read()) delay(10)
                while (signInAlertPrefs().all.keys.any { it.startsWith("${accountId(LEAVING)}.") }) delay(10)
                while (LEAVING in missedLinksPrefs().all) delay(10)
                while (LEAVING in requestHistoryPrefs().all) delay(10)
                while (linkedNoticePrefs().all.keys.any { ":slot1" in it && LEAVING in it }) delay(10)
                while (state.chatMutePreferences.mode(LEAVING, GROUP) != ChatNotifyMode.ALL) delay(10)
                while (state.defaultDisappearingMessagesPreferences.durationFor(LEAVING) != 0L) delay(10)
            }
            assertResidue(state, LEAVING, present = false)
            assertResidue(state, STAYING, present = true)
        }

    @Test
    fun wipedLegacyDraftCannotResurrectAndLastWipeClearsKeystoreFile() =
        runBlocking {
            val state = appState()
            seedLegacyDraft(LEAVING, "departing secret draft")
            seedLegacyDraft(STAYING, "surviving draft")

            state.clearWipedAccountResidue(
                LEAVING,
                wipedShareAccount = accountId(LEAVING),
                knownGroupIds = setOf(GROUP),
            )
            val afterFirstWipe = state.legacyDraftMigrationSource.read()
            assertFalse(legacyDraftKey(LEAVING) in afterFirstWipe)
            assertEquals("surviving draft", afterFirstWipe[legacyDraftKey(STAYING)])

            state.clearWipedAccountResidue(
                STAYING,
                wipedShareAccount = accountId(STAYING),
                knownGroupIds = setOf(GROUP),
            )
            assertTrue(state.legacyDraftMigrationSource.read().isEmpty())
            assertTrue(legacyDraftPrefs().all.isEmpty())
        }

    private fun seedAll(
        state: WhiteNoiseAppState,
        account: String,
    ) {
        seedLegacyDraft(account, "legacy draft for $account")
        state.defaultDisappearingMessagesPreferences.setDuration(account, 3_600L)
        state.chatMutePreferences.setNotifyForMode(account, GROUP, ChatNotifyMode.MENTIONS_ONLY)
        LinkedDeviceNotices.shared(context).dismissPostLinkNotice(account, "slot1")
        LinkedDeviceNotices.shared(context).dismissReadyBanner(account, GROUP)
        missedLinksPrefs().edit().putStringSet(account, setOf("1000:false:prompt-$account")).commit()
        requestHistoryPrefs().edit().putStringSet(account, setOf("2000:prompt-$account")).commit()
        PreferencesSignInAlertStore(signInAlertPrefs()).write(
            accountId(account),
            SignInAlertRecord(mine = setOf("slot-$account"), announcedSignIns = setOf("slot-$account")),
        )
    }

    private fun assertResidue(
        state: WhiteNoiseAppState,
        account: String,
        present: Boolean,
    ) {
        val draftPresent = legacyDraftKey(account) in state.legacyDraftMigrationSource.read()
        assertEquals("legacy draft for $account", present, draftPresent)
        val disappearingKey = checkNotNull(DefaultDisappearingMessagesPreferences.preferenceKey(account))
        assertEquals("disappearing pref on disk for $account", present, disappearingKey in state.preferences.all)
        assertEquals(
            "disappearing state in memory for $account",
            if (present) 3_600L else 0L,
            state.defaultDisappearingMessagesPreferences.durationFor(account),
        )
        assertEquals(
            "chat mute in memory for $account",
            if (present) ChatNotifyMode.MENTIONS_ONLY else ChatNotifyMode.ALL,
            state.chatMutePreferences.mode(account, GROUP),
        )
        assertEquals(
            "chat mute on disk for $account",
            if (present) ChatNotifyMode.MENTIONS_ONLY else ChatNotifyMode.ALL,
            ChatMutePreferences(context).mode(account, GROUP),
        )
        assertEquals(
            "linked device notice for $account",
            present,
            LinkedDeviceNotices.shared(context).postLinkNoticeDismissed(account, "slot1"),
        )
        assertEquals("missed device links for $account", present, account in missedLinksPrefs().all)
        assertEquals("device link request history for $account", present, account in requestHistoryPrefs().all)
        val alertPrefix = "${accountId(account)}."
        val hasAlerts = signInAlertPrefs().all.keys.any { it.startsWith(alertPrefix) }
        assertEquals("sign-in alerts for $account", present, hasAlerts)
    }

    private fun seedLegacyDraft(
        account: String,
        text: String,
    ) {
        val store = KeystoreSecureStore(context, LegacyDraftMigrationSource.SECURE_FILE, keyProvider)
        assertTrue(store.putAllDurably(mapOf(legacyDraftKey(account) to text)))
    }

    private fun clearBackingPrefs() {
        listOf(
            LegacyDraftMigrationSource.SECURE_FILE,
            "whitenoise",
            "whitenoise.chat_mute",
            LinkedDeviceNotices.PREFERENCES_NAME,
            "missed_device_links",
            "device_link_request_history",
            PreferencesSignInAlertStore.PREFERENCES_NAME,
        ).forEach { name -> context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit() }
    }

    private fun legacyDraftKey(account: String) = "${accountId(account)} $GROUP"

    private fun legacyDraftPrefs() =
        context.getSharedPreferences(LegacyDraftMigrationSource.SECURE_FILE, Context.MODE_PRIVATE)

    private fun linkedNoticePrefs() =
        context.getSharedPreferences(LinkedDeviceNotices.PREFERENCES_NAME, Context.MODE_PRIVATE)

    private fun missedLinksPrefs() = context.getSharedPreferences("missed_device_links", Context.MODE_PRIVATE)

    private fun requestHistoryPrefs() =
        context.getSharedPreferences("device_link_request_history", Context.MODE_PRIVATE)

    private fun signInAlertPrefs() =
        context.getSharedPreferences(PreferencesSignInAlertStore.PREFERENCES_NAME, Context.MODE_PRIVATE)

    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(account(LEAVING), account(STAYING)),
            activeAccountRef = LEAVING,
        )

    private fun account(label: String) =
        StateRecords.accountSummary(
            label = label,
            accountIdHex = accountId(label),
            signedOut = false,
            running = true,
        )

    private fun accountId(label: String) =
        label
            .hashCode()
            .toUInt()
            .toString(16)
            .padStart(8, '0')

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-a2"
        val GROUP = "ab".repeat(32)
    }
}
