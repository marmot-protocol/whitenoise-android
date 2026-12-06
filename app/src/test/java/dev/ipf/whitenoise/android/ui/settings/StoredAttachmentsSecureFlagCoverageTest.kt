package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The stored attachments list blocks captures exactly as chats do; the viewer dialog inherits its window flag. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class StoredAttachmentsSecureFlagCoverageTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun listHoldsSecureFlagWhenScreenshotsAreBlocked() {
        val state = appState()
        state.updateAllowChatScreenshotsInChats(false)
        showList(state)
        composeRule.runOnIdle { assertTrue(secure()) }
    }

    @Test fun listFollowsAllowScreenshotsSetting() {
        val state = appState()
        state.updateAllowChatScreenshotsInChats(true)
        showList(state)
        composeRule.runOnIdle {
            assertFalse(secure())
            state.updateAllowChatScreenshotsInChats(false)
        }
        composeRule.runOnIdle { assertTrue(secure()) }
    }

    private fun showList(appState: WhiteNoiseAppState) {
        val row = StoredAttachment("g".repeat(64), "m", "m", 0, 1_000, "image/jpeg", 0)
        composeRule.setContent {
            WhiteNoiseTheme {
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

    private fun secure(): Boolean {
        val flags = composeRule.activity.window.attributes.flags
        return flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    private fun appState(): WhiteNoiseAppState {
        val preferences = context.getSharedPreferences("stored-attachments-secure", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = "account-a",
                        accountIdHex = "ab".repeat(32),
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            activeAccountRef = "account-a",
            preferences = preferences,
        )
    }
}
