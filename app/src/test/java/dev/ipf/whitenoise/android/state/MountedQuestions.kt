package dev.ipf.whitenoise.android.state

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.ipf.whitenoise.android.ui.AppQuestionHosts
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

/**
 * The app's own question dialogs for [state] on a real screen, so tests meet whatever they do by themselves. Compose's
 * default frame clock stops when Robolectric resets the main looper after a class's first test, so each screen has its
 * own, and draws only on [drawFrame].
 */
internal class MountedQuestions(
    private val state: WhiteNoiseAppState,
) : AutoCloseable {
    private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val frames = BroadcastFrameClock()
    private val scope = CoroutineScope(Job() + Dispatchers.Main + frames)
    private val recomposer = Recomposer(scope.coroutineContext)

    init {
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        val notices = TopNoticeHost(SnackbarHostState(), notice = { state.transientNotice })
        activity.get().setContent(recomposer) { WhiteNoiseTheme { AppQuestionHosts(state, notices) } }
    }

    /** Shows every state change that has been applied since the last frame. */
    fun drawFrame() = frames.sendFrame(System.nanoTime())

    /** Pumps Compose and the main looper until an open dialog exposes the button reading [label]. */
    suspend fun awaitButton(
        label: Int,
        timeoutMillis: Long = 5_000L,
    ): () -> Unit =
        withTimeout(timeoutMillis) {
            while (true) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(10L, TimeUnit.MILLISECONDS)
                drawFrame()
                button(label)?.let { return@withTimeout it }
                delay(10L)
            }
            error("unreachable")
        }

    /** The press action of the button reading [label] in an open dialog, or null while none shows it. */
    fun button(label: Int): (() -> Unit)? {
        val text = activity.get().getString(label)
        val node =
            WindowInspector
                .getGlobalWindowViews()
                .filter(View::isAttachedToWindow)
                .flatMap(::composeRoots)
                .flatMap { nodes(it.semanticsOwner.rootSemanticsNode) }
                .firstOrNull { node ->
                    val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty()
                    texts.any { it.text == text } && SemanticsActions.OnClick in node.config
                } ?: return null
        val press = checkNotNull(node.config[SemanticsActions.OnClick].action)
        return { press() }
    }

    /** Dispatches a Back press to the top attached dialog window, triggering its dismiss callback. */
    fun pressBack(): Boolean {
        val root = WindowInspector.getGlobalWindowViews().filter(View::isAttachedToWindow).lastOrNull() ?: return false
        val down = root.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        val up = root.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        return down || up
    }

    override fun close() {
        recomposer.cancel()
        scope.cancel()
        activity.pause().stop().destroy()
    }

    private fun composeRoots(view: View): List<RootForTest> =
        when (view) {
            is RootForTest -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { composeRoots(view.getChildAt(it)) }
            else -> emptyList()
        }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
}
