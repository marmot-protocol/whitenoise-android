package dev.ipf.whitenoise.android.ui.chats

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountSetupReadinessFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.SignUpProfileNotice
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signUpProfileDelivery
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.onboarding.SignUpProfileDraft
import dev.ipf.whitenoise.android.ui.onboarding.profileMetadata
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/** The chat-list card for a sign-up photo or text that was not published (#5935). */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class SignUpProfileReminderTest : ShotsComposeTest() {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val sent = CopyOnWriteArrayList<Pair<String, String?>>()

    @Volatile private var online = false

    /** Light theme with Retry. */
    @Test fun retryLight() = captureCard("retry_light", SignUpProfileNotice.Retry)

    /** Dark theme after the app stopped, which leads to the profile. */
    @Test fun lostDark() = captureCard("lost_dark", SignUpProfileNotice.Lost, dark = true)

    /** The text wraps and both actions stay on screen in RTL at a large font size. */
    @Test
    @Config(qualifiers = "ar-w360dp-h780dp-mdpi")
    fun retryLargeRtl() {
        captureCard("retry_large_rtl", SignUpProfileNotice.Retry, dark = true, fontScale = 1.6f, rtl = true)
    }

    /** After a restart the card opens the profile once and is gone. */
    @Test fun aLostPhotoOpensTheProfile() {
        val account = UiOtherFixtures.account("created", "11".repeat(32))
        val app =
            WhiteNoiseAppState(context, DraftStore.forContext(context), { null }, listOf(account), account.label)
        val editor = app.preferences.edit()
        editor.putBoolean("sign_up_profile_pending.${account.accountIdHex}", true).commit()
        var opened = 0
        composeRule.setFeatureShotSurface {
            app.signUpProfileDelivery.notice(account.accountIdHex)?.let { notice ->
                SignUpProfileReminder(app, notice, onEditProfile = { opened++ })
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.signup_profile_lost_detail)).assertIsDisplayed()
        composeRule.onNodeWithTag(SIGN_UP_PROFILE_REMINDER_ACTION_TAG).performClick()
        composeRule.onNodeWithTag(SIGN_UP_PROFILE_REMINDER_TAG).assertDoesNotExist()
        assertEquals(1, opened)
        assertNull(app.signUpProfileDelivery.notice(account.accountIdHex))
    }

    /** Retry on the card sends the active account's profile again, and another account's failed one stays unsent. */
    @Test fun retrySendsTheActiveAccountsProfileAgain() {
        val other = UiOtherFixtures.account("other", "22".repeat(32))
        val active = UiOtherFixtures.account("active", "11".repeat(32))
        val app =
            WhiteNoiseAppState(
                context,
                DraftStore.forContext(context),
                { null },
                listOf(other, active),
                active.label,
                initialMarmotRuntime = AppMarmotRuntime(context.cacheDir.resolve("reminder-retry").path, marmot()),
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        val delivery = app.signUpProfileDelivery
        composeRule.setFeatureShotSurface {
            delivery.notice(active.accountIdHex)?.let { SignUpProfileReminder(app, it, onEditProfile = {}) }
        }
        listOf(other, active).forEach { account ->
            val created = SignUpProfileDraft(account.label, "").profileMetadata(picture = null)
            delivery.start(account, SignUpProfileDraft(account.label, "About ${account.label}"), created)
            composeRule.waitUntil { delivery.notice(account.accountIdHex) == SignUpProfileNotice.Retry }
        }
        online = true
        composeRule.onNodeWithTag(SIGN_UP_PROFILE_REMINDER_ACTION_TAG).performClick()
        composeRule.waitUntil(5_000) { sent.isNotEmpty() }
        assertEquals(listOf("active" to "About active"), sent)
        composeRule.onNodeWithTag(SIGN_UP_PROFILE_REMINDER_TAG).assertDoesNotExist()
        assertEquals(SignUpProfileNotice.Retry, delivery.notice(other.accountIdHex))
    }

    /** Finished relay setup whose publications fail until [online], recording the account and About text of each. */
    private fun marmot(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "accountSetupReadiness" -> AccountSetupReadinessFfi.NETWORK_READY
                "userProfile" -> null
                "publishUserProfileUsingAccountRelays" -> {
                    check(online) { "Synthetic publication failure" }
                    UiOtherFixtures.publishedProfile(args).also { sent += (args[0] as String) to it.about }
                }
                "toString" -> "ReminderRetryMarmot"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> throw UnsupportedOperationException("Unused native test call: ${method.name}")
            }
        } as MarmotInterface

    /** Records the card and presses both of its actions. */
    private fun captureCard(
        name: String,
        notice: SignUpProfileNotice,
        dark: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        val pressed = mutableListOf<String>()
        composeRule.setFeatureShotSurface(darkTheme = dark, fontScale = fontScale, rtl = rtl) {
            Box(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
                SignUpProfileReminderBanner(
                    notice,
                    onAction = { pressed += "action" },
                    onNotNow = { pressed += "later" },
                )
            }
        }
        composeRule.onNodeWithTag(SIGN_UP_PROFILE_REMINDER_TAG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/sign_up_profile_card_$name.png")
        composeRule.onNodeWithTag(SIGN_UP_PROFILE_REMINDER_NOT_NOW_TAG).performClick()
        composeRule.onNodeWithTag(SIGN_UP_PROFILE_REMINDER_ACTION_TAG).performClick()
        assertEquals(listOf("later", "action"), pressed)
    }
}
