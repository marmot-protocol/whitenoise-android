package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ScopedPreferenceKey
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED_SETTING
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_NAME
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET_SETTING
import dev.ipf.whitenoise.android.translation.TranslationGlobalSettingsContent
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.translation.TranslationProvider
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w400dp-h1000dp-mdpi")
class TranslationFeatureScreenshotTest : ShotsComposeV2Test() {
    @Test fun offAmoled() = capture("translation_settings_off_amoled.png")

    /** Capture the chooser and consent in the order they appear when changing apps. */
    @Test
    fun switchToPerfect() = capture(switchToPerfect = true)

    /** Capture the provider disclosure on initial entry with Perfect already selected. */
    @Test
    fun perfectSelected() {
        capture("translation_settings_perfect_amoled.png", provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
    }

    /** The chooser and confirmation remain readable and actionable at 200% in RTL. */
    @Test
    @Config(fontScale = 2f)
    fun perfectSelectedLargeRtl() = capture(switchToPerfect = true, largeRtl = true)

    @Test fun largeRtl() = capture("translation_settings_large_rtl.png", enabled = true, largeRtl = true)

    /** A saved target outside the catalog shows its recovery notice and a language prompt, not a substitute. */
    @Test
    fun unsupportedTargetLight() {
        capture("translation_settings_unsupported_target_light.png", savedTarget = "xx", amoled = false)
    }

    /** Renders device translation settings for [savedTarget], written raw as an older or corrupt value would be. */
    private fun capture(
        name: String? = null,
        enabled: Boolean = false,
        largeRtl: Boolean = false,
        savedTarget: String = "de",
        switchToPerfect: Boolean = false,
        provider: TranslationProvider = TranslationProvider.OFFLINE_TRANSLATOR,
        amoled: Boolean = true,
    ) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val key = checkNotNull(ScopedPreferenceKey.encode(SettingScope.Device, TRANSLATION_TARGET_SETTING.id))
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .putString(key, savedTarget)
            .commit()
        val appState = scopedState()
        TranslationPreferences(context).selectProvider(provider)
        appState.save(SettingScope.Device, enabled = enabled)
        val scale = if (largeRtl) 2f else 1f
        val look = ShotsLook(darkTheme = amoled, amoled = amoled, fontScale = scale, rtl = largeRtl)
        composeRule.setScaledContent(look) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                Surface(
                    modifier = Modifier.size(360.dp, 650.dp).testTag("translation-fixture"),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    SettingsList { item { TranslationGlobalSettingsContent(appState) } }
                }
            }
        }
        if (switchToPerfect) {
            val chooserImage =
                if (largeRtl) {
                    "translation_settings_provider_chooser_large_rtl.png"
                } else {
                    "translation_settings_provider_chooser_amoled.png"
                }
            val consentImage =
                if (largeRtl) {
                    "translation_settings_perfect_consent_large_rtl.png"
                } else {
                    "translation_settings_perfect_consent_amoled.png"
                }
            composeRule.onNodeWithTag("translation.provider").performScrollTo().performClick()
            composeRule
                .onNode(isDialog())
                .captureRoboImage("src/test/snapshots/$chooserImage")
            composeRule
                .onNodeWithTag("translation.provider_choice.perfect_offline_translator")
                .assertIsDisplayed()
                .performClick()
            val consent = isDialog() and hasAnyDescendant(hasTestTag("translation.provider_switch"))
            composeRule.waitUntil { composeRule.onAllNodes(consent).fetchSemanticsNodes().isNotEmpty() }
            composeRule
                .onNode(consent)
                .captureRoboImage("src/test/snapshots/$consentImage")
            composeRule.onNodeWithTag("translation.provider_switch").assertIsDisplayed().performClick()
            composeRule.mainClock.advanceTimeBy(SETTLE_MILLIS)
            composeRule
                .onNodeWithTag("translation.provider")
                .assert(hasText(context.getString(R.string.translation_provider_perfect)))
        }
        composeRule.waitForIdle()
        if (name != null) {
            composeRule.onNodeWithTag("translation-fixture").captureRoboImage("src/test/snapshots/$name")
        }
    }

    /** An app state with one loaded account and no legacy translation choices. */
    private fun scopedState(): WhiteNoiseAppState {
        val context: Context = ApplicationProvider.getApplicationContext()
        context
            .getSharedPreferences(TRANSLATION_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(UiOtherFixtures.account(ACCOUNT, ACCOUNT_ID)),
            activeAccountRef = ACCOUNT,
            profileReader = { null },
        )
    }

    /** Saves whichever of [enabled] and [target] is given at [scope], failing the test if a save fails. */
    private fun WhiteNoiseAppState.save(
        scope: SettingScope,
        enabled: Boolean? = null,
        target: String? = null,
    ) = runBlocking {
        enabled?.let { saveSetting(TRANSLATION_ENABLED_SETTING, scope, it).getOrThrow() }
        target?.let { saveSetting(TRANSLATION_TARGET_SETTING, scope, it).getOrThrow() }
    }

    private companion object {
        const val SETTLE_MILLIS = 500L
        const val ACCOUNT = "account-a"
        const val ACCOUNT_ID = "self-a"
    }
}
