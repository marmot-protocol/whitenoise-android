package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.setTtsMediaMixEnabled
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_CHOICE_PAGE_TAG
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.navigation.settingsChain
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicInteger

/** Exercises the real Settings owner, route dispatch, lazy reveal and Back handlers. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h560dp-mdpi")
class SettingsSearchNavigationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val capabilityCalls = AtomicInteger()
    private val nativeAccessCalls = AtomicInteger()
    private val profileNameReads = AtomicInteger()

    /** Opening Help from the last lesson preserves the tour and its position on system Back. */
    @Test
    fun helpFromTheLearnTourReturnsToTheSameLesson() {
        mount(initialDetail = SettingsDetail.HelpSupport)
        composeRule.onNodeWithText(context.getString(R.string.learn_white_noise)).performClick()
        composeRule.onNodeWithTag(LEARN_TOPICS_BUTTON_TAG).performClick()
        val marmot = learnTopicRowTag(LearnScreen.BuiltOnMarmot)
        composeRule.onNodeWithTag(LEARN_TOPICS_LIST_TAG).performScrollToNode(hasTestTag(marmot))
        composeRule.onNodeWithTag(marmot).performClick()
        composeRule.onNodeWithText("Report a bug or find app details under Help.").performScrollTo().performClick()
        composeRule.onNodeWithTag("help.destinations").assertIsDisplayed()
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.onNodeWithTag(learnPageTag(LearnScreen.BuiltOnMarmot)).assertIsDisplayed()
        composeRule.onNodeWithText("12 of 12").assertIsDisplayed()
    }

    @Test fun resultRevealsBelowFoldControlWithoutOpeningItsDialogAndToolbarBackRestoresQuery() {
        val appState = mount()
        search("text size")
        val scale = appState.fontScale
        composeRule.onNodeWithTag("settings.search.result.Appearance.font_size").performClick()
        composeRule.onNodeWithText(context.getString(R.string.font_size)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.font_size_preview)).assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(scale, appState.fontScale) }
        composeRule.onNodeWithText(context.getString(R.string.font_size)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.font_size_preview)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.done)).performClick()
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag("settings.search.field").assertTextContains("text size")
        composeRule.onNodeWithTag("settings.search.result.Appearance.font_size").assertIsDisplayed()
    }

    /** Searching for the account's target language reveals Translation and opens its catalog in one tap. */
    @Test
    fun accountTargetLanguageSearchOpensTheCatalogFromTheCombinedRow() {
        mount(withAccount = true)
        search("target language")
        composeRule
            .onNodeWithTag("settings.search.result.ChatDefaults.translation.target")
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag("translation.language.search").assertDoesNotExist()
        composeRule.onNodeWithTag("settings.account.translation.enabled").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("translation.language.search").assertIsDisplayed()
        val back = hasContentDescription(context.getString(R.string.back))
        composeRule.onNode(back and hasAnyAncestor(hasTestTag(WHITE_NOISE_CHOICE_PAGE_TAG))).performClick()
        composeRule.onNodeWithTag("translation.language.search").assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.translation_privacy_warning)).assertIsDisplayed()
    }

    @Test fun eraseSearchRevealsTheDataAndStorageRowWithoutOpeningConfirmation() {
        mount(withAccount = true)
        search("erase all app data")
        composeRule.onNodeWithTag("settings.search.result.Data.erase_all_app_data").performClick()
        composeRule.onNodeWithText(context.getString(R.string.data_usage_title)).assertIsDisplayed()
        composeRule.onNodeWithTag(ERASE_ALL_APP_DATA_TAG).assertIsDisplayed()
        val explanation = context.getString(R.string.erase_all_app_data_sheet_intro)
        composeRule.onNodeWithText(explanation).assertDoesNotExist()
        composeRule.onNodeWithTag(ERASE_ALL_APP_DATA_TAG).performClick()
        composeRule.onNodeWithText(explanation).assertIsDisplayed()
    }

    /** Share sits beside Copy, so searching for either label lands on the same row. */
    @Test fun shareSetupPromptSearchRevealsTheCopyAndShareRow() {
        mount(withAccount = true)
        search(context.getString(R.string.ai_agents_share_setup_prompt))
        composeRule.onNodeWithTag("settings.search.result.AiAgents.setup_prompt").performClick()
        composeRule.onNodeWithTag("ai_agents.share_setup_prompt").assertIsDisplayed()
        composeRule.onNodeWithTag("ai_agents.copy_setup_prompt").assertIsDisplayed()
    }

    @Test fun settingsListKeepsMultipleItemRootsVerticallySeparated() {
        composeRule.setUiOtherContent {
            SettingsList {
                item {
                    Text("First item root")
                    Text("Second item root")
                }
            }
        }
        val first = composeRule.onNodeWithText("First item root").fetchSemanticsNode().boundsInRoot
        val second = composeRule.onNodeWithText("Second item root").fetchSemanticsNode().boundsInRoot
        assertTrue("Multiple roots must stack with their original gap", second.top > first.bottom)
    }

    @Test fun destinationOnlyCatalogTargetNeverRevealsUnkeyedItems() {
        var reveals = 0
        val target = settingsSearchCatalog().first { it.id == "home.Relays" }
        composeRule.setUiOtherContent {
            CompositionLocalProvider(
                LocalSettingsSearchTarget provides target,
                LocalSettingsSearchOnReveal provides { reveals++ },
            ) {
                SettingsList {
                    item { Text("First relay warning") }
                    item { Text("Second relay warning") }
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(64)
        composeRule.runOnIdle { assertEquals(0, reveals) }
    }

    @Test fun manyFolderRestoreAnchorIsRevealedOnceWithoutExecutingRestore() {
        var revealed = 0
        var restores = 0
        val target = settingsSearchCatalog().first { it.id == "ChatFolders.restore" }
        composeRule.setContent {
            var consumed by rememberSaveable { mutableStateOf(false) }
            WhiteNoiseTheme {
                CompositionLocalProvider(
                    LocalSettingsSearchTarget provides target,
                    LocalSettingsSearchRevealConsumed provides consumed,
                    LocalSettingsSearchOnReveal provides {
                        consumed = true
                        revealed++
                    },
                ) {
                    ChatFoldersContent(
                        state =
                            ChatFoldersState(
                                List(40) { index ->
                                    ChatFolderManageItem("folder-$index", "Folder $index", null, 0, false, false)
                                },
                                defaultsMissing = true,
                            ),
                        onBack = {},
                        onCreate = {},
                        onMove = { _, _ -> },
                        onEdit = {},
                        onDelete = {},
                        onRestoreDefaults = { restores++ },
                    )
                }
            }
        }
        val title = context.getString(R.string.folder_restore_defaults)
        composeRule.onNodeWithText(title).assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(1, revealed)
            assertEquals(0, restores)
        }
        composeRule.onNodeWithTag(CHAT_FOLDERS_CONTENT_TAG).performScrollToNode(hasText("Folder 0"))
        composeRule.onNodeWithTag(CHAT_FOLDERS_CONTENT_TAG).performScrollToNode(hasText(title))
        composeRule.runOnIdle {
            assertEquals(1, revealed)
            assertEquals(0, restores)
        }
    }

    @Test fun nestedAboutResultReturnsDirectlyToSearchWithoutOpeningExternalPolicy() {
        mount()
        search("privacy policy")
        composeRule.onNodeWithTag("settings.search.result.About.privacy").performClick()
        composeRule.onNodeWithTag("about.privacy_policy").assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag("settings.search.field").assertTextContains("privacy policy")
    }

    @Test fun systemBackAndSavedStateReturnToTheSameSearchVisit() {
        val restoration = StateRestorationTester(composeRule)
        mount(restoration)
        search("text size")
        composeRule.onNodeWithTag("settings.search.result.Appearance.font_size").performClick()
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.onNodeWithTag("settings.search.field").assertTextContains("text size")
    }

    @Test fun typingDeletionAndClearDoNotRediscoverPlatformCapabilities() {
        val appState = mount()
        composeRule.waitUntil(timeoutMillis = 5000) {
            appState.notificationDelivery.nativePushCapabilityCache.capability != null
        }
        composeRule.waitForIdle()
        val baseline = capabilityCalls.get()
        search("f")
        listOf("fo", "font", "font s", "font", "").forEach { query ->
            composeRule.onNodeWithTag("settings.search.field").performTextReplacement(query)
        }
        composeRule.runOnIdle { assertEquals(baseline, capabilityCalls.get()) }
        composeRule.onNodeWithText(context.getString(R.string.appearance)).assertIsDisplayed()
    }

    /** Settings home leaves device readiness to Privacy & Security and reuses the loaded profile during search. */
    @Test fun populatedAccountSearchKeepsNativeIdleAndReusesProfile() {
        mount(withAccount = true)
        composeRule.waitUntil(timeoutMillis = 5000) {
            profileNameReads.get() > 0 &&
                composeRule
                    .onAllNodesWithText(context.getString(R.string.profile_readiness_loading))
                    .fetchSemanticsNodes()
                    .isEmpty()
        }
        composeRule.waitForIdle()
        val profileBaseline = profileNameReads.get()
        assertEquals("Settings home stays idle before query edits", 0, nativeAccessCalls.get())
        search("f")
        listOf("font", "font size", "font", "").forEach { query ->
            composeRule.onNodeWithTag("settings.search.field").performTextReplacement(query)
        }
        composeRule.runOnIdle {
            assertEquals(0, nativeAccessCalls.get())
            assertEquals(profileBaseline, profileNameReads.get())
        }
    }

    @Test fun editingAScrolledQueryPublishesTheStrongestResultAtTheTop() {
        val appState = mount()
        val documents =
            prepareSettingsSearch(
                settingsSearchCatalog(),
                settingsSearchEligibilitySnapshot(appState, true),
                context::getString,
            )
        val before = searchSettings(documents, "e")
        val after = searchSettings(documents, "a")
        assertTrue(before.size > 6 && after.size > 6)
        search("e")
        val expected =
            composeRule
                .onNodeWithTag("settings.search.result.${before.first().entry.id}")
                .fetchSemanticsNode()
                .boundsInRoot.top
        composeRule.onNodeWithTag("settings.search.results").performScrollToIndex(5)
        composeRule.onNodeWithTag("settings.search.field").performTextReplacement("a")
        val first = composeRule.onNodeWithTag("settings.search.result.${after.first().entry.id}")
        first.assertIsDisplayed()
        assertEquals(expected, first.fetchSemanticsNode().boundsInRoot.top, 1f)
    }

    @Test fun cachedHeaderStillReflectsProfileRevisionChangesDuringSearch() {
        val appState = mount(withAccount = true)
        composeRule.waitUntil(timeoutMillis = 5000) {
            composeRule.onAllNodesWithText("Settings account").fetchSemanticsNodes().isNotEmpty()
        }
        search("font")
        composeRule.runOnIdle {
            appState.applyAccountSwitchProfileSeed(
                AccountSwitchProfileSeed("a".repeat(64), null, "Updated settings account", null),
            )
        }
        composeRule.onNodeWithTag("settings.search.field").performTextReplacement("")
        composeRule.onNodeWithText("Updated settings account").assertIsDisplayed()
    }

    @Test fun productionRootSuppressionDisablesFilteringWithSystemAnimationsEnabled() {
        val resolver = context.contentResolver
        val previous = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        try {
            mount(suppressMotion = true)
            search("app font")
            val expectedTop =
                composeRule
                    .onNodeWithTag("settings.search.result.Appearance.font_family")
                    .fetchSemanticsNode()
                    .boundsInRoot.top
            val edit =
                composeRule
                    .onNodeWithTag("settings.search.field")
                    .fetchSemanticsNode()
                    .config[SemanticsActions.SetText]
                    .action!!
            composeRule.mainClock.autoAdvance = false
            composeRule.runOnIdle { edit(AnnotatedString("font size")) }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.mainClock.advanceTimeByFrame() // Commit lazy measure, without waiting for placement duration.
            composeRule.onNodeWithTag("settings.search.field").assertTextContains("font size")
            composeRule.onNodeWithTag("settings.search.result.Appearance.font_family").assertDoesNotExist()
            val currentTop =
                composeRule
                    .onNodeWithTag("settings.search.result.Appearance.font_size")
                    .fetchSemanticsNode()
                    .boundsInRoot.top
            assertEquals(expectedTop, currentTop, 1f)
        } finally {
            Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, previous)
        }
    }

    @Test fun removedResultActionCannotActivateAfterAQueryEditBeforeRecomposition() {
        mount()
        search("app font")
        val oldAction =
            composeRule
                .onNodeWithTag("settings.search.result.Appearance.font_family")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        val edit =
            composeRule
                .onNodeWithTag("settings.search.field")
                .fetchSemanticsNode()
                .config[SemanticsActions.SetText]
                .action!!
        composeRule.runOnIdle {
            edit(AnnotatedString("font size"))
            oldAction()
        }
        composeRule.onNodeWithTag("settings.search.field").assertTextContains("font size")
        composeRule.onNodeWithTag("settings.search.result.Appearance.font_family").assertDoesNotExist()
    }

    @Test fun staleResultActionRevalidatesDeveloperModeBeforeNavigation() {
        val appState = mount()
        composeRule.runOnIdle { appState.updateDeveloperMode(true) }
        search("streaming debug")
        val staleAction =
            composeRule
                .onNodeWithTag("settings.search.result.Developer.streaming_debug")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.runOnIdle {
            appState.updateDeveloperMode(false)
            staleAction()
        }
        composeRule.onNodeWithTag("settings.search.field").assertTextContains("streaming debug")
        composeRule.onNodeWithTag("settings.search.result.Developer.streaming_debug").assertDoesNotExist()
    }

    @Test fun updaterSearchFollowsActualDistributionPolicy() {
        mount()
        search("App updates")
        val control = composeRule.onNodeWithTag("settings.search.result.Home.update_controls")
        if (BuildConfig.SELF_UPDATE_ENABLED) control.assertIsDisplayed() else control.assertDoesNotExist()
        composeRule.onNodeWithTag("settings.search.result.Home.update_available").assertDoesNotExist()
    }

    /** Replays a result click before recomposition can remove the retired search UI. */
    @Test fun runtimeChangeRejectsTheOldResultAndLockRetiresSearchSession() {
        val appState = mount()
        search("font size")
        val staleAction =
            composeRule
                .onNodeWithTag("settings.search.result.Appearance.font_size")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.runOnIdle {
            val field = appState.javaClass.getDeclaredField("runtimeGeneration\$delegate").apply { isAccessible = true }
            (field.get(appState) as MutableIntState).intValue++
            staleAction()
        }
        composeRule.onNodeWithTag(SETTINGS_HOME_CONTENT_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag("settings.search.field").assertDoesNotExist()
        search("font")
        composeRule.runOnIdle { appState.setAppLockScreenVisibleForTest(true) }
        composeRule.runOnIdle { appState.setAppLockScreenVisibleForTest(false) }
        composeRule.onNodeWithTag("settings.search.field").assertDoesNotExist()
    }

    @Test fun eligibilityChangeAfterArrivalKeepsDetailAndToolbarBackContext() {
        val appState = mount()
        composeRule.runOnIdle { appState.setTtsMediaMixEnabled(true) }
        search("speech-over-media volume")
        composeRule.onNodeWithTag("settings.search.result.TextToSpeech.mix_volume").performClick()
        composeRule.onNodeWithText(context.getString(R.string.tts_media_mix_volume_title)).assertIsDisplayed()
        composeRule.runOnIdle { appState.setTtsMediaMixEnabled(false) }
        composeRule.onNodeWithTag("speech.playback.group").assertIsDisplayed()
        composeRule.onNodeWithTag(SETTINGS_HOME_CONTENT_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag("settings.search.field").assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.tts_media_mix_volume_title)).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag("settings.search.field").assertTextContains("speech-over-media volume")
        composeRule.onNodeWithTag("settings.search.result.TextToSpeech.mix_volume").assertDoesNotExist()
    }

    @Test fun nestedEligibilityChangePreservesParentThenSystemBackToSearch() {
        val appState = mount(withAccount = true)
        composeRule.runOnIdle { appState.updateThemeMode(AppThemeMode.Dark) }
        search("action color")
        composeRule.onNodeWithTag("settings.search.result.Appearance.action_color").performClick()
        composeRule.onNodeWithText(context.getString(R.string.action_color)).performClick()
        composeRule.onNodeWithTag("action_color.save").assertIsDisplayed()
        composeRule.runOnIdle { appState.updateThemeMode(AppThemeMode.Amoled) }
        composeRule.onNodeWithText(context.getString(R.string.appearance_outline_colors_fixed)).assertIsDisplayed()
        composeRule.onNodeWithTag("settings.search.field").assertDoesNotExist()
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.onNodeWithTag("appearance.theme.group").assertIsDisplayed()
        composeRule.onNodeWithTag("settings.search.field").assertDoesNotExist()
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.onNodeWithTag("settings.search.field").assertTextContains("action color")
    }

    @Test fun explicitSearchReopenRetiresHomeControlRevealAndRestoresQuery() {
        mount(withAccount = true)
        search(context.getString(R.string.add_profile))
        composeRule.onNodeWithTag("settings.search.result.Home.add_profile").performClick()
        composeRule.onNodeWithTag("settings.add_profile").assertIsDisplayed()
        composeRule.onNodeWithTag("settings.search.field").assertDoesNotExist()
        composeRule.onNodeWithTag("settings.search.open").performClick()
        composeRule.onNodeWithTag("settings.search.field").assertTextContains(context.getString(R.string.add_profile))
        composeRule.onNodeWithTag("settings.search.result.Home.add_profile").assertIsDisplayed()
    }

    /** Developer opened from a searched About returns to About, its opener, and About then returns to the search. */
    @Test fun nonOriginDetailBackRetiresOriginAndReturnsToActiveSearch() {
        val appState = mount()
        composeRule.runOnIdle { appState.updateDeveloperMode(true) }
        search("about")
        composeRule.onNodeWithTag("settings.search.result.Help.about").performClick()
        composeRule.onNodeWithTag("about.developer").performScrollTo()
        composeRule.onNodeWithTag("about.developer").performClick()
        composeRule.onNodeWithTag("settings.search.field").assertDoesNotExist()
        // Developer returns to About, the page that opened it (#4095); one more back leaves About for the search.
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag("about.developer").assertExists()
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag("settings.search.field").assertTextContains("about")
    }

    private fun search(query: String) {
        composeRule.onNodeWithTag("settings.search.open").performClick()
        composeRule.onNodeWithTag("settings.search.field").performTextReplacement(query)
    }

    @Suppress("LongMethod") // One production Settings owner fixture, including cold-account adapters.
    private fun mount(
        restoration: StateRestorationTester? = null,
        suppressMotion: Boolean = true,
        withAccount: Boolean = false,
        initialDetail: SettingsDetail? = null,
    ): WhiteNoiseAppState {
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts =
                    if (withAccount) {
                        listOf(UiOtherFixtures.account("settings-search-account", "a".repeat(64)))
                    } else {
                        emptyList()
                    },
                activeAccountRef = if (withAccount) "settings-search-account" else "no-such-account",
                marmotAccessObserver = { nativeAccessCalls.incrementAndGet() },
                marmotIoDispatcher = Dispatchers.Unconfined,
                profileReader = { null },
                profileDisplayNameReader = {
                    profileNameReads.incrementAndGet()
                    "Settings account"
                },
                profileRefreshRequest = {},
                nativePushCapabilityResolver = {
                    capabilityCalls.incrementAndGet()
                    NativePushCapability.Available
                },
            )
        val content: @androidx.compose.runtime.Composable () -> Unit = {
            WhiteNoiseTheme {
                var stack by rememberSaveable(stateSaver = SettingsTestStackSaver) {
                    mutableStateOf(settingsChain(initialDetail))
                }
                var viewport by rememberSaveable(
                    stateSaver = SettingsHomeViewport.Saver,
                ) { mutableStateOf(SettingsHomeViewport.Top) }
                SettingsScreen(
                    appState,
                    {},
                    {},
                    {},
                    stack,
                    { stack = it },
                    viewport,
                    { viewport = it },
                    suppressMotion = suppressMotion,
                )
            }
        }
        if (restoration == null) composeRule.setContent(content) else restoration.setContent(content)
        return appState
    }
}
