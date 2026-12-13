package dev.ipf.whitenoise.android.ui.account

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.updateAccountUnreadCount
import dev.ipf.whitenoise.android.state.updateQuickAccountSwitching
import dev.ipf.whitenoise.android.ui.chats.ChatListTopBar
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import dev.ipf.whitenoise.android.ui.settings.ChatsScreen
import dev.ipf.whitenoise.android.ui.updateTestInfo
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** The other-account avatars, the retained update emblem and the Appearance toggle, on local test identities. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class QuickAccountSwitchingScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val clock = ShotsClockRule()

    @Test fun light() = capture("quick_account_switching_light")

    @Test fun dark() = capture("quick_account_switching_dark", dark = true)

    @Test fun amoled() = capture("quick_account_switching_amoled", dark = true, amoled = true)

    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h780dp-xxhdpi")
    fun highDensity() = capture("quick_account_switching_amoled_xxhdpi", dark = true, amoled = true)

    /** Right-to-left at double type: the stack mirrors and stays clear of the actions. */
    @Test fun largeRtl() = capture("quick_account_switching_rtl_200", dark = true, rtl = true)

    /** Off: the active avatar stands alone with no other accounts beside it. */
    @Test fun off() = capture("quick_account_switching_off", enabled = false)

    /** Full Appearance content preserves the editor rows without text straddling the bottom edge fade. */
    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
    fun appearance() = capture("quick_account_switching_appearance_light", settings = true, enabled = false)

    /** The default-on Appearance preference in AMOLED right-to-left, tall enough to keep its row in view. */
    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
    fun appearanceAmoledRtl() {
        capture(
            "quick_account_switching_appearance_amoled_rtl",
            dark = true,
            amoled = true,
            rtl = true,
            settings = true,
        )
    }

    @Suppress("LongParameterList")
    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        settings: Boolean = false,
        enabled: Boolean? = null,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences =
            context.getSharedPreferences("quick-account-switching-screenshot-$name", Context.MODE_PRIVATE).also {
                it.edit().clear().commit()
            }
        val app =
            WhiteNoiseAppState(
                context,
                DraftStore.forContext(context),
                { null },
                listOf(
                    AccountSummaryFfi("a", "aa".repeat(32), true, false, false, true, false),
                    AccountSummaryFfi("b", "bb".repeat(32), true, false, false, true, false),
                ),
                "a",
                preferences = preferences,
                profileReader = { null },
                profileRefreshRequest = {},
            )
        enabled?.let(app::updateQuickAccountSwitching)
        app.updateAccountUnreadCount("b", 3uL)
        composeRule.setFeatureShotSurface(
            darkTheme = dark,
            amoled = amoled,
            fontScale = if (rtl) 2f else 1f,
            rtl = rtl,
            modifier = Modifier.fillMaxSize(),
        ) {
            if (settings) {
                ChatsScreen(app, {}, {})
            } else {
                Column {
                    ChatListTopBar(
                        app,
                        false,
                        "",
                        remember { FocusRequester() },
                        {},
                        {},
                        {},
                        {},
                        {},
                        {},
                        onSwitchToAccount = {},
                        updateInfo = updateTestInfo(),
                        selfUpdateEnabled = true,
                    )
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
