package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.state.FakeStorageAccess
import dev.ipf.whitenoise.android.state.ManageStorageController
import dev.ipf.whitenoise.android.state.StorageAction
import dev.ipf.whitenoise.android.state.StorageMigration
import dev.ipf.whitenoise.android.state.StorageOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val MOVE_POLL = 15_001L
private const val COMPACTION_POLL = 2_001L
private const val TEN_MINUTES = 600_000L

/** Manage storage reads usage repeatedly only while its page is on screen. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ManageStorageHiddenPageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val page = PageLifecycle()
    private val storage = TestScope()
    private val access = FakeStorageAccess()
    private val controller = ManageStorageController(access, storage)

    /** Stops the controller's remaining work. */
    @After
    fun closeController() = controller.close()

    /** A page hidden during a move reads nothing, reads once when shown again, then keeps its usual pace. */
    @Test
    fun hiddenPageStopsReadingDuringAMove() {
        open(StorageMigration.Moving)
        advance(MOVE_POLL)
        assertEquals("a visible page polls", 2, access.usageReads)

        moveTo(Lifecycle.State.CREATED)
        advance(TEN_MINUTES)
        assertEquals("a hidden page does not poll", 2, access.usageReads)

        moveTo(Lifecycle.State.STARTED)
        assertEquals("showing the page reads at once", 3, access.usageReads)
        advance(MOVE_POLL)
        assertEquals("polling continues", 4, access.usageReads)
    }

    /** Returning before the next read was due still reads once at once, not twice. */
    @Test
    fun shortAbsenceReadsOnceOnReturn() {
        open(StorageMigration.Compacting)
        moveTo(Lifecycle.State.CREATED)
        moveTo(Lifecycle.State.STARTED)
        assertEquals(2, access.usageReads)
        advance(COMPACTION_POLL)
        assertEquals(3, access.usageReads)
    }

    /** Without a move, hiding and showing the page adds no read. */
    @Test
    fun returningWithoutAMoveReadsNothing() {
        open(null)
        moveTo(Lifecycle.State.CREATED)
        moveTo(Lifecycle.State.STARTED)
        advance(TEN_MINUTES)
        assertEquals(1, access.usageReads)
    }

    /** A removal started just before hiding finishes and measures its result, but starts no polling. */
    @Test
    fun removalFinishesWhileHidden() {
        access.removed = 3
        open(StorageMigration.Moving)
        controller.perform(StorageAction.RemoveOlder(1_000, null))
        moveTo(Lifecycle.State.CREATED)
        assertEquals(StorageOutcome.Removed(3, 0), controller.state.value.outcome)
        advance(TEN_MINUTES)
        assertEquals("only the removal's own measurement", 2, access.usageReads)
    }

    /** Shows the page while [migration] is the storage state and runs its first load. */
    private fun open(migration: StorageMigration?) {
        access.usage = access.usage.copy(migration = migration)
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides page) { StorageVisibilityEffect(controller) }
        }
        composeRule.waitForIdle()
        controller.refresh()
        storage.runCurrent()
        assertEquals("opening reads once", 1, access.usageReads)
    }

    /** Hides or shows the page and runs what is due. */
    private fun moveTo(state: Lifecycle.State) {
        composeRule.runOnIdle { page.registry.currentState = state }
        composeRule.waitForIdle()
        storage.runCurrent()
    }

    /** Lets [millis] pass for the controller. */
    private fun advance(millis: Long) {
        storage.advanceTimeBy(millis)
        storage.runCurrent()
    }

    /** A page lifecycle the test moves between shown and hidden. */
    private class PageLifecycle : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.STARTED }
        override val lifecycle: Lifecycle get() = registry
    }
}
