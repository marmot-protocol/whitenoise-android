package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.state.TtsAutoReadPreferences
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitSavedSettingUi
import dev.ipf.whitenoise.android.state.saveTtsAutoReadInChat
import dev.ipf.whitenoise.android.state.ttsAutoReadForDevice
import dev.ipf.whitenoise.android.state.ttsAutoReadInGroup
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.settings.TTS_AUTO_READ_GLOBAL_DEFAULT_ROW_TAG
import dev.ipf.whitenoise.android.ui.settings.TextToSpeechScreen
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en")
class TtsAutoReadScreenIntegrationTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val accountA = "account-a"
    private val accountB = "account-b"
    private val groupId = "group-a"

    @Before
    fun clearPreferences() {
        context
            .getSharedPreferences(TtsAutoReadPreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    /** The uniquely tagged device toggle saves the device level of the scoped setting. */
    @Test fun textToSpeechScreenTogglePersistsDeviceDefault() {
        val appState = appState(activeAccountRef = accountA)
        composeRule.setUiOtherContent { TextToSpeechScreen(appState = appState, onBack = {}) }
        composeRule.onNodeWithTag(TTS_AUTO_READ_GLOBAL_DEFAULT_ROW_TAG).assertIsOff()
        composeRule.onNodeWithTag(TTS_AUTO_READ_GLOBAL_DEFAULT_ROW_TAG).performClick()
        composeRule.waitUntil(WRITE_TIMEOUT_MS) {
            ShadowLooper.idleMainLooper()
            appState.ttsAutoReadForDevice().source == SettingSource.Device
        }
        assertTrue(appState.ttsAutoReadForDevice().value)
        composeRule.awaitSavedSettingUi(hasTestTag(TTS_AUTO_READ_GLOBAL_DEFAULT_ROW_TAG) and isOn())
    }

    /** A chat's choice belongs to the account that made it; the same group under another account inherits. */
    @Test fun chatChoiceStaysWithItsAccount() {
        val appState = appState(activeAccountRef = accountA)
        appState.saveTtsAutoReadInChat(groupId, true)
        assertTrue(appState.ttsAutoReadInGroup(groupId, accountA))
        assertFalse(appState.ttsAutoReadInGroup(groupId, accountB))

        runBlocking { appState.setActiveAccount(accountB) }
        assertFalse(appState.isConversationAutoRead(groupId))
        appState.saveTtsAutoReadInChat(groupId, false)
        assertTrue(appState.ttsAutoReadInGroup(groupId, accountA))
        assertFalse(appState.ttsAutoReadInGroup(groupId, accountB))
    }

    private fun appState(activeAccountRef: String): WhiteNoiseAppState =
        UiOtherFixtures.appState(
            context,
            activeAccountRef,
            accounts = listOf(accountSummary(accountA, "id-a"), accountSummary(accountB, "id-b")),
        )

    /** Builds a running local-signing account summary with the given label and id. */
    private fun accountSummary(
        label: String,
        accountIdHex: String,
    ) = UiOtherFixtures.account(label, accountIdHex)

    private companion object {
        const val WRITE_TIMEOUT_MS = 5_000L
    }
}
