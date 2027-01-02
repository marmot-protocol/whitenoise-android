package dev.ipf.whitenoise.android.ui.settings

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.PrivateKeyReminderStage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.Collections

/**
 * Drives Sign out & wipe on the real Profile keys screen, in the order backup step, sheet, typed keyword, device
 * credential, wipe. A key stored here with no saved copy recorded gets the backup step first and is never promised a
 * second sign-in (#6379), and with App Lock on nothing is wiped until a fresh device credential is accepted (#6380).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1200dp-mdpi")
class AccountWipeSafetyTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    // Native calls after the screen settles; only a started wipe makes one, and MDK's wipe is NATIVE_WIPE.
    private val nativeCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** A Sign-up key nobody copied or exported gets the backup step, not the wipe sheet, when Wipe is tapped. */
    @Test
    fun anUnsavedSignUpKeyGetsTheBackupStepBeforeTheSheet() {
        render(PrivateKeyReminderStage.Pending)
        openWipe()
        assertBackupStepInsteadOfTheSheet()
    }

    /** Not now on the chat-list reminder saves nothing, so the backup step still comes first. */
    @Test
    fun notNowOnTheReminderStillGetsTheBackupStep() {
        render(PrivateKeyReminderStage.Dismissed)
        openWipe()
        assertBackupStepInsteadOfTheSheet()
    }

    /** A local key with no recorded stage, such as an imported or older account, is unknown and gets the step too. */
    @Test
    fun aLocalKeyWithNoRecordedStageGetsTheBackupStep() {
        render(stage = null)
        openWipe()
        assertBackupStepInsteadOfTheSheet()
    }

    /** A clipboard copy is not durable, and the wipe clears the app's own clipboard, so the step stays (#6379). */
    @Test
    fun copyingTheKeyToTheClipboardStillGetsTheBackupStep() {
        render(PrivateKeyReminderStage.Pending)
        composeRule.onNodeWithText(context.getString(R.string.copy_private_key)).performScrollTo().performClick()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        awaitCondition("the private key must reach the clipboard") {
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString() == RAW_KEY
        }
        openWipe()
        assertBackupStepInsteadOfTheSheet()
    }

    /** Wipe without saving goes on to a sheet that says no saved copy is recorded, and the typed check then wipes. */
    @Test
    fun wipeWithoutSavingGoesOnWithoutPromisingASecondSignIn() {
        render(PrivateKeyReminderStage.Pending)
        openWipe()
        composeRule.onNodeWithTag(WIPE_BACKUP_WIPE_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText(context.getString(R.string.sign_out_and_wipe_sheet_no_saved_copy))).performScrollTo()
        assertAbsent(hasText(context.getString(R.string.sign_out_and_wipe_sheet_fresh_start)))
        confirmWipeSheet()
        typeAndConfirmWipe()
        awaitNativeWipe()
    }

    /** Save key ends the wipe and opens the encrypted export, so nothing is wiped while the key is saved. */
    @Test
    fun saveKeyOpensTheExportAndWipesNothing() {
        val state = render(PrivateKeyReminderStage.Pending)
        openWipe()
        composeRule.onNodeWithTag(WIPE_BACKUP_SAVE_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("profile_keys.export_password").assertIsDisplayed()
        assertAbsent(hasTestTag(WIPE_BACKUP_STEP_TAG))
        assertAbsent(sheetWipeButton())
        assertFalse(state.wipeInProgress)
        assertTrue("saving the key must not reach native wipe work: $nativeCalls", nativeCalls.isEmpty())
    }

    /** A saved key goes straight to the sheet and its promise of a second sign-in, and with App Lock off it wipes. */
    @Test
    fun aSavedKeyGoesStraightToTheSheetAndWipes() {
        render(PrivateKeyReminderStage.Saved)
        openWipe()
        composeRule.onNode(hasText(context.getString(R.string.sign_out_and_wipe_sheet_fresh_start))).performScrollTo()
        confirmWipeSheet()
        typeAndConfirmWipe()
        awaitNativeWipe()
    }

    /** With App Lock on, the typed check asks for the device credential, and a check that fails wipes nothing. */
    @Test
    fun withAppLockOnTheWipeWaitsForTheDeviceCredential() {
        val state = render(PrivateKeyReminderStage.Saved, appLock = true)
        openWipe()
        confirmWipeSheet()
        typeAndConfirmWipe()
        assertCredentialAskedAndNothingWiped(state)
    }

    /** An external signer's wipe deletes its messages too, so it waits for the device credential as well. */
    @Test
    fun anExternalSignerWipeAlsoWaitsForTheDeviceCredential() {
        val state = render(stage = null, appLock = true, external = true)
        openWipe()
        confirmWipeSheet()
        typeAndConfirmWipe()
        assertCredentialAskedAndNothingWiped(state)
    }

    /** With App Lock on, a pending or cancelled prompt wipes nothing, and an accepted credential reaches the wipe. */
    @Test
    fun anAcceptedCredentialStartsTheNativeWipe() {
        val state = render(PrivateKeyReminderStage.Saved, appLock = true)
        val accept = requestWipeBehindAPrompt(state)
        assertFalse("nothing may start while the prompt is open", state.wipeInProgress)
        assertTrue("nothing may reach native work while the prompt is open: $nativeCalls", nativeCalls.isEmpty())
        composeRule.runOnIdle { accept() }
        awaitNativeWipe()
    }

    /** A sign-out that begins while the credential prompt is open wins, so the accepted credential starts nothing. */
    @Test
    fun aSignOutThatBeginsDuringThePromptWins() {
        val state = render(PrivateKeyReminderStage.Saved, appLock = true)
        val accept = requestWipeBehindAPrompt(state)
        composeRule.runOnIdle {
            state.signOutInProgress = true
            accept()
        }
        composeRule.waitForIdle()
        assertFalse("a wipe must not start during a sign-out", state.wipeInProgress)
        assertTrue("a wipe must not reach native work during a sign-out: $nativeCalls", nativeCalls.isEmpty())
    }

    /** A confirmed wipe that lands while another wipe or sign-out is running starts nothing. */
    @Test
    fun aConfirmedWipeDoesNotStartWhileAnotherIsRunning() {
        val state = render(PrivateKeyReminderStage.Saved)
        openWipe()
        confirmWipeSheet()
        composeRule.runOnIdle { state.wipeInProgress = true }
        typeAndConfirmWipe()
        assertTrue("a second wipe must not reach native work: $nativeCalls", nativeCalls.isEmpty())
    }

    /** Renders the real Profile keys screen for a signed-in account whose key-backup stage is [stage]. */
    private fun render(
        stage: PrivateKeyReminderStage?,
        appLock: Boolean = false,
        external: Boolean = false,
    ): WhiteNoiseAppState {
        if (appLock) {
            context
                .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
                .edit()
                .putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, true)
                .commit()
        }
        val account = ShotsFixtures.account(ACCOUNT_REF, ACCOUNT_ID)
        val state = fixtureState(if (external) account.externalSigner() else account)
        state.privateKeyReminders.apply {
            if (stage != null) recordSignUp(ACCOUNT_ID)
            if (stage == PrivateKeyReminderStage.Saved) markKeySaved(ACCOUNT_ID)
            if (stage == PrivateKeyReminderStage.Dismissed) dismiss(ACCOUNT_ID)
        }
        composeRule.setContent {
            WhiteNoiseTheme {
                AccountKeysScreen(
                    appState = state,
                    onBack = {},
                    rawExportAuthenticator = RawKeyExportAuthentication { authenticated -> authenticated() },
                )
            }
        }
        composeRule.waitForIdle()
        nativeCalls.clear()
        return state
    }

    /** Requests the confirmed wipe behind a prompt the test controls, and returns the prompt's accept action. */
    private fun requestWipeBehindAPrompt(state: WhiteNoiseAppState): () -> Unit {
        var accept: (() -> Unit)? = null
        composeRule.runOnIdle {
            val prompt = RawKeyExportAuthentication { onAuthenticated -> accept = onAuthenticated }
            state.startAccountWipeAfterCredential(prompt, ACCOUNT_REF, state.runtimeGeneration)
        }
        composeRule.waitForIdle()
        return checkNotNull(accept) { "with App Lock on the wipe must ask for the device credential" }
    }

    /** Waits for the started wipe to reach MDK's account wipe. */
    private fun awaitNativeWipe() =
        awaitCondition("the confirmed wipe must reach the native wipe: $nativeCalls") {
            NATIVE_WIPE in nativeCalls
        }

    /** Waits for [condition], idling the main looper between the IO hops that settle it, and fails with [message]. */
    private fun awaitCondition(
        message: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + WIPE_TIMEOUT_NANOS
        while (!condition() && System.nanoTime() < deadline) {
            composeRule.waitForIdle()
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        assertTrue(message, condition())
    }

    /** The backup step is shown, and neither the sheet nor its promise of a second sign-in is. */
    private fun assertBackupStepInsteadOfTheSheet() {
        composeRule.onNodeWithTag(WIPE_BACKUP_STEP_TAG).assertIsDisplayed()
        composeRule.onNode(hasText(context.getString(R.string.sign_out_and_wipe_backup_title))).assertIsDisplayed()
        assertAbsent(sheetWipeButton())
        assertAbsent(hasText(context.getString(R.string.sign_out_and_wipe_sheet_fresh_start)))
    }

    /** Taps the Sign out & wipe row on the screen. */
    private fun openWipe() {
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag(WIPE_ACTION_TAG))
        composeRule.onNodeWithTag(WIPE_ACTION_TAG).performClick()
        composeRule.waitForIdle()
    }

    /** The sheet's own destructive button, as opposed to the row that opened it. */
    private fun sheetWipeButton() =
        hasText(context.getString(R.string.sign_out_and_wipe)) and
            hasClickAction() and !hasTestTag(WIPE_ACTION_TAG)

    /** Presses the sheet's destructive button, which opens the typed check. */
    private fun confirmWipeSheet() {
        composeRule.onNode(sheetWipeButton()).performScrollTo().performClick()
        composeRule.waitForIdle()
    }

    /** Types the keyword into the typed check and presses Wipe. */
    private fun typeAndConfirmWipe() {
        composeRule
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetText))
            .performTextInput(context.getString(R.string.sign_out_and_wipe_confirm_keyword))
        composeRule.onNodeWithTag(WIPE_CONFIRM_TAG).performClick()
        composeRule.waitForIdle()
    }

    /** The device credential was asked for, and nothing was wiped while it could not be given. */
    private fun assertCredentialAskedAndNothingWiped(state: WhiteNoiseAppState) {
        assertFalse("nothing may be wiped before the device credential", state.wipeInProgress)
        assertTrue("nothing may reach native work before the device credential: $nativeCalls", nativeCalls.isEmpty())
        // Robolectric has no screen lock, so the challenge is asked for and reports that it cannot be shown.
        assertEquals(
            R.string.toast_app_lock_screen_lock_required,
            (state.toast?.title as? AppText.Resource)?.resId,
        )
        assertEquals(ACCOUNT_REF, state.activeAccountRef)
    }

    /**
     * Fails when any node matches [matcher] once the screen is idle. It searches the merged tree, where a button's
     * text and its click action sit on one node, so [sheetWipeButton] can match there.
     */
    private fun assertAbsent(matcher: SemanticsMatcher) {
        composeRule.waitForIdle()
        assertTrue(
            "expected no node ${matcher.description}",
            composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty(),
        )
    }

    /** The same account held by an external signer, with no key stored on this device. */
    private fun AccountSummaryFfi.externalSigner() = copy(localSigning = false, externalSigning = true)

    /**
     * A signed-in [account] whose native runtime answers the screen's key reads and the wipe's group reads, and
     * records every call after the screen settles. MDK's wipe itself fails, which leaves the account signed in.
     */
    private fun fixtureState(account: AccountSummaryFfi): WhiteNoiseAppState {
        val native =
            Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
                proxy,
                method,
                arguments,
                ->
                when (method.name) {
                    "npub" -> "npub1syntheticwipesafety"
                    "revealNsec" -> RAW_KEY
                    // This fixture has no cached profile. Profile keys can read it while rendering the screen.
                    "userProfile", "displayName" -> null
                    "defaultProfilePseudonym" -> "Wipe fixture"
                    "chatList", "quarantinedGroups" -> emptyList<Any>().also { nativeCalls += method.name }
                    "toString" -> "AccountWipeSafetyProxy"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> {
                        nativeCalls += method.name
                        error("Unexpected native call in the wipe fixture: ${method.name}")
                    }
                }
            } as MarmotInterface
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            profileReader = { null },
            profileDisplayNameReader = { null },
            accounts = listOf(account),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = AppMarmotRuntime(rootPath = "test", marmot = native),
        )
    }

    private companion object {
        const val WIPE_CONFIRM_TAG = "profile_keys.wipe_confirm"
        const val ACCOUNT_REF = "wipe-account"
        val ACCOUNT_ID = "a".repeat(64)
        const val NATIVE_WIPE = "signOutAndWipe"
        val RAW_KEY = "nsec1" + "q".repeat(58)
        const val WIPE_TIMEOUT_NANOS = 10_000_000_000L
    }
}
