package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import kotlinx.coroutines.Dispatchers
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
