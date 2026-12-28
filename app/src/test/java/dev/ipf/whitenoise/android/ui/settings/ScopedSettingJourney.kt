package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.ScopedSettingSpec
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.group.chatSettingRowTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking

/**
 * One scoped setting's light-theme journey: the [device] value set at [deviceRowTag] on [deviceScreen], the [account]
 * value on Chat defaults, and the [chat] value one chat chooses over it. Goldens: `<feature>_journey_<n>_<step>`.
 */
internal class ScopedSettingJourney<T : Any>(
    val feature: String,
    val spec: ScopedSettingSpec<T>,
    val device: T,
    val account: T,
    val chat: T,
    val deviceRowTag: String,
    val deviceScreen: @Composable (WhiteNoiseAppState) -> Unit,
)

/**
 * Captures [journey] as full-screen steps. A picker setting takes five: the device row, the Chat defaults page, the
 * account picker, a chat's row inheriting the account, and that chat's picker once it chose its own value. An on/off
 * switch takes four: the device row, Chat defaults with its reset button, a chat's row inheriting the account, and that
 * chat's row with its reset button once it chose its own value. A step whose golden differs or is
 * missing does not stop the later steps, so one run writes every step's actual image; the first failure is rethrown.
 */
internal fun <T : Any> ComposeContentTestRule.captureScopedSettingJourney(journey: ScopedSettingJourney<T>) {
    val appState = journeyAppState()
    val owner = requireNotNull(appState.settingOwner())
    appState.save(journey.spec, SettingScope.Device, journey.device)
    appState.save(journey.spec, SettingScope.Account(owner), journey.account)
    val controller = journeyController(appState)
    val chooseLanguage = journey.spec == TRANSLATION_TARGET
    val overviewSpec = if (chooseLanguage) TRANSLATION_ENABLED else journey.spec
    var step by mutableIntStateOf(STEP_DEVICE)
    val failures = mutableListOf<AssertionError>()
    try {
        setContent {
            WhiteNoiseTheme(darkTheme = false) {
                when (step) {
                    STEP_DEVICE -> journey.deviceScreen(appState)
                    STEP_ACCOUNT -> ChatDefaultsScreen(appState, onBack = {})
                    else -> GroupDetailsScreen(appState = appState, controller = controller, onBack = {}, onLeft = {})
                }
            }
        }
        waitForIdle()
        onNodeWithTag(journey.deviceRowTag).performScrollTo()
        capture(journey, 1, "device", failures)
        step = STEP_ACCOUNT
        waitForIdle()
        val inline = journey.spec.inlineBooleanSpec != null
        val accountTag = chatDefaultsRowTag(overviewSpec)
        if (inline) onNodeWithTag(scopedSettingResetTag(accountTag)).performScrollTo()
        capture(journey, 2, "account", failures)
        if (!inline) {
            onNodeWithTag(accountTag).performScrollTo().performClick()
            if (chooseLanguage) onNodeWithTag(chatDefaultsRowTag(TRANSLATION_TARGET)).performScrollTo().performClick()
            capture(journey, 3, "account_picker", failures)
        }
        step = STEP_CHAT
        waitForIdle()
        onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
        waitForIdle()
        val chatTag = chatSettingRowTag(overviewSpec)
        val row = onNodeWithTag(chatTag).performScrollTo()
        capture(journey, if (inline) 3 else 4, "chat", failures)
        appState.save(journey.spec, SettingScope.Chat(owner, controller.group.groupIdHex), journey.chat)
        if (inline) {
            waitForIdle()
            onNodeWithTag(scopedSettingResetTag(chatTag)).performScrollTo()
            capture(journey, 4, "chat_overridden", failures)
        } else {
            row.performClick()
            if (chooseLanguage) onNodeWithTag(chatSettingRowTag(TRANSLATION_TARGET)).performScrollTo().performClick()
            capture(journey, 5, "chat_picker", failures)
        }
    } finally {
        controller.onCleared()
    }
    failures.firstOrNull()?.let { first ->
        failures.drop(1).forEach(first::addSuppressed)
        throw first
    }
}

/** Records journey step [number], named [step], once the screen settles. */
private fun ComposeContentTestRule.capture(
    journey: ScopedSettingJourney<*>,
    number: Int,
    step: String,
    failures: MutableList<AssertionError>,
) {
    waitForIdle()
    try {
        captureScreenRoboImage("src/test/snapshots/${journey.feature}_journey_${number}_$step.png")
    } catch (failure: AssertionError) {
        failures += failure
    }
}

/** Saves [value] for [spec] at [at] and waits for the commit. */
private fun <T : Any> WhiteNoiseAppState.save(
    spec: ScopedSettingSpec<T>,
    at: SettingScope,
    value: T,
) {
    runBlocking { saveSetting(spec.key, at, value).getOrThrow() }
}

/** One loaded account over cleared preferences. */
private fun journeyAppState(): WhiteNoiseAppState {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context
        .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        .edit()
        .clear()
        .commit()
    return WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore(UiOtherFixtures.NoDrafts),
        accountIdHexResolver = { "self-a" },
        accounts = listOf(UiOtherFixtures.account("account-a", "self-a")),
        activeAccountRef = "account-a",
        profileReader = { null },
    )
}

/** A named three-member group the journey's account belongs to. */
private fun journeyController(appState: WhiteNoiseAppState): ConversationController =
    ConversationController(
        appState = appState,
        initialGroup = UiOtherFixtures.groupRecord("group-journey", "nostr-group-journey").copy(name = "Design team"),
        initialMemberSnapshot =
            GroupMemberSnapshot(
                listOf(
                    AppGroupMemberRecordFfi("self-a", account = "account-a", local = true),
                    AppGroupMemberRecordFfi("member-b", account = null, local = false),
                    AppGroupMemberRecordFfi("member-c", account = null, local = false),
                ),
            ),
    )

private const val STEP_DEVICE = 0
private const val STEP_ACCOUNT = 1
private const val STEP_CHAT = 2
