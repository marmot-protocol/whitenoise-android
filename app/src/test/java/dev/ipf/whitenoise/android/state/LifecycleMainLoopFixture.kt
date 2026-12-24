package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlin.coroutines.ContinuationInterceptor

/** Runs lifecycle tests on a real Main loop and joins every app state they built before Main is reset. */
internal abstract class LifecycleMainLoopFixture {
    private val createdAppStates = mutableListOf<WhiteNoiseAppState>()

    /** Records the state so [runWithMainLoop] joins its scopes, and returns it. */
    protected fun WhiteNoiseAppState.joinedByMainLoop(): WhiteNoiseAppState = also { createdAppStates += it }

    /**
     * Runs a removal test with Main dispatched on its own blocking loop. Voice draft file work resumes on Main, which
     * the paused Robolectric looper would not run while the test thread blocks.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    protected fun runWithMainLoop(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            Dispatchers.setMain(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
            try {
                block()
            } finally {
                joinScopesAndResetMain(*createdAppStates.toTypedArray())
            }
        }
}
