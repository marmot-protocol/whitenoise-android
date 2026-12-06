package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ManageStorageUiState
import dev.ipf.whitenoise.android.state.StoredAttachment
import dev.ipf.whitenoise.android.state.StoredAttachmentsUiState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The real activity window carries FLAG_SECURE while the largest-attachments screen is composed and protected. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class StoredAttachmentsSecureFlagAndroidTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun windowIsSecureWhileScreenSecurityIsOnAndClearsWhenTheScreenLeaves() {
        val state = appState()
        state.updateAllowChatScreenshotsInChats(false)
        var shown by mutableStateOf(true)
        show(state) { shown }
        rule.runOnIdle { assertTrue(secure()) }
        rule.runOnIdle { shown = false }
        rule.runOnIdle { assertFalse(secure()) }
    }

    @Test
    fun windowStaysUnsecuredWhileScreenshotsAreAllowedAndFollowsTheSetting() {
        val state = appState()
        state.updateAllowChatScreenshotsInChats(true)
        show(state) { true }
        rule.runOnIdle { assertFalse(secure()) }
        rule.runOnIdle { state.updateAllowChatScreenshotsInChats(false) }
        rule.runOnIdle { assertTrue(secure()) }
        rule.runOnIdle { state.updateAllowChatScreenshotsInChats(true) }
        rule.runOnIdle { assertFalse(secure()) }
    }

    private fun show(
        appState: WhiteNoiseAppState,
        visible: () -> Boolean,
    ) {
        val row = StoredAttachment("g".repeat(HEX_LENGTH), "m", "m", 0, 1_000, "image/jpeg", 0)
        rule.setContent {
            WhiteNoiseTheme {
                if (visible()) {
                    StoredAttachmentsContent(
                        appState = appState,
                        storage = ManageStorageUiState(),
                        list = StoredAttachmentsUiState(items = listOf(row), complete = true),
                        groupIdHex = null,
                        onBack = {},
                        actions = StoredAttachmentsActions({}, {}, {}, {}, {}),
                    )
                }
            }
        }
    }

    private fun secure(): Boolean {
        val flags = rule.activity.window.attributes.flags
        return flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    private fun appState(): WhiteNoiseAppState {
        val preferences = context.getSharedPreferences("stored-attachments-secure-device", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = ACCOUNT_LABEL,
                        accountIdHex = ACCOUNT_ID,
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            activeAccountRef = ACCOUNT_LABEL,
            preferences = preferences,
        )
    }

    private companion object {
        const val ACCOUNT_LABEL = "account-a"
        const val ACCOUNT_ID = "abababababababababababababababababababababababababababababababab"
        const val HEX_LENGTH = 64
    }
}
