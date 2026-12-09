package dev.ipf.whitenoise.android.ui.group

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Runs two independent group-details refresh operations concurrently and awaits both. */
internal suspend fun runDetailsRefreshesConcurrently(
    first: suspend () -> Unit,
    second: suspend () -> Unit,
) {
    coroutineScope {
        val firstJob = async { first() }
        val secondJob = async { second() }
        firstJob.await()
        secondJob.await()
    }
}
