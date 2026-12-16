package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ScopedPreferenceKey
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED_SETTING
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_NAME
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET_SETTING
import dev.ipf.whitenoise.android.translation.TranslationGlobalSettingsContent
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w400dp-h1000dp-mdpi")
class TranslationFeatureScreenshotTest : ShotsComposeV2Test() {
    @Test fun offLight() = capture("translation_settings_off_light.png")

    @Test fun largeRtl() = capture("translation_settings_large_rtl.png", enabled = true, scale = 2f, rtl = true)

    /** A saved target outside the catalog shows its recovery notice and a language prompt, not a substitute. */
    @Test
    fun unsupportedTargetLight() = capture("translation_settings_unsupported_target_light.png", savedTarget = "xx")

    /** Renders device translation settings for [savedTarget], written raw as an older or corrupt value would be. */
    private fun capture(
        name: String,
        enabled: Boolean = false,
        scale: Float = 1f,
        rtl: Boolean = false,
        savedTarget: String = "de",
    ) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val key = checkNotNull(ScopedPreferenceKey.encode(SettingScope.Device, TRANSLATION_TARGET_SETTING.id))
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .putString(key, savedTarget)
            .commit()
        val appState = scopedState()
        appState.save(SettingScope.Device, enabled = enabled)
        composeRule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, scale),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = false) {
                    Surface(
                        modifier = Modifier.size(360.dp, 650.dp).testTag("translation-fixture"),
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        SettingsList { item { TranslationGlobalSettingsContent(appState) } }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("translation-fixture").captureRoboImage("src/test/snapshots/$name")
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
        const val ACCOUNT = "account-a"
        const val ACCOUNT_ID = "self-a"
    }
}
