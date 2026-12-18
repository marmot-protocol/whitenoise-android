package dev.ipf.whitenoise.android.ui.account

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.updateQuickAccountSwitching
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.ChatListTopBar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.updateTestInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Shared sheet and literal header geometry with actual theme text scaling and local-only synthetic fixtures. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ProfileSwitcherScreenshotTest : ShotsComposeV2Test() {
    @Test fun light() = capture("profile_switcher_light")

    @Test fun dark() = capture("profile_switcher_dark", dark = true)

    @Test fun amoled() = capture("profile_switcher_amoled", dark = true, amoled = true)

    @Test fun largeRtl() = capture("profile_switcher_rtl_200", dark = true, rtl = true)

    @Test fun loading() = capture("profile_switcher_loading", empty = true)

    @Test fun settingsOrigin() = capture("profile_switcher_settings_origin", settings = false)

    @Test fun headerOff() = capture("profile_header_cycle_off", header = true)

    @Test fun headerOn() = capture("profile_header_cycle_on", header = true, cycle = true)

    /** Captures the confirmation reached from a blocked profile row while the healthy profile stays active. */
    @Test
    fun recoveryConfirmation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val healthy = UiOtherFixtures.account("healthy", "aa".repeat(32))
        val blocked = UiOtherFixtures.account("blocked", "bb".repeat(32))
        NotificationBootstrapTestFixture(
            context,
            accounts = listOf(healthy, blocked),
            emitStartupNotification = false,
            onOnboardingRecoveryRequired = { it == blocked.label },
        ).use { fixture ->
            runBlocking { fixture.bootstrap() }
            composeRule.setContent {
                ShotsTheme(darkTheme = false) {
                    AccountSelectorSheet(fixture.appState, onDismiss = {}, onAddAccount = {}, onAccountSwitched = {})
                }
            }
            composeRule.onNodeWithTag("profile_switcher.profile.blocked").performClick()
            composeRule.onNodeWithText("Recover sign-in setup?").assertExists()
            assertEquals(healthy.label, fixture.appState.activeAccountRef)
            val dialogRoot = composeRule.onNode(isRoot() and hasAnyDescendant(hasText("Recover sign-in setup?")))
            dialogRoot.captureRoboImage("src/test/snapshots/profile_switcher_recovery_confirmation_light.png")
        }
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h780dp-xxhdpi")
    fun highDensity() {
        capture("profile_switcher_amoled_xxhdpi", dark = true, amoled = true)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Suppress("LongParameterList", "LongMethod")
    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        empty: Boolean = false,
        settings: Boolean = true,
        header: Boolean = false,
        cycle: Boolean = false,
    ) {
        val accounts =
            listOf("a", "b", "c").map {
                AccountSummaryFfi(it, it.repeat(64), true, false, false, true, false)
            }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app =
            WhiteNoiseAppState(
                context,
                DraftStore.forContext(context),
                { null },
                accounts,
                "a",
                profileReader = { null },
                profileRefreshRequest = {},
            )
        app.updateQuickAccountSwitching(cycle)
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f, rtl = rtl) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    if (header) {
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
                    } else {
                        WhiteNoiseModalBottomSheet(onDismissRequest = {}) {
                            ProfileSwitcherSheet(
                                state = accountSelectorState(if (empty) emptyList() else accounts, "a", empty),
                                displayName = {
                                    when (it.first()) {
                                        'a' -> "Personal profile"
                                        'b' -> "A long work profile name that wraps naturally"
                                        else -> "Weekend"
                                    }
                                },
                                shortNpub = { "npub1…${it.takeLast(4)}" },
                                avatarUrl = { null },
                                unreadCountForAccount = { if (it == "b") 1250uL else 0uL },
                                hasUnreadForAccount = { it == "c" },
                                onSelectProfile = {},
                                onAddProfile = {},
                                onDismiss = {},
                                onSettings = if (settings) ({}) else null,
                            )
                        }
                    }
                }
            }
        }
        if (header) {
            composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        } else {
            composeRule.onNodeWithTag("sheet.surface").captureRoboImage("src/test/snapshots/$name.png")
        }
    }
}
