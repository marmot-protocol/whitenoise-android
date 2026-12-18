@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Point
import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.NPUB_PREFIX
import dev.ipf.whitenoise.android.state.StorageUsage
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import dev.ipf.whitenoise.android.updates.AppUpdateInfo
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real-time Settings recordings with local profile data, the signed-in help pager and measured storage. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class SettingsMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** The key stays open on return and resets to its short form when the profile changes. */
    @Test
    fun profileKeyRevealsRestoresAndResetsOnProfileChange() {
        var copied by mutableStateOf(false)
        val scene = SettingsRecording(scenario) { ProfileKeyRoutes(copied) { copied = true } }
        val grouped = By.text(publicKeyDisplayGroups(FIRST_KEY).joinToString(" "))
        scene.hold(By.res(SHORT_KEY_TAG))
        scene.tap(By.res(SHORT_KEY_TAG))
        scene.hold(grouped)
        scene.tap(By.res("settings.active_profile"))
        scene.hold(By.res("share_connect.copy_public_key"))
        scene.tap(By.res("share_connect.copy_public_key"))
        scene.hold(By.res("share_connect.copy_public_key"))
        scenario.scenario.onActivity { assertTrue(copied) }
        scene.tap(By.res(WHITE_NOISE_TOP_BAR_BACK_TAG))
        scene.hold(grouped)

        // The second profile supplies reduced motion locally, without changing Android's animation scales.
        scene.tap(By.res("settings.switch_profile"))
        scene.hold(By.res(SHORT_KEY_TAG))
        scene.absent(grouped)
        scene.tap(By.res(SHORT_KEY_TAG))
        scene.hold(By.text(publicKeyDisplayGroups(SECOND_KEY).joinToString(" ")))
        scene.tap(By.res("settings.switch_profile"))
        scene.hold(By.res(SHORT_KEY_TAG))
    }

    /** Reverse a swipe, page through the tour and check that a swipe in the practice sheet stays there. */
    @Test
    fun helpPagerReversesAndLeavesPracticeByToolbar() {
        val scene = SettingsRecording(scenario) { LearnWhiteNoiseScreen(onBack = {}, openSetting = { { } }) }
        val device = scene.device
        val y = device.displayHeight / 2
        val start = Point(scene.xFromStart(0.8f), y)
        val end = Point(scene.xFromStart(0.2f), y)
        val welcome = scene.text(LearnScreen.Welcome.title)
        scene.hold(welcome)
        assertTrue(device.swipe(arrayOf(start, end, start), SWIPE_STEPS))
        scene.hold(welcome)
        assertTrue(device.swipe(start.x, y, end.x, y, SWIPE_STEPS))
        scene.hold(scene.text(LearnScreen.People.title))
        assertTrue(device.swipe(end.x, y, start.x, y, SWIPE_STEPS))
        scene.hold(welcome)
        listOf(LearnScreen.People, LearnScreen.Groups, LearnScreen.Reply).forEach {
            scene.tap(By.res(LEARN_NEXT_BUTTON_TAG))
            scene.hold(scene.text(it.title))
        }
        scene.tap(By.res(LEARN_PRACTICE_REACT_TAG))
        val practice = scene.text(R.string.learn_demo_label)
        scene.hold(practice)
        val sheetY = scene.find(practice).visibleBounds.centerY()
        assertTrue(device.swipe(start.x, sheetY, end.x, sheetY, SWIPE_STEPS))
        scene.hold(practice)
        device.pressBack()
        scene.absent(practice)
        scene.hold(scene.text(LearnScreen.Reply.title))
        scene.tap(By.res(WHITE_NOISE_TOP_BAR_BACK_TAG))
        scene.hold(scene.text(LearnScreen.Groups.title))
    }

    /** Refresh from the pulsing placeholder, tap the physical bar twice in succession, then toggle legend rows. */
    @Test
    fun storageCalculationRetargetsEmphasisAndClearsSelection() {
        var usage by mutableStateOf<StorageUsage?>(null)
        val scene =
            SettingsRecording(scenario) {
                SettingsScaffold(title = stringResource(R.string.manage_storage_title), onBack = {}) {
                    SettingsList { item { StorageUsagePanel(usage) } }
                }
            }
        val header = By.res("storage.usage")
        scene.hold(header)
        SystemClock.sleep(PLACEHOLDER_MS)
        scenario.scenario.onActivity {
            usage =
                StorageUsage(
                    attachmentBytes = 55_000_000,
                    attachmentCount = 21,
                    chatDataBytes = 25_000_000,
                    unusedDatabaseBytes = 0,
                    pictureCacheBytes = 20_000_000,
                    temporaryBytes = 5_000_000,
                )
        }
        val attachments = scene.string(R.string.storage_attachments)
        val pictures = scene.string(R.string.storage_pictures)
        val messages = scene.string(R.string.storage_chat_data)
        val firstRow = By.res("storage.legend").descContains(attachments)
        scene.hold(firstRow)
        // The touch band is intentionally inaccessible. Equal vertical gaps separate it from header and legend.
        val row = scene.find(firstRow).visibleBounds
        val barY = (scene.find(header).visibleBounds.bottom + row.top) / 2

        /** Select a segment using its measured bounds and the current layout direction. */
        fun tapSegment(fraction: Float) {
            val x = row.left + scene.xFromStart(fraction, row.width())
            assertTrue(scene.device.click(x, barY))
        }
        tapSegment(0.3f)
        scene.hold(By.res("storage.usage").descContains(attachments))
        tapSegment(0.66f)
        SystemClock.sleep(RETARGET_MS)
        tapSegment(0.89f)
        scene.hold(By.res("storage.usage").descContains(pictures))
        val chatRow = By.res("storage.legend").descContains(messages)
        scene.tap(chatRow)
        scene.hold(By.res("storage.usage").descContains(messages))
        scene.tap(chatRow)
        scene.hold(By.res("storage.usage").descContains(scene.string(R.string.storage_used_by_profile)))
    }

    private companion object {
        const val SHORT_KEY_TAG = "settings.active_profile_public_key"
        const val SWIPE_STEPS = 44
        const val PLACEHOLDER_MS = 1_300L
        const val RETARGET_MS = 55L
    }
}

// Synthetic Bech32 payloads with fixed checksums. Neither fixture reads a real account.
private val FIRST_KEY = NPUB_PREFIX + "q".repeat(52) + "zqujme"
private val SECOND_KEY = NPUB_PREFIX + "q".repeat(21) + "p".repeat(8) + "q".repeat(23) + "krvh2t"

/** Retain the settings host while changing the profile that owns the displayed key. */
@Composable
private fun ProfileKeyRoutes(
    copied: Boolean,
    onCopy: () -> Unit,
) {
    val context = LocalContext.current
    // Exercise the real key gesture without reading or replacing anything on the device clipboard.
    val isolated =
        remember(context) {
            object : ContextWrapper(context) {
                /** Suppress clipboard access while exercising the copy gesture. */
                override fun getSystemService(name: String): Any? {
                    if (name == Context.CLIPBOARD_SERVICE) return null
                    return super.getSystemService(name)
                }
            }
        }
    var second by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    val holder = rememberSaveableStateHolder()
    val key = if (second) SECOND_KEY else FIRST_KEY
    val name = if (second) "Robin" else "Lake"
    val motion = if (second) false else LocalSystemAnimationsEnabled.current
    CompositionLocalProvider(LocalSystemAnimationsEnabled provides motion) {
        SettingsRouteMotion(target = sharing, depth = if (sharing) 1 else 0, ownerKey = Unit) { share ->
            if (share) {
                ShareConnectContent(
                    profile = ShareConnectProfile(name, key, key, null, ""),
                    qrContent = key,
                    copied = copied,
                    scanInvalid = false,
                    onBack = { sharing = false },
                    onShareUrl = {},
                    onSharePicture = {},
                    onCopy = onCopy,
                    onOpenScanner = {},
                )
            } else {
                holder.SaveableStateProvider("home") {
                    CompositionLocalProvider(LocalContext provides isolated) {
                        SettingsHomeContent(
                            state = settingsHomeState(hasActiveAccount = true, selfUpdateEnabled = false),
                            account = SettingsHomeAccount(name, publicKeyShortForm(key), key, null, key),
                            profileCount = 2,
                            appUpdateInfo = AppUpdateInfo("2026.9.11", null, null, null, null),
                            versionName = "2026.9.11",
                            onBack = {},
                            onOpenShareConnect = { sharing = true },
                            onAddProfile = {},
                            onSwitchProfile = { second = !second },
                            onOpenDetail = {},
                            onAppUpdateAction = {},
                        )
                    }
                }
            }
        }
    }
}

/** Real input and wall-clock holds. No Compose test clock participates in a recording. */
@OptIn(ExperimentalComposeUiApi::class)
internal class SettingsRecording(
    scenario: ActivityScenarioRule<BackOptInFixtureActivity>,
    amoled: Boolean = true,
    content: @Composable () -> Unit,
) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    val device = UiDevice.getInstance(instrumentation)

    init {
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = amoled) {
                    Surface(
                        modifier = Modifier.fillMaxSize().semantics { testTagsAsResourceId = true },
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        content()
                    }
                }
            }
        }
    }

    /** Resolve labels in the app locale used for the recording. */
    fun string(
        @StringRes id: Int,
    ): String = instrumentation.targetContext.getString(id)

    /** Find a visible control by its localized text. */
    fun text(
        @StringRes id: Int,
    ): BySelector = By.text(string(id))

    /** Mirror gesture coordinates when the device uses a right-to-left layout. */
    fun xFromStart(
        fraction: Float,
        width: Int = device.displayWidth,
    ): Int {
        val rtl = instrumentation.targetContext.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        return (width * if (rtl) 1f - fraction else fraction).toInt()
    }

    /** Wait for the requested control across activity and dialog windows. */
    fun find(selector: BySelector) =
        checkNotNull(device.wait(Until.findObject(selector), TIMEOUT_MS)) {
            "Missing $selector"
        }

    /** Resolve the current node after each layout change before clicking. */
    fun tap(selector: BySelector) = find(selector).click()

    /** Recheck the target after settling so a transient match cannot advance the test. */
    fun hold(selector: BySelector) {
        find(selector)
        SystemClock.sleep(HOLD_MS)
        find(selector)
    }

    /** Wait for the outgoing node to leave the accessibility tree. */
    fun absent(selector: BySelector) {
        assertTrue("Still visible: $selector", device.wait(Until.gone(selector), TIMEOUT_MS))
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val HOLD_MS = 600L
    }
}
