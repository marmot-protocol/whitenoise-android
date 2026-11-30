package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentCollectionRetryCoverageTest {
    private val mainSource = "src/main/java/dev/ipf/whitenoise/android"

    /** The panel and bubble recover a failed chunk through the same token-checked retry transaction. */
    @Test
    fun bothRetryControlsRespectCollectionOwnership() {
        val panel =
            appModuleSource("$mainSource/ui/conversation/AttachmentCollectionLaunch.kt")
                .functionBody("retryCollectionChunk")
        assertTrue("retryFailedSend(queued)" in panel)
        assertTrue("else if (chunk.clientToken == null)" in panel)

        val bubble = appModuleSource("$mainSource/state/ConversationController.kt").functionBody("retryFailedSend")
        assertTrue("retryFailedMediaSend(account, key, current)" in bubble)
        val retry = appModuleSource("$mainSource/state/ConversationControllerSendRetry.kt")
        val retryMedia = retry.functionBody("retryFailedMediaSend")
        assertTrue("if (recoverCollectionRetry(account, key, current)) return" in retryMedia)

        val recovery = retry.functionBody("recoverCollectionRetry")
        val transactionStart = recovery.indexOf("optimisticKeyOverride = key) {")
        assertTrue("A collection retry must use the guarded withdrawal", transactionStart >= 0)
        val transaction = recovery.kotlinBlockFrom(recovery.indexOf('{', transactionStart), "collection retry")
        assertTrue("it.clientToken == token" in transaction)
        assertTrue("current.replanned(" in transaction)
    }

    /** The chunk changes ownership before its failed bubble is removed, while native admission is excluded. */
    @Test
    fun tokenReplacementAndWithdrawalShareTheCommitLock() {
        val cancel =
            appModuleSource("$mainSource/state/ConversationControllerOptimisticSend.kt")
                .functionBody("cancelOptimisticSendResult")
        assertTrue(holdsOwnershipThroughWithdrawal(cancel))
        assertFalse(holdsOwnershipThroughWithdrawal(cancel.replace("if (!beforeWithdrawal())", "if (false)")))
        val ignoredRefusal = cancel.replace("return@withGroupCommitLock Result.failure", "Result.failure")
        assertFalse(holdsOwnershipThroughWithdrawal(ignoredRefusal))
    }

    /** A guard outside the lock or after removal cannot stop a stale retry. */
    private fun holdsOwnershipThroughWithdrawal(body: String): Boolean {
        val lock = body.indexOf("withGroupCommitLock(account, group.groupIdHex) {")
        if (lock < 0) return false
        val locked = body.kotlinBlockFrom(body.indexOf('{', lock), "optimistic send commit lock")
        val guard = locked.indexOf("if (!beforeWithdrawal())")
        val remove = locked.indexOf("removeCancelledOptimisticSend(")
        val refusal =
            if (guard >= 0 && remove > guard) {
                locked.kotlinBlockFrom(locked.indexOf('{', guard), "withdrawal refusal")
            } else {
                ""
            }
        return "return@withGroupCommitLock Result.failure" in refusal
    }
}
