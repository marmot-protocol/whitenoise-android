@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import android.graphics.Point
import android.os.SystemClock
import android.view.Surface
import android.view.inspector.WindowInspector
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.NPUB_PREFIX
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.account.ProfileSwitcherSheet
import dev.ipf.whitenoise.android.ui.account.accountSelectorState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
import dev.ipf.whitenoise.android.ui.qr.FlipToShowQrDialog
import dev.ipf.whitenoise.android.ui.qr.FlipToShowQrOrientation
import dev.ipf.whitenoise.android.ui.settings.SettingsHomeAccount
import dev.ipf.whitenoise.android.ui.settings.SettingsHomeContent
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import dev.ipf.whitenoise.android.ui.settings.settingsHomeState
import dev.ipf.whitenoise.android.ui.share.ShareChatPickerFullScreen
import dev.ipf.whitenoise.android.updates.AppUpdateInfo
import dev.ipf.whitenoise.android.waitUntil
import kotlinx.coroutines.cancel
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real modal windows over Settings with an isolated account projection. No sensor, camera or outbound handoff. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ProfileShareMotionDeviceTest {
    @get:Rule val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Supply the same two poses as the flip listener, then exercise the anchored share menu without exporting. */
    @Test
    fun flippedQrTurnsUprightAndBackClosesOnlyTheShareMenuFirst() {
        var pose by mutableStateOf<FlipToShowQrOrientation?>(null)
        val scene =
            SettingsRecording(scenario) {
                val profiles = rememberMotionProfiles()
                RecordingSettings(profiles)
                pose?.let { orientation ->
                    FlipToShowQrDialog(
                        appState = profiles,
                        onDismiss = { pose = null },
                        rotation = orientation.rotation,
                        isCurrent = { pose != null },
                    )
                }
            }
        val home = By.res("settings.switch_profile")
        val qr = By.desc(scene.string(R.string.profile_qr_code))
        val menuItem = scene.text(R.string.share_profile_picture)
        scene.hold(home)
        scenario.scenario.onActivity {
            pose = FlipToShowQrOrientation(inverted = true, displayRotation = Surface.ROTATION_0)
        }
        scene.hold(qr)
        val name = By.text(BRIAR)
        assertTrue(scene.find(qr).visibleBounds.centerY() < scene.find(name).visibleBounds.centerY())
        scenario.scenario.onActivity { pose = checkNotNull(pose).update(1f, Surface.ROTATION_0) }
        scene.hold(qr)
        assertTrue(scene.find(qr).visibleBounds.centerY() > scene.find(name).visibleBounds.centerY())
        scene.tap(By.desc(scene.string(R.string.share_profile)))
        scene.hold(menuItem)
        scene.device.pressBack()
        scene.absent(menuItem)
        scene.hold(qr)
        scene.tap(By.desc(scene.string(R.string.back)))
        scene.absent(qr)
        scene.hold(home)
    }

    /** Settings owns the selected row locally. Dismissing an open sheet leaves the selection unchanged. */
    @Test
    fun profileSelectorDismissesThenReopensWithSelectedAccountFirst() {
        val scene = SettingsRecording(scenario) { RecordingSettings(rememberMotionProfiles()) }
        val trigger = By.res("settings.switch_profile")
        val first = By.res("profile_switcher.profile.$BRIAR")
        val second = By.res("profile_switcher.profile.$ROBIN")
        scene.hold(trigger)
        scene.tap(trigger)
        scene.hold(second)
        assertTrue(scene.find(first).visibleBounds.top < scene.find(second).visibleBounds.top)
        scene.device.pressBack()
        scene.absent(second)
        scene.holdActiveProfile(BRIAR)
        scene.tap(trigger)
        scene.hold(second)
        // The key has a distinct clipboard action. Select the profile via the leading avatar.
        val row = scene.find(second).visibleBounds
        assertTrue(scene.device.click(row.left + scene.xFromStart(0.1f, row.width()), row.centerY()))
        scene.absent(second)
        scene.holdActiveProfile(ROBIN)
        scene.tap(trigger)
        scene.hold(first)
        assertTrue(scene.find(second).visibleBounds.top < scene.find(first).visibleBounds.top)
        scene.tap(By.desc(scene.string(R.string.close)))
        scene.absent(first)
        scene.holdActiveProfile(ROBIN)
    }

    /** The row tag and the visible account name can belong to separate accessibility nodes. */
    private fun SettingsRecording.holdActiveProfile(name: String) {
        val row = By.res("settings.active_profile")
        hold(row)
        val label = find(By.textContains(name)).visibleBounds
        val bounds = find(row).visibleBounds
        assertTrue("Expected $name inside the active row", bounds.contains(label.centerX(), label.centerY()))
    }

    /** Uses actual Android edge gestures. The incoming payload is local and can never be staged. */
    @Test
    fun incomingShareCancelsBackChangesSenderAndCommitsFromSearch() {
        var showing by mutableStateOf(false)
        val scene =
            SettingsRecording(scenario) {
                val profiles = rememberMotionProfiles()
                RecordingSettings(profiles)
                if (showing) {
                    ShareChatPickerFullScreen(
                        appState = profiles,
                        requestId = "profile-motion",
                        payload = SharePayload(text = PREVIEW, streamUris = emptyList(), intentMimeType = "text/plain"),
                        onDismiss = { showing = false },
                        onStage = { _, _ -> error("Recording cannot stage shares") },
                        controllerBinder = { _, _ -> },
                    )
                }
            }
        val home = By.res("settings.switch_profile")
        val sender = By.desc(scene.string(R.string.share_choose_sending_account))
        val sheet = scene.text(R.string.share_choose_sending_account)
        val device = scene.device
        scene.hold(home)
        scenario.scenario.onActivity { showing = true }
        scene.hold(By.text(PREVIEW))
        val edge = Point(1, device.displayHeight / 3)
        val pull = Point(device.displayWidth / 4, edge.y)
        // Request the second gesture immediately, while the first cancellation can still be settling.
        repeat(2) { assertTrue(device.swipe(arrayOf(edge, pull, edge), EDGE_STEPS)) }
        scene.hold(By.text(PREVIEW))
        scene.tap(sender)
        scene.hold(sheet)
        assertTrue(device.swipe(edge.x, edge.y, device.displayWidth / 2, edge.y, EDGE_STEPS))
        scene.absent(sheet)
        scene.hold(sender)
        scene.tap(sender)
        scene.hold(sheet)
        val name = scene.find(By.textContains(ROBIN)).visibleBounds
        assertTrue(device.click(scene.xFromStart(0.15f), name.centerY()))
        scene.absent(sheet)
        scene.hold(By.textContains(ROBIN))
        scene.tap(By.clazz("android.widget.EditText"))
        assertTrue("Keyboard must dock before Back", awaitDockedKeyboard())
        SystemClock.sleep(IME_HOLD_MS)
        scene.find(By.clazz("android.widget.EditText").focused(true))
        assertTrue("Keyboard must still be docked at Back", awaitDockedKeyboard())
        assertTrue(device.swipe(edge.x, edge.y, device.displayWidth / 2, edge.y, EDGE_STEPS))
        scene.absent(By.text(PREVIEW))
        scene.hold(home)
        scenario.scenario.onActivity { assertTrue(!showing) }
    }

    /** Waits for the real IME inset. Elapsed time alone does not show that the keyboard opened. */
    private fun awaitDockedKeyboard(): Boolean =
        waitUntil(IME_TIMEOUT_MS) {
            var docked = false
            scenario.scenario.onActivity { activity ->
                val picker =
                    WindowInspector.getGlobalWindowViews().firstOrNull {
                        it !== activity.window.decorView && it.isShown && it.hasWindowFocus()
                    } ?: return@onActivity
                val insets = ViewCompat.getRootWindowInsets(picker)
                val ime = WindowInsetsCompat.Type.ime()
                docked = insets?.isVisible(ime) == true && insets.getInsets(ime).bottom > 0
            }
            docked
        }

    private companion object {
        const val IME_TIMEOUT_MS = 5_000L
        const val PREVIEW = "Saturday trail map"
        const val EDGE_STEPS = 48
        const val IME_HOLD_MS = 850L
    }
}

private const val BRIAR = "Briar"
private const val ROBIN = "Robin"
internal val BRIAR_KEY = NPUB_PREFIX + "q".repeat(52) + "zqujme"
internal val ROBIN_ID = "22".repeat(32)
private val ROBIN_KEY = NPUB_PREFIX + "yg3z".repeat(12) + "yg3q" + "2pw2gm"

/** No platform services or engine. Preseed the in-memory presentation and key caches for two synthetic labels. */
@Composable
internal fun rememberMotionProfiles(): WhiteNoiseAppState {
    val context = LocalContext.current.applicationContext
    val store = remember { "record-profile-${System.nanoTime()}" }
    val app =
        remember(context) {
            val accounts =
                listOf(
                    AccountSummaryFfi(BRIAR, "00".repeat(32), true, false, false, true, false),
                    AccountSummaryFfi(ROBIN, ROBIN_ID, true, false, false, true, false),
                )
            val keys = mapOf(BRIAR to BRIAR_KEY, ROBIN to ROBIN_KEY)
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { reference ->
                    accounts.find { it.label == reference || keys[it.label] == reference }?.accountIdHex
                },
                accounts = accounts,
                activeAccountRef = BRIAR,
                profileReader = { null },
                profileDisplayNameReader = { id -> accounts.find { it.accountIdHex == id }?.label },
                profileRefreshRequest = {},
                marmotRuntimeFactory = { error("Profile recording must remain offline") },
                schedulePushWakeRecovery = { false },
                preferences = context.getSharedPreferences(store, Context.MODE_PRIVATE),
            ).apply {
                accounts.forEach { account ->
                    profiles.seedPresentationForTest(account.accountIdHex, ProfilePresentation(account.label, null))
                    profiles.npubs.put(account.accountIdHex, keys.getValue(account.label))
                }
            }
        }
    DisposableEffect(app) {
        onDispose {
            app.profileScope.cancel()
            app.mutationsScope.cancel()
            context.deleteSharedPreferences(store)
        }
    }
    return app
}

/** Production Settings trigger and switcher content, without the account refresh and activation transactions. */
@Composable
private fun RecordingSettings(app: WhiteNoiseAppState) {
    var selected by remember { mutableStateOf(BRIAR) }
    var open by remember { mutableStateOf(false) }
    val id = app.accounts.single { it.label == selected }.accountIdHex
    SettingsHomeContent(
        state = settingsHomeState(hasActiveAccount = true, selfUpdateEnabled = false),
        account = SettingsHomeAccount(selected, app.shortNpub(id), id, null, app.npubForDisplay(id)),
        profileCount = app.accounts.size,
        appUpdateInfo = AppUpdateInfo("2026.9.11", null, null, null, null),
        versionName = "2026.9.11",
        onBack = {},
        onOpenShareConnect = {},
        onAddProfile = {},
        onSwitchProfile = { open = true },
        onOpenDetail = {},
        onAppUpdateAction = {},
    )
    if (open) {
        RecordingSwitcher(app, selected, onDismiss = { open = false }) {
            selected = it
            open = false
        }
    }
}

/** Reopen the switcher with the current account so its row order can be verified. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
private fun RecordingSwitcher(
    app: WhiteNoiseAppState,
    selected: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val motion = rememberSheetTerminalMotion(sheet)
    val close = { motion.close(onDismiss) }
    WhiteNoiseModalBottomSheet(
        onDismissRequest = close,
        sheetState = sheet,
        interactionEnabled = motion.acceptsInput,
        modifier = Modifier.semantics { testTagsAsResourceId = true },
    ) {
        ProfileSwitcherSheet(
            state = accountSelectorState(app.accounts, selected, refreshing = false),
            displayName = app::accountDisplayNameCached,
            shortNpub = app::shortNpub,
            npub = app::npubForDisplay,
            avatarUrl = { null },
            unreadCountForAccount = { 0uL },
            enabled = motion.acceptsInput,
            onSelectProfile = onSelect,
            onAddProfile = {},
            onDismiss = close,
        )
    }
}
