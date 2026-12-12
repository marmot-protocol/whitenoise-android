package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Checks the Android adapter's calls against the published generated interface; no native runtime is simulated. */
class NativeAttachmentDemandBoundaryTest {
    private val target = AttachmentLocalTargetFfi("display-message", "source-message", 2u)

    @Test
    fun repeatedBackingOffDemandOnlyCallsExplicitRequest() =
        runTest {
            val calls = mutableListOf<String>()
            val engine =
                boundary(calls, { AttachmentTransferStateFfi.RETRY_SCHEDULED }) { method, args ->
                    assertEquals(listOf("account", "group"), args.take(2))
                    assertEquals("requestExplicitAttachment", method)
                    assertEquals(target, args[2])
                    "existing-reference"
                }
            repeat(10) {
                assertEquals(
                    AttachmentTransferStateFfi.RETRY_SCHEDULED,
                    engine.requestTarget(AttachmentDemandIntent.Join),
                )
            }
            assertEquals(10, calls.count { it == "requestExplicitAttachment" })
            assertEquals(20, calls.count { it == "attachmentTransferSnapshot" })
        }

    @Test
    fun readyAdmissionUsesFreshSnapshot() =
        runTest {
            var state = AttachmentTransferStateFfi.NOT_REQUESTED
            val engine =
                boundary(state = { state }) { method, _ ->
                    assertEquals("requestExplicitAttachment", method)
                    state = AttachmentTransferStateFfi.READY
                    "retained-reference"
                }
            assertEquals(AttachmentTransferStateFfi.READY, engine.requestTarget(AttachmentDemandIntent.Join))
        }

    @Test
    fun observedCancellationCannotIssueAnyDemand() =
        runTest {
            val calls = mutableListOf<String>()
            val engine = boundary(calls, { AttachmentTransferStateFfi.CANCELLED })
            assertEquals(AttachmentTransferStateFfi.CANCELLED, engine.requestTarget(AttachmentDemandIntent.Observe))
            assertEquals(listOf("attachmentTransferSnapshot"), calls)
        }

    @Test
    fun rejectedDeliberateRetryDoesNotWaitForUpdates() =
        runTest {
            val calls = mutableListOf<String>()
            val engine =
                boundary(calls, { AttachmentTransferStateFfi.RETRY_EXHAUSTED }) { method, _ ->
                    assertEquals("downloadAttachmentAgain", method)
                    null
                }
            val failure = runCatching { engine.requestTarget(AttachmentDemandIntent.Retry) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(listOf("attachmentTransferSnapshot", "downloadAttachmentAgain"), calls)
        }

    @Test
    fun unavailableAdmissionFailsAndClosesObservation() =
        runTest {
            var state = AttachmentTransferStateFfi.NOT_REQUESTED
            var closes = 0
            val engine =
                boundary(state = { state }) { method, _ ->
                    assertEquals("requestExplicitAttachment", method)
                    state = AttachmentTransferStateFfi.UNAVAILABLE
                    "ineligible-reference"
                }
            val feed =
                object : NativeTransferFeed {
                    override suspend fun next(): AttachmentTransferSnapshotFfi {
                        check(state == AttachmentTransferStateFfi.NOT_REQUESTED)
                        return mediaSendTransferSnapshot(state)
                    }

                    override fun close() {
                        closes += 1
                    }
                }
            val failure =
                runCatching {
                    awaitNativeAttachment(open = { feed }) { engine.requestTarget(AttachmentDemandIntent.Join) }
                }.exceptionOrNull()
            assertEquals(AttachmentTransferStateFfi.UNAVAILABLE, (failure as NativeAttachmentTerminalException).state)
            assertEquals(1, closes)
        }

    @Test
    fun freshNotRequestedAdmissionFailsWithoutRetryReset() =
        runTest {
            val calls = mutableListOf<String>()
            val engine =
                boundary(calls, { AttachmentTransferStateFfi.NOT_REQUESTED }) { method, _ ->
                    assertEquals("requestExplicitAttachment", method)
                    null
                }
            val failure = runCatching { engine.requestTarget(AttachmentDemandIntent.Join) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(
                listOf("attachmentTransferSnapshot", "requestExplicitAttachment", "attachmentTransferSnapshot"),
                calls,
            )
        }

    private fun boundary(
        calls: MutableList<String>? = null,
        state: () -> AttachmentTransferStateFfi,
        onOther: (String, Array<out Any?>) -> Any? = { method, _ -> error("Unexpected native call: $method") },
    ): MarmotInterface =
        nativeBoundary { method, args ->
            calls?.add(method)
            if (method == "attachmentTransferSnapshot") {
                assertEquals(listOf("account", "group"), args.take(2))
                assertEquals(listOf(target), args[2])
                mediaSendTransferSnapshot(state())
            } else {
                onOther(method, args)
            }
        }

    private suspend fun MarmotInterface.requestTarget(intent: AttachmentDemandIntent) =
        requestNativeInteractiveAttachment("account", "group", target, demandIntent = intent)
}
