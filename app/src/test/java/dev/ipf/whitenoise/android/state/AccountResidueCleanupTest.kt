package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.notifications.ConversationNotificationRoutingPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationScope
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPreferences
import dev.ipf.whitenoise.android.notifications.OverridableConversationNotificationCategory
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_NAME
import dev.ipf.whitenoise.android.ui.conversation.WAVE_DISMISSAL_PREFERENCES_NAME
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Sign Out & Wipe drops the departing account's per-chat choices while a second account on the device keeps its
 * own, including one whose label starts with the departing label (#4620).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccountResidueCleanupTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @Test
    fun wipeDropsOnlyTheDepartingAccountsChoicesAndExports() =
        runBlocking {
            seed(LEAVING)
            seed(STAYING)
            val exports = File(context.cacheDir, AUDIT_LOG_SHARE_DIRECTORY).apply { mkdirs() }
            File(exports, "staged.zip").writeText("audit copy")
            val state = appState()

            state.clearWipedAccountResidue(LEAVING, wipedShareAccount = null, knownGroupIds = setOf(GROUP))

            assertSeeded(LEAVING, present = false)
            assertSeeded(STAYING, present = true)
            assertTrue(translations().getBoolean("global", false))
            assertFalse(exports.exists())
        }

    @Test
    fun plainSignOutKeepsChoicesButClearsCameraCaptures() =
        runBlocking {
            seed(LEAVING)
            val capture = File(File(context.cacheDir, MediaCacheDirs.CAMERA).apply { mkdirs() }, "capture_1.jpg")
            capture.writeText("photo")

            appState().clearSignedOutAccountResidue(LEAVING)

            assertSeeded(LEAVING, present = true)
            assertFalse(capture.exists())
        }

    @Test
    fun accountListRetentionDropsAccountsNoLongerOnTheDevice() =
        runBlocking {
            seed(LEAVING)
            seed(STAYING)
            val state = appState()
            val token = state.accountListLifetime.advance()

            state.scheduleAccountResidueReconciliation(listOf(account(STAYING, signedOut = true)), token)

            withTimeout(5_000) {
                while (vibration().pattern(LEAVING, GROUP) != ConversationVibrationPattern.SYSTEM_DEFAULT) delay(10)
                while (waves().all.keys.any { it.startsWith(waveKeyPrefix(LEAVING)) }) delay(10)
                while (translations().all.keys.any { it.startsWith(translationKey(LEAVING)) }) delay(10)
            }
            // A signed-out account can sign back in, so retention keeps its choices.
            assertSeeded(STAYING, present = true)
        }

    @Test
    fun lengthPrefixedKeysYieldTheirExactAccount() {
        assertEquals("a:b", lengthPrefixedAccount("3:a:b:group:message", keyPrefix = ""))
        assertEquals("acct", lengthPrefixedAccount("chat:4:acct:group:target", keyPrefix = "chat:"))
        assertNull(lengthPrefixedAccount("global", keyPrefix = "chat:"))
        assertNull(lengthPrefixedAccount("chat:9:acct:group", keyPrefix = "chat:"))
        assertNull(lengthPrefixedAccount("chat:+4:acct:group", keyPrefix = "chat:"))
        assertNull(lengthPrefixedAccount("4:acct", keyPrefix = ""))
    }

    private fun seed(account: String) {
        vibration().setPattern(account, GROUP, ConversationVibrationPattern.LONG)
        translations()
            .edit()
            .putBoolean("global", true)
            .putString(translationKey(account), "ON")
            .putString(translationKey(account) + ":target", "de")
            .putString(translationKey(account) + ":outgoing", "fr")
            .commit()
        waves().edit().putBoolean(waveKeyPrefix(account) + "$GROUP:$MESSAGE", true).commit()
        val shortcut = checkNotNull(conversationShortcutId(account, GROUP))
        ConversationNotificationRoutingPreferences(context)
            .set(shortcut, OverridableConversationNotificationCategory.MENTIONS, ConversationNotificationScope.CUSTOM_FOR_THIS_CHAT)
    }

    private fun assertSeeded(
        account: String,
        present: Boolean,
    ) {
        val stored = vibration().pattern(account, GROUP) == ConversationVibrationPattern.LONG
        assertEquals("vibration for $account", present, stored)
        val translationKeys = translations().all.keys.filter { it.startsWith(translationKey(account)) }
        assertEquals("translation for $account", if (present) 3 else 0, translationKeys.size)
        val waveKeys = waves().all.keys.filter { it.startsWith(waveKeyPrefix(account)) }
        assertEquals("wave dismissal for $account", if (present) 1 else 0, waveKeys.size)
        val route =
            ConversationNotificationRoutingPreferences(context)
                .get(checkNotNull(conversationShortcutId(account, GROUP)), OverridableConversationNotificationCategory.MENTIONS)
        assertEquals("routing for $account", present, route != null)
    }

    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(account(LEAVING), account(STAYING)),
            activeAccountRef = LEAVING,
        )

    private fun account(
        label: String,
        signedOut: Boolean = false,
    ) = AccountSummaryFfi(
        label = label,
        accountIdHex = label.hashCode().toUInt().toString(16).padStart(8, '0'),
        localSigning = true,
        externalSigning = false,
        signedOut = signedOut,
        running = !signedOut,
        unlinked = false,
    )

    private fun vibration() = ConversationVibrationPreferences(context)

    private fun translations() = context.getSharedPreferences(TRANSLATION_PREFERENCES_NAME, Context.MODE_PRIVATE)

    private fun waves() = context.getSharedPreferences(WAVE_DISMISSAL_PREFERENCES_NAME, Context.MODE_PRIVATE)

    private fun translationKey(account: String) = "chat:${account.length}:$account:$GROUP"

    private fun waveKeyPrefix(account: String) = "${account.length}:$account:"

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-a2"
        val GROUP = "ab".repeat(32)
        val MESSAGE = "cd".repeat(32)
    }
}
