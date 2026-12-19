package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

/** Tracks process-local media upload jobs until they complete or a media session reset ends their conversation. */
internal class InFlightMediaUploads {
    private val lock = Any()
    private val jobs = mutableMapOf<String, Tracked>()

    private class Tracked(
        val conversationKey: String,
        val job: Job,
    )

    /** Queued batch slots count as live ownership until their upload or owning job settles. */
    fun hasUploads(conversationKey: String): Boolean {
        val prefix = "$conversationKey\u0000"
        return synchronized(lock) { jobs.keys.any { it.startsWith(prefix) } }
    }

    /** Whether a queued or running job still owns this one upload slot. */
    fun tracks(
        conversationKey: String,
        uploadKey: String,
    ): Boolean = synchronized(lock) { registryKey(conversationKey, uploadKey) in jobs }

    /** Tracks [job] for one conversation upload without letting stale completion remove its replacement. */
    fun track(
        conversationKey: String,
        uploadKey: String,
        job: Job,
    ) {
        val key = registryKey(conversationKey, uploadKey)
        synchronized(lock) {
            jobs[key] = Tracked(conversationKey, job)
        }
        job.invokeOnCompletion {
            synchronized(lock) {
                if (jobs[key]?.job === job) {
                    jobs.remove(key)
                }
            }
        }
    }

    /** Stops tracking [job] only while it still owns the matching upload slot. */
    fun untrack(
        conversationKey: String,
        uploadKey: String,
        job: Job,
    ) {
        val key = registryKey(conversationKey, uploadKey)
        synchronized(lock) {
            if (jobs[key]?.job === job) {
                jobs.remove(key)
            }
        }
    }

    /**
     * Cancels each distinct job tracked for a conversation [ends] selects and returns the number cancelled. A job
     * that several slots share is cancelled once, and its slots in kept conversations stop being tracked with it.
     */
    fun cancelWhere(ends: (conversationKey: String) -> Boolean): Int {
        val ended =
            synchronized(lock) {
                val ended =
                    jobs.values
                        .filter { ends(it.conversationKey) }
                        .map { it.job }
                        .toSet()
                jobs.values.removeAll { it.job in ended }
                ended
            }
        ended.forEach { it.cancel(CancellationException("media upload ended with its media session")) }
        return ended.size
    }

    /** Namespaces upload identifiers by conversation without ambiguous concatenation. */
    private fun registryKey(
        conversationKey: String,
        uploadKey: String,
    ): String = "$conversationKey\u0000$uploadKey"
}
