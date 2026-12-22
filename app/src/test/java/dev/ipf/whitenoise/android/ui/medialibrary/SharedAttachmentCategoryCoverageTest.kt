package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.SHARED_ATTACHMENT_CATEGORIES
import dev.ipf.whitenoise.android.state.SharedAttachmentCategoryProbe
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.group.detailsGroup
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises the category probe's native calls and its ownership in the real Chat Details effect. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SharedAttachmentCategoryCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    /** A stable refresh uses one version read even when the initial scan needed five pages. */
    @Test
    fun unchangedHistorySkipsPagesAndMutationsRefreshCategories() =
        runBlocking {
            val source = GroupAttachmentFixture((1..500).map { historyEntry(it) }, size = 100)
            SharedAttachmentCategoryProbe(appState(source), ACCOUNT, GROUP).use { probe ->
                val photos = setOf(AttachmentCategoryFfi.IMAGE)
                assertEquals(photos, probe.refresh())
                assertEquals(5, source.calls)
                assertEquals(2, source.versionCalls)
                repeat(3) { assertEquals(photos, probe.refresh()) }
                assertEquals(5, source.calls)
                assertEquals(5, source.versionCalls)

                source.rows = listOf(historyEntry(501, category = AttachmentCategoryFfi.FILE)) + source.rows
                source.additions++
                assertEquals(photos + AttachmentCategoryFfi.FILE, probe.refresh())
                assertEquals(11, source.calls)

                source.rows = emptyList()
                source.removals++
                assertEquals(emptySet<AttachmentCategoryFfi>(), probe.refresh())
                assertEquals(emptySet<AttachmentCategoryFfi>(), probe.refresh())
                assertEquals(12, source.calls)
            }
            assertAllHandlesClosed(source)
        }

    /** A change during the terminal version check forces a fresh read from the head. */
    @Test
    fun earlyExitIsCachedOnlyAfterFinalVersionCheck() =
        runBlocking {
            val entries =
                SHARED_ATTACHMENT_CATEGORIES.mapIndexed { index, category ->
                    historyEntry(index, category = category)
                }
            val source = GroupAttachmentFixture(entries + historyEntry(4), size = 4)
            source.beforeVersion = {
                if (source.versionCalls == 2) {
                    source.rows = listOf(historyEntry(4))
                    source.removals++
                }
            }
            SharedAttachmentCategoryProbe(appState(source), ACCOUNT, GROUP).use { probe ->
                assertEquals(setOf(AttachmentCategoryFfi.IMAGE), probe.refresh())
                assertEquals(2, source.calls)
                assertEquals(4, source.versionCalls)
                assertEquals(setOf(AttachmentCategoryFfi.IMAGE), probe.refresh())
                assertEquals(2, source.calls)
                assertEquals(5, source.versionCalls)
            }
            assertAllHandlesClosed(source)
        }

    /** Rapid lifecycle events take effect even if Compose never renders a stopped frame. */
    @Test
    fun rapidStopAndStartClosesThePreviousBaselineAndScansAgain() {
        val source = GroupAttachmentFixture(listOf(historyEntry(1)))
        val state = appState(source)
        val controller = ConversationController(state, detailsGroup(groupId = GROUP), startOnConstruction = false)
        val owner = CategoryLifecycleOwner()
        var mounted by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (mounted) Text(rememberSharedAttachmentCategories(controller, state).toString())
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("[IMAGE]").fetchSemanticsNodes().isNotEmpty() }
        val originalBaseline = source.versions.first()
        assertEquals(0, originalBaseline.closes)
        compose.runOnIdle {
            owner.moveTo(Lifecycle.State.CREATED)
            owner.moveTo(Lifecycle.State.STARTED)
        }
        compose.waitUntil(5_000) { originalBaseline.closes == 1 && source.calls >= 2 }
        compose.runOnIdle { mounted = false }
        compose.waitUntil(5_000) { source.versions.all { it.closes == 1 } }
        assertAllHandlesClosed(source)
        assertTrue(source.calls >= 2)
    }

    /** Two load-more requests survive a stopped lifecycle with a fresh pager and the same grid anchor. */
    @Test
    fun resumedGridRestoresThreePagesAndItsScrollAnchor() {
        val source = GroupAttachmentFixture((400 downTo 1).map { historyEntry(it) }, size = 100)
        val state = appState(source)
        val controller = ConversationController(state, detailsGroup(groupId = GROUP), startOnConstruction = false)
        val owner = CategoryLifecycleOwner()
        var currentPager: GroupAttachmentPager? = null
        lateinit var grid: LazyGridState
        compose.setUiOtherContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val pager = rememberGroupAttachmentPager(controller, state)
                val gridState = rememberLazyGridState()
                val scope = rememberCoroutineScope()
                SideEffect {
                    currentPager = pager
                    grid = gridState
                }
                if (pager != null) {
                    val loaded = pager.state
                    Column {
                        Box(Modifier.weight(1f)) {
                            if (!loaded.loading) {
                                val tiles = attachmentLibraryTiles(loaded.entries, ACCOUNT)
                                MediaTileGrid(tiles.visualSections, gridState, "No media") { Text(it.messageIdHex) }
                            }
                        }
                        AttachmentLibraryFooter(loaded) { scope.launch { pager.loadMore() } }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { currentPager?.state?.entries?.size == 100 }
        for (extent in listOf(200, 300)) {
            compose.onNodeWithTag("shared.history.more").performClick()
            compose.waitUntil(5_000) { currentPager?.state?.entries?.size == extent }
        }
        compose.runOnIdle { grid.requestScrollToItem(175, 8) }
        val anchor = compose.runOnIdle { grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset }
        assertTrue(anchor.first > 100)
        val oldPager = compose.runOnIdle { checkNotNull(currentPager) }

        compose.runOnIdle { owner.moveTo(Lifecycle.State.CREATED) }
        compose.waitUntil(5_000) { currentPager == null }
        assertTrue(oldPager.state.entries.isEmpty())
        assertAllHandlesClosed(source)
        // A deletion before the next start must be read from history, never from a saved row list.
        val deleted = source.rows[250]
        compose.runOnIdle {
            source.rows = source.rows - deleted
            source.removals++
            owner.moveTo(Lifecycle.State.STARTED)
        }
        compose.waitUntil(5_000) { currentPager?.state?.entries?.size == 300 }
        compose.runOnIdle {
            assertEquals(source.rows.take(300), checkNotNull(currentPager).state.entries)
            assertEquals(anchor, grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset)
        }

        val restoredPager = compose.runOnIdle { checkNotNull(currentPager) }
        compose.runOnIdle { stopAndRestart(owner, restoredPager, source) }
        compose.waitUntil(5_000) { currentPager !== restoredPager && currentPager?.state?.entries?.size == 300 }
        compose.runOnIdle { assertEquals(anchor, grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset) }
    }

    /** Requires the stop event to release the pager before Compose gets a stopped frame. */
    private fun stopAndRestart(
        owner: CategoryLifecycleOwner,
        pager: GroupAttachmentPager,
        source: GroupAttachmentFixture,
    ) {
        owner.moveTo(Lifecycle.State.CREATED)
        assertTrue(pager.state.entries.isEmpty())
        assertAllHandlesClosed(source)
        owner.moveTo(Lifecycle.State.STARTED)
    }

    /** Drives the production history reader with deterministic native results. */
    private fun appState(source: GroupAttachmentFixture): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { ACCOUNT },
            accounts = listOf(UiOtherFixtures.account(ACCOUNT, ACCOUNT)),
            activeAccountRef = ACCOUNT,
            profileReader = { null },
            initialMarmotRuntime = source.runtime(),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )

    private class CategoryLifecycleOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.STARTED }

        /** Dispatches lifecycle events immediately on the Compose test thread. */
        fun moveTo(state: Lifecycle.State) {
            lifecycle.currentState = state
        }
    }

    private companion object {
        const val ACCOUNT = "category-account"
        const val GROUP = "category-group"
    }
}
