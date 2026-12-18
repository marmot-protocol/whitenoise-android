package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditRuntimeIntegrationContractTest {
    /** The readiness marker is emitted after startup and uses persisted upload consent. */
    @Test
    fun readinessMarkerFollowsSuccessfulRuntimeStart() {
        val source = appStateSource()
        val startBody =
            source
                .substringAfter("private suspend fun startMarmotWithNotificationListener")
                .substringBefore("private suspend fun resumeCompletedBootstrap")
        val started =
            startBody.indexOf("runtimeStartResult.await().getOrThrowAtStartupStage(BootstrapStage.RUNTIME_START)")
        val marker = startBody.indexOf("auditUploadConsent.readyForStartupMarker")
        assertTrue(started >= 0)
        assertTrue(marker > started)
    }

    private fun appStateSource(): String = mainSource("state/AppState.kt")
}
