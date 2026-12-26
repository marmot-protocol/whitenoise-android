package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ForwardTestMessageWindow
import dev.ipf.whitenoise.android.state.cleanupForwardProbeTempDirs
import dev.ipf.whitenoise.android.state.createForwardLocalProbeController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** The task above an open subagent thread leaves only when a read finds it gone, not when a read fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SubagentThreadHeaderReadTest {
    @get:Rule val compose = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()
    private val settledReads = AtomicInteger()
    private var page by mutableStateOf(TimelinePageFfi(emptyList(), hasMoreBefore = false, hasMoreAfter = false))
    private var taskId by mutableStateOf<String?>(null)
    private val shown = CopyOnWriteArrayList<AgentItem?>()

    /** What the next read of the task's row does. */
    @Volatile private var read: () -> TimelineMessageRecordFfi? = { null }

    /** What happens to each window the next read opens. */
    @Volatile private var onWindow: (ForwardTestMessageWindow) -> Unit = {}

    /** Stops the controller scopes. */
    @After fun release() {
        controllers.forEach { it.onCleared() }
        cleanupForwardProbeTempDirs()
    }

    /** A read that fails after a new row arrived keeps the task and its Stop; the next good read updates it. */
    @Test fun aFailedRereadKeepsTheTask() {
        val task = openThread()

        read = { throw MarmotKitException.AccountWorkerResponseTimedOut() }
        pageChanges()
        assertEquals(task.messageIdHex, shown.last()?.rowId)
        assertEquals("the task must never have left", 0, shown.dropWhile { it == null }.count { it == null })

        read = { task.copy(agentItem = task.agentItem?.copy(state = AgentItemStateFfi.DONE)) }
        pageChanges()
        await { shown.last()?.state?.isOpen == false }
    }

    /** A window that opens without a snapshot is a failed read, so the task and its Stop stay. */
    @Test fun aMissingSnapshotKeepsTheTask() = keepsTheTaskWhen { it.scriptedSnapshot = null }

    /** A window that opens but is not ready to be read is a failed read too. */
    @Test
    fun anUnreadySnapshotKeepsTheTask() {
        keepsTheTaskWhen { it.snapshotFailure = MarmotKitException.ConversationWindowNotReady() }
    }

    /** Rereads an open thread through a window changed by [breakWindow] and expects the header to stay. */
    private fun keepsTheTaskWhen(breakWindow: (ForwardTestMessageWindow) -> Unit) {
        val task = openThread()
        val opened = AtomicInteger()

        onWindow = {
            opened.incrementAndGet()
            breakWindow(it)
        }
        pageChanges()

        assertEquals("the reread must open its window", 1, opened.get())
        assertEquals(task.messageIdHex, shown.last()?.rowId)
        assertEquals("the task must never have left", 0, shown.dropWhile { it == null }.count { it == null })
    }

    /** A task deleted since the last read leaves. */
    @Test fun aDeletedTaskLeaves() {
        val task = openThread()

        read = { task.copy(deleted = true) }
        pageChanges()

        await { shown.last() == null }
    }

    /** A task MDK no longer retains (for example after expiring) leaves. */
    @Test fun anExpiredTaskLeaves() {
        openThread()

        read = { null }
        pageChanges()

        await { shown.last() == null }
    }

    /** Another thread never starts with the previous thread's task, even while its own read fails. */
    @Test fun anotherThreadStartsWithoutThePreviousTask() {
        openThread()

        read = { throw MarmotKitException.AccountWorkerResponseTimedOut() }
        val before = settledReads.get()
        compose.runOnIdle { taskId = "ef".repeat(32) }
        await { settledReads.get() > before }
        compose.waitForIdle()

        assertNull(shown.last())
    }

    /** Opens the thread of a running subagent task and waits until its header shows it. */
    private fun openThread(): TimelineMessageRecordFfi {
        val controller =
            createForwardLocalProbeController(
                controllers = controllers,
                onOpenMessageWindow = { read() },
                onWindowAllocated = { onWindow(it) },
            ) { emptyList() }
        val task = subagentTask(controller.group.groupIdHex)
        read = { task }
        taskId = task.messageIdHex
        compose.setContent {
            val current =
                rememberSubagentThreadTask(controller, page, taskId) {
                    settledReads.incrementAndGet()
                }
            SideEffect { shown += current }
        }
        await { shown.lastOrNull()?.rowId == task.messageIdHex }
        return task
    }

    /** Delivers a changed activity page, as a new row does, and waits for the read it causes to settle. */
    private fun pageChanges() {
        val before = settledReads.get()
        compose.runOnIdle { page = page.copy(hasMoreBefore = !page.hasMoreBefore) }
        await { settledReads.get() > before }
        compose.waitForIdle()
    }

    /** Runs main-thread work until [condition] holds. */
    private fun await(condition: () -> Boolean) =
        compose.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            ShadowLooper.idleMainLooper()
            condition()
        }

    /** A recorded agent row turned into a running subagent task of [group]. */
    private fun subagentTask(group: String): TimelineMessageRecordFfi {
        val row =
            AgentRecordingFixtures
                .load("codex_approval_allowed", events = 6)
                .mapNotNull { it.projected }
                .single { it.agentItem?.itemType == "approval" }
        val item =
            requireNotNull(row.agentItem).copy(
                itemType = "task",
                state = AgentItemStateFfi.RUNNING,
                fieldsJson = """{"type":"task","body":{"kind":"subagent"}}""",
            )
        return row.copy(groupIdHex = group, agentItem = item)
    }

    private companion object {
        const val WAIT_MS = 15_000L
    }
}
