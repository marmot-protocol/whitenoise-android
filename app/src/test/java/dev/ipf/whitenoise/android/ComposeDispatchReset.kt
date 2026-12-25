package dev.ipf.whitenoise.android

import androidx.compose.ui.platform.AndroidUiDispatcher
import org.robolectric.internal.ClassTracker
import org.robolectric.internal.ShadowProvider
import kotlin.coroutines.ContinuationInterceptor

/**
 * Runs the main-thread work Compose still has queued when a Robolectric test ends.
 *
 * Compose posts one main-thread callback for all queued work, including telling observers that state changed, and
 * posts no other until that one has run. Robolectric's reset between tests drops the callback, so a test that ends
 * right after a state write would stop these deliveries for every later test in the process. Robolectric calls
 * [reset] after each test, before it clears the main looper, because this class name sorts before its own provider.
 *
 * Registered in `META-INF/services/org.robolectric.internal.ShadowProvider`.
 */
class ComposeDispatchReset : ShadowProvider {
    /** Runs the queued work, unless this test process has not used Compose's main dispatcher. */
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
