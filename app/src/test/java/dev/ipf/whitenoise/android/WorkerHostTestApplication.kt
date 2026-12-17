package dev.ipf.whitenoise.android

import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.cancel

/**
 * WorkManager resolves enqueued work through the host application, even when directly built workers
 * use a fixture. Starting platform services here can leave a real Zapstore fetch running in the
 * shared Robolectric sandbox. A later repository test would join it instead of using its fake relay.
 */
class WorkerHostTestApplication : MediaDecodeTestApplication() {
    private val state =
        lazy {
            WhiteNoiseAppState(
                context = this,
                draftStore = DraftStore.forContext(this),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = null,
            )
        }

    override val appState: WhiteNoiseAppState by state

    /** Preserve the production distinction between a cold host and one already used by a worker. */
    override fun initializedAppState(): WhiteNoiseAppState? = if (state.isInitialized()) appState else null

    /** Stop the fixture's asynchronous work without creating state for tests that never used it. */
    override fun onTerminate() {
        initializedAppState()?.let {
            it.notificationScope.cancel()
            it.mutationsScope.cancel()
            it.profileScope.cancel()
        }
        super.onTerminate()
    }
}
