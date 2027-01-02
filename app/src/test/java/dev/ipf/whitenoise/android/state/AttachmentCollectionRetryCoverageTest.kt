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
        assertTrue("retryFailedMediaSend(account, key, current, claimedCollectionId)" in bubble)
        val retry = appModuleSource("$mainSource/state/ConversationControllerSendRetry.kt")
        val retryMedia = retry.functionBody("retryFailedMediaSend")
        assertTrue("if (recoverCollectionRetry(account, key, current)) return" in retryMedia)
        val recovery = retry.functionBody("replanEvictedCollectionRetry")
        val transactionStart = recovery.indexOf("stopTransferAtOnce = false) {")
        assertTrue("A collection retry must use the guarded withdrawal", transactionStart >= 0)
        val transaction = recovery.kotlinBlockFrom(recovery.indexOf('{', transactionStart), "collection retry")
        assertTrue("current.unsentChunk(token)" in transaction)
        val unsentChunk =
            appModuleSource("$mainSource/state/AttachmentCollectionOperation.kt")
                .functionBody("unsentChunk")
        assertTrue("it.clientToken == token" in unsentChunk)
        assertTrue("current.replanned(" in transaction)
    }

    /** The chunk changes ownership before its failed bubble is removed, while native admission is excluded. */
    @Test
    fun tokenReplacementAndWithdrawalShareTheCommitLock() {
        val source = appModuleSource("$mainSource/state/ConversationControllerOptimisticSend.kt")
        val cancel = source.functionBody("cancelOptimisticSendResult")
        val withdraw = source.functionBody("withdrawUnadmittedSend")
        assertTrue(holdsOwnershipThroughWithdrawal(cancel, withdraw))
        val noGuard = withdraw.replace("if (!beforeWithdrawal())", "if (false)")
        assertFalse(holdsOwnershipThroughWithdrawal(cancel, noGuard))
        val ignoredRefusal = withdraw.replace("return Result.failure", "Result.failure")
        assertFalse(holdsOwnershipThroughWithdrawal(cancel, ignoredRefusal))
        val ownerNotAsked = cancel.replace("beforeWithdrawal() && settle()", "settle()")
        assertFalse(holdsOwnershipThroughWithdrawal(ownerNotAsked, withdraw))
        val settledTooSoon = cancel.replace("beforeWithdrawal() && settle()", "settle() && beforeWithdrawal()")
        assertFalse(holdsOwnershipThroughWithdrawal(settledTooSoon, withdraw))
        val missingProbe = cancel.replace("prepareCollectionWithdrawal(", "otherProbe(")
        assertFalse(holdsOwnershipThroughWithdrawal(missingProbe, withdraw))
    }

    /** A guard outside the lock or after removal cannot stop a stale retry. */
    private fun holdsOwnershipThroughWithdrawal(
        cancel: String,
        withdraw: String,
    ): Boolean {
        val lock = cancel.indexOf("withGroupCommitLock(account, group.groupIdHex) {")
        if (lock < 0) return false
        val locked = cancel.kotlinBlockFrom(cancel.indexOf('{', lock), "optimistic send commit lock")
        val refusal = withdraw.indexOf("if (!beforeWithdrawal()) return Result.failure(")
        val probe = locked.indexOf("val settle = prepareCollectionWithdrawal(")
        val commit = locked.indexOf("withdrawUnadmittedSend(optimisticKey, token) { beforeWithdrawal() && settle() }")
        return probe in 0 until commit &&
            refusal in 0 until withdraw.indexOf("optimisticSendPhases[optimisticKey] =") &&
            refusal < withdraw.indexOf("removeCancelledOptimisticSend(")
    }
}
