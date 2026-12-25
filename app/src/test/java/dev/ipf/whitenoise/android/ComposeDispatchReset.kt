package dev.ipf.whitenoise.android

import androidx.compose.ui.platform.AndroidUiDispatcher
import org.robolectric.internal.ClassTracker
import org.robolectric.internal.ShadowProvider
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
        val dispatcher = AndroidUiDispatcher.Main[ContinuationInterceptor]
        val callback = AndroidUiDispatcher::class.java.getDeclaredField("dispatchCallback")
        callback.isAccessible = true
        (callback.get(dispatcher) as Runnable).run()
    }

    /** Provides no shadows, so no packages either. */
    override fun getProvidedPackageNames(): Array<String> = emptyArray()

    /** This provider only resets state. */
    override fun getShadows(): Collection<Map.Entry<String, String>> = emptyList()

    private companion object {
        const val DISPATCHER = "androidx.compose.ui.platform.AndroidUiDispatcher"
    }
}
