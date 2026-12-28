package dev.ipf.whitenoise.android

import android.app.Instrumentation
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import androidx.compose.ui.platform.AndroidUiDispatcher
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.internal.ClassTracker
import org.robolectric.internal.ShadowProvider
import org.robolectric.shadows.ShadowInstrumentation
import kotlin.coroutines.ContinuationInterceptor

/**
 * Runs the main-thread tasks, including state delivery, that Compose still has queued when a Robolectric test
 * ends.
 *
 * Compose's main-thread dispatcher posts one callback for them and another only after it runs. Robolectric drops
 * that callback between tests. A test ending right after a state write would stop these tasks for later tests in
 * the process. This class name sorts before Robolectric's provider, so [reset] runs before the main looper clears.
 * Next-frame callbacks stay queued.
 *
 * Registered in `META-INF/services/org.robolectric.internal.ShadowProvider`.
 */
class ComposeDispatchReset : ShadowProvider {
    /** Runs the queued tasks, unless this test process has not used Compose's main dispatcher. */
    override fun reset(classTracker: ClassTracker) {
        if (!classTracker.isClassLoaded(DISPATCHER)) return
        dispatcherUsed = true
        (dispatcherField("dispatchCallback") as Runnable).run()
    }

    /** Provides no shadows, so no packages either. */
    override fun getProvidedPackageNames(): Array<String> = emptyArray()

    /** This provider only resets state. */
    override fun getShadows(): Collection<Map.Entry<String, String>> = emptyList()

    internal companion object {
        private const val DISPATCHER = "androidx.compose.ui.platform.AndroidUiDispatcher"

        /** Whether an earlier test in this process used Compose's main dispatcher. */
        @Volatile
        var dispatcherUsed = false
            private set

        /** Reads the private [name] field of Compose's main dispatcher. */
        fun dispatcherField(name: String): Any? =
            AndroidUiDispatcher::class.java
                .getDeclaredField(name)
                .apply { isAccessible = true }
                .get(AndroidUiDispatcher.Main[ContinuationInterceptor])
    }
}

/**
 * Restores Compose's main-thread callback when Robolectric's reset before a test dropped it.
 *
 * That reset clears the main choreographer first and the main looper later. If a background thread left by an
 * earlier test dispatches to Compose in between, the choreographer keeps waiting for a message that is gone.
 * It then schedules no frames, so the next activity gets no layout and `ActivityScenario` fails to open it.
 *
 * Robolectric creates the instrumentation after that reset and before the application, so [onCreate] runs in time.
 * Registered in `robolectric.properties`.
 */
@Implements(Instrumentation::class)
class ComposeDispatchRestoreShadow : ShadowInstrumentation() {
    /** Lets the choreographer schedule frames again and posts the callback that the dispatcher still waits for. */
    @Implementation
    @Suppress("UnusedParameter") // Platform signature; the platform method is empty.
    fun onCreate(arguments: Bundle?) {
        if (!ComposeDispatchReset.dispatcherUsed) return
        val choreographer = (AndroidUiDispatcher.Main[ContinuationInterceptor] as AndroidUiDispatcher).choreographer
        synchronized(checkNotNull(ComposeDispatchReset.dispatcherField("lock"))) {
            Choreographer::class.java
                .getDeclaredField("mFrameScheduled")
                .apply { isAccessible = true }
                .setBoolean(choreographer, false)
            val callback = ComposeDispatchReset.dispatcherField("dispatchCallback")
            if (ComposeDispatchReset.dispatcherField("scheduledTrampolineDispatch") == true) {
                Handler.createAsync(Looper.getMainLooper()).post(callback as Runnable)
            }
            if (ComposeDispatchReset.dispatcherField("scheduledFrameDispatch") == true) {
                choreographer.postFrameCallback(callback as Choreographer.FrameCallback)
            }
        }
    }
}
