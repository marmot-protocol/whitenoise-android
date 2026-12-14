package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DiagnosticFormatter
import dev.ipf.whitenoise.android.ui.conversation.media.UploadStagingStorageFullException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SendFailureMessageTest {
    /** The same MDK refusal can mean a real disband or an upgrade still in flight. */
    @Test
    fun terminalGroupDoesNotPromiseAnAutomaticRetry() {
        val refused = MarmotKitException.GroupDisbanding("ab")
        assertEquals(R.string.toast_group_changing, sendFailureMessageRes(refused))
    }

    /** A native staging refusal needs free-space guidance without exposing the engine's disk details. */
    @Test
    fun aStorageFullSendExplainsThatSpaceMustBeFreedBeforeRetry() {
        val refused = MarmotKitException.StorageFull("synthetic native reserve")

        assertEquals(R.string.toast_send_storage_full, sendFailureMessageRes(refused))
    }

    /** Running out of room for an upload's own snapshot reads and reports as storage, like the native refusal. */
    @Test
    fun anUploadSnapshotThatRanOutOfStorageExplainsThatSpaceMustBeFreed() {
        val refused = UploadStagingStorageFullException()

        assertEquals(R.string.toast_send_storage_full, sendFailureMessageRes(refused))
        assertEquals("STORAGE_FULL", DiagnosticFormatter.errorCode(refused))
    }

    /** A chat that cannot open on a full disk asks for space; MDK no longer latches the account, so Retry stays. */
    @Test
    fun aChatThatCannotOpenOnAFullDiskAsksForSpaceAndKeepsRetry() {
        val full = MarmotKitException.StorageFull("synthetic native reserve")

        assertEquals(R.string.error_storage_full, conversationLoadFailureMessage(full, initialOpenTimedOut = false))
        assertTrue(shouldOfferConversationLoadRetry(full))
    }

    @Test
    fun aRefusedSendReadsAsABackedUpChatRatherThanAGenericFailure() {
        val refused = MarmotKitException.GroupSendQueueFull("7c3bdc38")

        assertEquals(R.string.toast_send_queue_full, sendFailureMessageRes(refused))
    }

    @Test
    fun aHydrationPendingSendReadsAsStillLoadingRatherThanAFailure() {
        val pending = MarmotKitException.GroupHydrationPending("7c3bdc38")

        assertEquals(R.string.toast_chat_still_loading, sendFailureMessageRes(pending))
    }

    @Test
    fun anExhaustedConnectPhaseFailureExplainsTheConnectivityProblem() {
        val connectFailure = MarmotKitException.Publish("connect relay failed")

        assertEquals(R.string.toast_send_connection_failed, sendFailureMessageRes(connectFailure))
    }

    @Test
    fun everyOtherFailureKeepsTheGenericMessage() {
        listOf(
            MarmotKitException.Publish("relay refused"),
            MarmotKitException.Io("disk"),
            IOException("offline"),
            IllegalStateException("illegal queue_app_message transition"),
        ).forEach { throwable ->
            assertEquals(
                "only a refused or still-loading send earns its own message",
                R.string.toast_send_failed,
                sendFailureMessageRes(throwable),
            )
        }
    }
}
