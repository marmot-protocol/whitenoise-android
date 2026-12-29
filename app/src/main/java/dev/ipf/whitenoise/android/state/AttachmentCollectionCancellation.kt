package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

/** The two snapshots used to withdraw only tokens still unsettled when Cancel commits. */
internal data class RecordedCollectionCancellation(
    val before: AttachmentCollectionOperation,
    val after: AttachmentCollectionOperation,
)

/** Orders cancellation with the registry's existing journal effects without doing disk I/O under its lock. */
internal class AttachmentCollectionCancellations(
    private val lock: Any,
    private val effects: ExecutorService,
    private val journal: AttachmentCollectionJournal,
    private val current: (String) -> AttachmentCollectionOperation?,
    private val now: () -> Long,
    private val publish: (AttachmentCollectionOperation) -> AttachmentCollectionOperation,
) {
    private val pending = mutableMapOf<String, Attempt>()

    /** Keeps Cancel invisible until its snapshot replaces the previous record. */
    suspend fun record(operationId: String): Result<RecordedCollectionCancellation?> {
        val effect =
            synchronized(lock) {
                if (operationId in pending) return Result.success(null)
                val operation = current(operationId) ?: return Result.success(null)
                if (operation.admitting || operation.paused || operation.cancelRequested) {
                    return Result.success(null)
                }
                val attempt = Attempt()
                pending[operationId] = attempt
                effects.submit(Callable { persist(operationId, attempt) }).also { attempt.effect = it }
            }
        return withContext(Dispatchers.IO) { effect.get() }
    }

    /** New send and retry work must wait for an in-progress Cancel before checking its current owner. */
    suspend fun awaitRecording(operationId: String) {
        val effect = synchronized(lock) { pending[operationId]?.effect } ?: return
        withContext(Dispatchers.IO) { effect.get() }
    }

    /** Captures the only Cancel that can make an already queued snapshot stale. The caller holds the registry lock. */
    fun supersededWrite(operationId: String): () -> Boolean {
        val attempt = pending[operationId]
        return { attempt?.committed == true }
    }

    /** A successful write fences stale snapshots before it publishes cancelled state and queues cleanup. */
    private fun persist(
        operationId: String,
        attempt: Attempt,
    ): Result<RecordedCollectionCancellation?> {
        val snapshot = synchronized(lock) { current(operationId)?.cancelUnaccepted(now()) }
        val saved = snapshot != null && runCatching { journal.write(snapshot) }.getOrDefault(false)
        return synchronized(lock) {
            pending.remove(operationId)
            val before = current(operationId) ?: return@synchronized Result.success(null)
            if (!saved) return@synchronized Result.failure(IOException("Could not record collection cancellation"))
            attempt.committed = true
            Result.success(RecordedCollectionCancellation(before, publish(before)))
        }
    }

    private class Attempt {
        lateinit var effect: Future<Result<RecordedCollectionCancellation?>>
        var committed = false
    }
}
