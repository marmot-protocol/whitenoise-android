package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.LONG_MESSAGE_COLLAPSE
import dev.ipf.whitenoise.android.state.ScopedSettingSpec
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.TTS_AUTO_READ
import dev.ipf.whitenoise.android.state.WIDE_GROUP_MESSAGES
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitSavedSettingUi
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.settingForAccount
import dev.ipf.whitenoise.android.state.settingForChat
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.group.chatSettingRowTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import kotlin.math.abs

/**
 * Covers switches and their in-row reset buttons in Chat settings and Chat defaults.
 * Checks saved overrides across parent changes, recovery after failed writes,
 * and TalkBack semantics distinguish switch state and reset action target.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class ScopedBooleanSwitchBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Each chat switch toggles in one tap and offers reset while overridden. */
    @Test
    fun allThreeChatBooleanSettingsToggleWithoutDialogAndReset() {
        val appState = freshAppState()
        val controller = groupController(appState)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    GroupDetailsScreen(appState = appState, controller = controller, onBack = {}, onLeft = {})
                }
            }
            composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
            listOf(TTS_AUTO_READ, LONG_MESSAGE_COLLAPSE, WIDE_GROUP_MESSAGES).forEach { spec ->
                verifyChatSwitchCycle(appState, spec)
            }
            // Translation still opens its dedicated page rather than toggling inline.
            composeRule.onNodeWithTag(chatSettingRowTag(TRANSLATION_ENABLED)).performScrollTo().performClick()
            composeRule.onNodeWithTag(chatSettingRowTag(TRANSLATION_TARGET)).assertIsDisplayed()
        } finally {
            controller.onCleared()
        }
    }

    /**
     * Toggling a chat setting twice so its explicit choice matches the account default keeps the override saved,
     * so a later account-default change does not alter that chat until the user taps Use account default.
     */
    @Test
    fun explicitChoiceMatchingParentSurvivesParentChangeUntilReset() {
        val appState = freshAppState()
        val owner = requireNotNull(appState.settingOwner())
        val controller = groupController(appState)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    GroupDetailsScreen(appState = appState, controller = controller, onBack = {}, onLeft = {})
                }
            }
            composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
            val row = chatSettingRowTag(TTS_AUTO_READ)
            val resetRow = scopedSettingResetTag(row)
            val resetTo = { value: String ->
                hasContentDescription("Use account default for ${context.getString(TTS_AUTO_READ.title)} ($value)")
            }

            // Inherited Off (device default is false).
            composeRule.onNodeWithTag(row).performScrollTo().assert(isOff())
            composeRule.onNodeWithTag(resetRow).assertDoesNotExist()

            // Tap 1: explicit On.
            composeRule.onNodeWithTag(row).performClick()
            awaitWrite { appState.settingForChat(TTS_AUTO_READ.key, GROUP_ID, ACCOUNT_A).explicitValue == true }
            composeRule.awaitSavedSettingUi(hasTestTag(row) and isOn() and hasText("This chat"))

            // Tap 2: explicit Off — matches parent (Off), yet remains an explicit override!
            composeRule.onNodeWithTag(row).performClick()
            awaitWrite { appState.settingForChat(TTS_AUTO_READ.key, GROUP_ID, ACCOUNT_A).explicitValue == false }
            composeRule.awaitSavedSettingUi(hasTestTag(row) and isOff() and hasText("This chat"))
            composeRule
                .onNodeWithTag(resetRow)
                .performScrollTo()
                .assert(resetTo("Off"))

            // Changing the account updates the reset hint while the chat stays Off.
            runBlocking { appState.saveSetting(TTS_AUTO_READ.key, SettingScope.Account(owner), true).getOrThrow() }
            composeRule.awaitSavedSettingUi(hasTestTag(resetRow) and resetTo("On"))
            composeRule.onNodeWithTag(row).assert(isOff() and hasText("This chat"))
            assertFalse(appState.settingForChat(TTS_AUTO_READ.key, GROUP_ID, ACCOUNT_A).value)

            // Tapping Use account default clears the override and inherits the new account default (On).
            composeRule.onNodeWithTag(resetRow).performClick()
            awaitWrite { appState.settingForChat(TTS_AUTO_READ.key, GROUP_ID, ACCOUNT_A).explicitValue == null }
            composeRule.awaitSavedSettingUi(hasTestTag(row) and isOn())
            composeRule.onNodeWithTag(resetRow).assertDoesNotExist()
            assertTrue(appState.settingForChat(TTS_AUTO_READ.key, GROUP_ID, ACCOUNT_A).value)
        } finally {
            controller.onCleared()
        }
    }

    /** Chat defaults uses the same one-tap switch + Use device default reset pattern for all three boolean settings. */
    @Test
    fun accountChatDefaultsToggleAndResetExposeAccessibleLabels() {
        val appState = freshAppState()
        composeRule.setContent { WhiteNoiseTheme { ChatDefaultsScreen(appState, onBack = {}) } }

        listOf(TTS_AUTO_READ, LONG_MESSAGE_COLLAPSE, WIDE_GROUP_MESSAGES).forEach { spec ->
            verifyAccountSwitchCycle(appState, spec)
        }
    }

    /** Hold the write queue so both clicks see the inherited state before either save commits. */
    @Test
    fun twoTapsBeforeCommitKeepAnExplicitChoiceMatchingTheDefault() {
        val appState = freshAppState()
        val controller = groupController(appState)
        var chat by mutableStateOf(false)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    if (chat) {
                        GroupDetailsScreen(appState, controller, onBack = {}, onLeft = {})
                    } else {
                        ChatDefaultsScreen(appState, onBack = {})
                    }
                }
            }
            val accountTag = chatDefaultsRowTag(TTS_AUTO_READ)
            tapTwiceBeforeSave(appState, accountTag)
            awaitWrite { appState.settingForAccount(TTS_AUTO_READ.key, ACCOUNT_A)?.explicitValue == false }
            composeRule.awaitSavedSettingUi(hasTestTag(accountTag) and isOff() and hasText("This account"))

            chat = true
            composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
            val chatTag = chatSettingRowTag(TTS_AUTO_READ)
            tapTwiceBeforeSave(appState, chatTag)
            awaitWrite { appState.settingForChat(TTS_AUTO_READ.key, GROUP_ID, ACCOUNT_A).explicitValue == false }
            composeRule.awaitSavedSettingUi(hasTestTag(chatTag) and isOff() and hasText("This chat"))
        } finally {
            controller.onCleared()
        }
    }

    /**
     * The reset's touch target stays clear of the switch and the title: a tap on the switch's centre toggles
     * the row and keeps the override, and a tap on the title's last letter toggles it back without resetting.
     * Returns the reset's unclipped bounds.
     */
    private fun verifySwitchAreaTogglesBesideReset(
        appState: WhiteNoiseAppState,
        spec: ScopedSettingSpec<Boolean>,
        row: String,
        inherited: Boolean,
    ): Rect {
        val resetDp = composeRule.onNodeWithTag(scopedSettingResetTag(row)).getUnclippedBoundsInRoot()
        val reset =
            with(composeRule.density) {
                Rect(resetDp.left.toPx(), resetDp.top.toPx(), resetDp.right.toPx(), resetDp.bottom.toPx())
            }
        val switch = switchBounds(row)
        val title =
            composeRule
                .onNode(
                    hasText(context.getString(spec.title)) and hasAnyAncestor(hasTestTag(row)),
                    useUnmergedTree = true,
                ).fetchSemanticsNode()
                .boundsInRoot
        assertFalse("reset $reset overlaps switch $switch", reset.overlaps(switch))
        assertFalse("reset $reset overlaps title $title", reset.overlaps(title))
        val titleEnd = Offset(title.right - with(composeRule.density) { 1.dp.toPx() }, title.center.y)
        listOf(switch.center, titleEnd).forEachIndexed { tap, position ->
            composeRule.onRoot().performTouchInput { click(position) }
            val expected = if (tap == 0) inherited else !inherited
            awaitWrite { appState.settingForAccount(spec.key, ACCOUNT_A)?.explicitValue == expected }
            composeRule.waitForIdle()
        }
        return reset
    }

    /** The decorative switch inside [row]: the descendant drawn at the Material switch's 52x32dp size. */
    private fun switchBounds(row: String): Rect {
        val width = with(composeRule.density) { 52.dp.toPx() }
        val height = with(composeRule.density) { 32.dp.toPx() }
        val node = composeRule.onNodeWithTag(row, useUnmergedTree = true).fetchSemanticsNode()
        val all = generateSequence(listOf(node)) { level -> level.flatMap { it.children }.ifEmpty { null } }.flatten()
        return all
            .map { it.boundsInRoot }
            .single { abs(it.width - width) < 1f && abs(it.height - height) < 1f }
    }

    /** Exercise the real switch callback twice while writes are queued, without a timing-dependent delay. */
    private fun tapTwiceBeforeSave(
        appState: WhiteNoiseAppState,
        tag: String,
    ) {
        val row = composeRule.onNodeWithTag(tag).performScrollTo().assert(isOff())
        val order = appState.scopedSettings.saveOrder
        assertTrue(order.tryLock())
        try {
            row.performClick().performClick()
        } finally {
            order.unlock()
        }
    }

    /** Checks the account override and the accessible name of its device reset. */
    private fun verifyAccountSwitchCycle(
        appState: WhiteNoiseAppState,
        spec: ScopedSettingSpec<Boolean>,
    ) {
        val row = chatDefaultsRowTag(spec)
        val resetRow = scopedSettingResetTag(row)
        val inherited = spec.key.default()
        val inheritedLabel = context.getString(if (inherited) R.string.setting_on else R.string.setting_off)
        val chosenLabel = context.getString(if (inherited) R.string.setting_off else R.string.setting_on)
        val inheritedState = if (inherited) isOn() else isOff()
        val chosenState = if (inherited) isOff() else isOn()
        composeRule
            .onNodeWithTag(row)
            .performScrollTo()
            .assert(inheritedState)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "$inheritedLabel · From device"))
            .performClick()
        composeRule.onNode(isDialog()).assertDoesNotExist()
        awaitWrite { appState.settingForAccount(spec.key, ACCOUNT_A)?.explicitValue == !inherited }

        composeRule.awaitSavedSettingUi(hasTestTag(row) and chosenState and hasText("This account"))
        composeRule
            .onNodeWithTag(row)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, chosenLabel))
        composeRule
            .onNodeWithTag(resetRow)
            .performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(hasAnyAncestor(hasTestTag(row)))
            .assertWidthIsEqualTo(40.dp)
            .assertHeightIsEqualTo(48.dp)
            .assert(hasContentDescription("Use device default for ${context.getString(spec.title)} ($inheritedLabel)"))
        val resetBounds = verifySwitchAreaTogglesBesideReset(appState, spec, row, inherited)
        composeRule.awaitSavedSettingUi(hasTestTag(row) and chosenState and hasText("This account"))
        // The touch padding reaching toward the title still belongs to the reset button.
        val edge = with(composeRule.density) { 4.dp.toPx() }
        composeRule.onRoot().performTouchInput { click(Offset(resetBounds.left + edge, resetBounds.center.y)) }
        awaitWrite { appState.settingForAccount(spec.key, ACCOUNT_A)?.explicitValue == null }
        composeRule.awaitSavedSettingUi(hasTestTag(row) and inheritedState)
        composeRule.onNodeWithTag(resetRow).assertDoesNotExist()
    }

    /** A failed commit keeps the persisted switch state unchanged and surfaces the save-failed notice. */
    @Test
    fun failedSaveKeepsPriorSwitchStateAndShowsNotice() {
        val failingPrefs = failingPreferences()
        failingPrefs.failCommits = true
        val appState = failingAppState(failingPrefs)
        composeRule.setContent { WhiteNoiseTheme { ChatDefaultsScreen(appState, onBack = {}) } }

        val row = chatDefaultsRowTag(WIDE_GROUP_MESSAGES)
        val resetRow = scopedSettingResetTag(row)
        composeRule
            .onNodeWithTag(row)
            .performScrollTo()
            .assert(isOff())
            .performClick()
        awaitWrite { appState.transientNotice?.title == AppText.Resource(R.string.scoped_setting_save_failed) }
        composeRule.waitForIdle()
        assertNull(appState.settingForAccount(WIDE_GROUP_MESSAGES.key, ACCOUNT_A)?.explicitValue)
        composeRule.onNodeWithTag(row).assert(isOff())
        composeRule.onNodeWithTag(resetRow).assertDoesNotExist()
    }

    /**
     * A failed reset keeps the account override and its reset button; a failed chat toggle keeps the chat
     * inheriting.
     */
    @Test
    fun failedResetAndFailedChatToggleKeepPriorState() {
        val failingPrefs = failingPreferences()
        val appState = failingAppState(failingPrefs)
        val owner = requireNotNull(appState.settingOwner(ACCOUNT_A))
        runBlocking { appState.saveSetting(LONG_MESSAGE_COLLAPSE.key, SettingScope.Account(owner), true).getOrThrow() }
        val controller = groupController(appState)
        var chat by mutableStateOf(false)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    if (chat) {
                        GroupDetailsScreen(appState = appState, controller = controller, onBack = {}, onLeft = {})
                    } else {
                        ChatDefaultsScreen(appState, onBack = {})
                    }
                }
            }
            val accountRow = chatDefaultsRowTag(LONG_MESSAGE_COLLAPSE)
            composeRule.onNodeWithTag(accountRow).performScrollTo().assert(isOn())
            failingPrefs.failCommits = true
            composeRule.onNodeWithTag(scopedSettingResetTag(accountRow)).performScrollTo().performClick()
            awaitWrite { appState.transientNotice?.title == AppText.Resource(R.string.scoped_setting_save_failed) }
            composeRule.waitForIdle()
            assertEquals(true, appState.settingForAccount(LONG_MESSAGE_COLLAPSE.key, ACCOUNT_A)?.explicitValue)
            composeRule.onNodeWithTag(accountRow).assert(isOn())
            composeRule.onNodeWithTag(scopedSettingResetTag(accountRow)).assertExists()

            appState.clearTransientNotice()
            chat = true
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
            val chatRow = chatSettingRowTag(LONG_MESSAGE_COLLAPSE)
            composeRule
                .onNodeWithTag(chatRow)
                .performScrollTo()
                .assert(isOn())
                .performClick()
            awaitWrite { appState.transientNotice?.title == AppText.Resource(R.string.scoped_setting_save_failed) }
            composeRule.waitForIdle()
            assertNull(appState.settingForChat(LONG_MESSAGE_COLLAPSE.key, GROUP_ID, ACCOUNT_A).explicitValue)
            composeRule.onNodeWithTag(chatRow).assert(isOn())
            composeRule.onNodeWithTag(scopedSettingResetTag(chatRow)).assertDoesNotExist()
        } finally {
            controller.onCleared()
        }
    }

    /** Starts with clean preferences before simulating a failed commit. */
    private fun failingPreferences(): FailingCommitPreferences =
        FailingCommitPreferences(context.getSharedPreferences("failing-scoped", Context.MODE_PRIVATE)).also {
            it.edit().clear().commit()
        }

    /** Keeps the supplied preference store across both settings screens. */
    private fun failingAppState(preferences: SharedPreferences): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            preferences = preferences,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { "self-a" },
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_A, "self-a")),
            activeAccountRef = ACCOUNT_A,
            profileReader = { null },
        )

    /** Checks both ends of a chat switch cycle against the actual device default. */
    private fun verifyChatSwitchCycle(
        appState: WhiteNoiseAppState,
        spec: ScopedSettingSpec<Boolean>,
    ) {
        val row = chatSettingRowTag(spec)
        val resetRow = scopedSettingResetTag(row)
        val title = context.getString(spec.title)
        val inherited = spec.key.default()
        val inheritedLabel = context.getString(if (inherited) R.string.setting_on else R.string.setting_off)
        val chosenLabel = context.getString(if (inherited) R.string.setting_off else R.string.setting_on)
        val state = { on: Boolean -> if (on) isOn() else isOff() }
        composeRule
            .onNodeWithTag(row)
            .performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assert(state(inherited))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "$inheritedLabel · From device"))
            .performClick()
        composeRule.onNode(isDialog()).assertDoesNotExist()
        awaitWrite { appState.settingForChat(spec.key, GROUP_ID, ACCOUNT_A).explicitValue == !inherited }
        composeRule.awaitSavedSettingUi(hasTestTag(row) and state(!inherited) and hasText("This chat"))
        composeRule
            .onNodeWithTag(row)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, chosenLabel))
        composeRule
            .onNodeWithTag(resetRow)
            .performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(hasAnyAncestor(hasTestTag(row)))
            .assert(hasContentDescription("Use account default for $title ($inheritedLabel)"))
            .performClick()
        awaitWrite { appState.settingForChat(spec.key, GROUP_ID, ACCOUNT_A).explicitValue == null }
        composeRule.awaitSavedSettingUi(hasTestTag(row) and state(inherited))
        composeRule.onNodeWithTag(resetRow).assertDoesNotExist()
        assertEquals(inherited, appState.settingForChat(spec.key, GROUP_ID, ACCOUNT_A).value)
    }

    /** Clears stored choices so each test starts with the device defaults. */
    private fun freshAppState(): WhiteNoiseAppState {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { "self-a" },
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_A, "self-a")),
            activeAccountRef = ACCOUNT_A,
            profileReader = { null },
        )
    }

    /** Provides a group with two peers so the group-only setting is present. */
    private fun groupController(appState: WhiteNoiseAppState): ConversationController =
        ConversationController(
            appState = appState,
            initialGroup = UiOtherFixtures.groupRecord(GROUP_ID, "nostr-$GROUP_ID").copy(name = "Design team"),
            initialMemberSnapshot =
                GroupMemberSnapshot(
                    listOf(
                        AppGroupMemberRecordFfi("self-a", account = ACCOUNT_A, local = true),
                        AppGroupMemberRecordFfi("member-b", account = null, local = false),
                        AppGroupMemberRecordFfi("member-c", account = null, local = false),
                    ),
                ),
        )

    /** Drains main-thread callbacks until the asynchronous save publishes its result. */
    private fun awaitWrite(committed: () -> Boolean) {
        composeRule.waitUntil(WRITE_TIMEOUT_MS) {
            ShadowLooper.idleMainLooper()
            committed()
        }
    }

    /** Delegating [SharedPreferences] whose [SharedPreferences.Editor.commit] can fail on demand. */
    private class FailingCommitPreferences(
        private val delegate: SharedPreferences,
    ) : SharedPreferences by delegate {
        var failCommits: Boolean = false

        override fun edit(): SharedPreferences.Editor {
            val inner = delegate.edit()
            return object : SharedPreferences.Editor by inner {
                override fun commit(): Boolean = if (failCommits) false else inner.commit()
            }
        }
    }

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val GROUP_ID = "group-toggles"
        const val WRITE_TIMEOUT_MS = 5_000L
    }
}
