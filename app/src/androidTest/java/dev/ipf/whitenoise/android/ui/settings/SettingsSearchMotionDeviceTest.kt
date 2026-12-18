@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.os.SystemClock
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.updates.AppUpdateInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Live Settings search with an offscreen action and no backing account or editable folders. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class SettingsSearchMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Broaden and refine the same query before following a search hit to the end of a long list. */
    @Test
    fun refineRanksRevealOffscreenFolderAndReturn() {
        // The queries are English terms and the search documents use the app locale.
        val locale =
            InstrumentationRegistry
                .getInstrumentation()
                .targetContext.resources.configuration
                .locales[0]
        assumeTrue("Settings search recording uses English terms", locale.language == "en")
        val revealed = CountDownLatch(1)
        val scene = SettingsRecording(scenario, amoled = false) { FolderSearch { revealed.countDown() } }
        val field = By.clazz("android.widget.EditText")
        val font = By.res("settings.search.result.Appearance.font_family")
        val restore = By.res("settings.search.result.ChatFolders.restore")
        val action = By.textContains(scene.string(R.string.folder_restore_defaults))
        scene.hold(By.res("settings.search.field"))
        scenario.scenario.traceMotionFrames("folder_search") { mark ->
            mark("font")
            scene.find(field).text = "font"
            scene.hold(font)
            val first = scene.find(By.res("settings.search.result.Appearance.font_size")).visibleBounds.top
            val top = scene.find(font).visibleBounds.top
            mark("broaden")
            scene.find(field).text = "fo"
            val folders = By.res("settings.search.result.home.ChatFolders")
            scene.hold(folders)
            assertEquals(first, scene.find(folders).visibleBounds.top)
            assertTrue(scene.find(font).visibleBounds.top > top)
            mark("refine")
            scene.find(field).text = "font"
            scene.hold(font)
            assertEquals(top, scene.find(font).visibleBounds.top)
            mark("restore")
            scene.find(field).text = "restore"
            scene.hold(restore)
            mark("open")
            scene.tap(restore)
            assertTrue(revealed.await(5, TimeUnit.SECONDS))
            mark("reveal")
            scene.absent(restore)
            scene.hold(action)
            scene.absent(By.text("Folder 0"))
            SystemClock.sleep(2_400)
            scene.find(action)
            mark("back")
            scene.tap(By.res(WHITE_NOISE_TOP_BAR_BACK_TAG))
            scene.hold(restore)
        }
    }
}

@Composable
private fun FolderSearch(onReveal: () -> Unit) {
    var target by remember { mutableStateOf<SettingsSearchEntry?>(null) }
    var consumed by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val context = LocalContext.current
    val documents =
        remember(context) {
            val ids = setOf("home.ChatFolders", "Appearance.font_size", "Appearance.font_family", "ChatFolders.restore")
            prepareSettingsSearch(
                settingsSearchCatalog().filter { it.id in ids },
                SettingsSearchEligibility(hasAccount = true, developer = false, amoled = false, pushAvailable = false),
                context::getString,
            )
        }
    SettingsRouteMotion(target, depth = if (target == null) 0 else 1, ownerKey = Unit, cardMorph = true) { shown ->
        if (shown == null) {
            SettingsHomeContent(
                state = settingsHomeState(hasActiveAccount = true, selfUpdateEnabled = false),
                account = null,
                profileCount = 0,
                appUpdateInfo = AppUpdateInfo("2026.9.11", null, null, null, null),
                versionName = "2026.9.11",
                onBack = {},
                onOpenShareConnect = {},
                onAddProfile = {},
                onSwitchProfile = {},
                onOpenDetail = {},
                onAppUpdateAction = {},
                searchOpen = true,
                searchQuery = query,
                onSearchQueryChange = {
                    query = it
                    list.requestScrollToItem(0)
                },
                searchResults = rememberSettingsSearchResults(true, documents, query),
                searchResultList = list,
                onSearchSelection = {
                    check(it.id == "ChatFolders.restore")
                    consumed = false
                    target = it
                },
            )
        } else {
            CompositionLocalProvider(
                LocalSettingsSearchTarget provides shown,
                LocalSettingsSearchRevealConsumed provides consumed,
                LocalSettingsSearchOnReveal provides {
                    consumed = true
                    onReveal()
                },
            ) {
                FolderDestination { target = null }
            }
        }
    }
}

@Composable
private fun FolderDestination(onBack: () -> Unit) {
    val folders = remember { List(40) { ChatFolderManageItem("folder-$it", "Folder $it", null, 0, false, false) } }
    ChatFoldersContent(
        state = ChatFoldersState(folders, defaultsMissing = true),
        onBack = onBack,
        onCreate = {},
        onMove = { _, _ -> },
        onEdit = {},
        onDelete = {},
        onRestoreDefaults = { error("Search must only reveal the action") },
    )
}
