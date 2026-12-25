package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditRuntimeIntegrationContractTest {
    /** The readiness marker is emitted after startup and uses persisted upload consent. */
    @Test
    fun readinessMarkerFollowsSuccessfulRuntimeStart() {
        val startBody =
            mainSource("state/NativeStart.kt")
                .substringAfter("internal suspend fun WhiteNoiseAppState.completeNativeStart")
                .substringBefore("internal suspend fun WhiteNoiseAppState.stopNotificationListenerAfterNativeStart")
        val started =
            startBody.indexOf("nativeStart.result().getOrThrowAtStartupStage(BootstrapStage.RUNTIME_START)")
        val marker = startBody.indexOf("auditUploadConsent.readyForStartupMarker")
        assertTrue(started >= 0)
        assertTrue(marker > started)
    }
}
