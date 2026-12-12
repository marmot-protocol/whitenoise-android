package dev.ipf.whitenoise.android.audio.tts

/** Per-generation submission, acceptance, early-start, and range-progress tracking for [TtsController]. */
internal class TtsUtteranceTracking {
    val rates = mutableMapOf<String, Float>()
    private var trackingGeneration: Long = -1L
    private val acceptedChunks = mutableSetOf<Int>()
    private val startedChunks = mutableSetOf<Int>()
    private val earlyStartedChunks = mutableSetOf<Int>()
    private var lastRangeStart: Int = -1

    fun clear() {
        rates.clear()
        trackingGeneration = -1L
        acceptedChunks.clear()
        startedChunks.clear()
        earlyStartedChunks.clear()
        lastRangeStart = -1
    }

    fun armAfterSubmit(
        watchdog: TtsPlaybackStallWatchdog,
        generation: Long,
        chunkIndex: Int,
        activeChunk: Boolean,
        reportsAsyncAcceptance: Boolean,
    ) {
        syncGeneration(generation)
        if (!reportsAsyncAcceptance) acceptedChunks.add(chunkIndex)
        if (!activeChunk || startedChunks.contains(chunkIndex)) return
        if (acceptedChunks.contains(chunkIndex)) {
            watchdog.armStartup(generation, chunkIndex)
        } else {
            watchdog.armHandOff(generation, chunkIndex)
        }
    }

    fun onAccepted(
        watchdog: TtsPlaybackStallWatchdog,
        generation: Long,
        chunkIndex: Int,
        activeChunk: Boolean,
    ) {
        syncGeneration(generation)
        acceptedChunks.add(chunkIndex)
        if (activeChunk && !startedChunks.contains(chunkIndex)) {
            watchdog.armStartup(generation, chunkIndex)
        }
    }

    fun markStarted(
        generation: Long,
        chunkIndex: Int,
    ) {
        syncGeneration(generation)
        acceptedChunks.add(chunkIndex)
        startedChunks.add(chunkIndex)
        earlyStartedChunks.remove(chunkIndex)
        lastRangeStart = -1
    }

    fun markEarlyStarted(
        generation: Long,
        chunkIndex: Int,
    ) {
        syncGeneration(generation)
        acceptedChunks.add(chunkIndex)
        earlyStartedChunks.add(chunkIndex)
    }

    fun armAfterAdvance(
        watchdog: TtsPlaybackStallWatchdog,
        generation: Long,
        nextIndex: Int,
        reportsAsyncAcceptance: Boolean,
        onPromoteEarlyStart: () -> Unit,
    ) {
        val earlyStarted = trackingGeneration == generation && earlyStartedChunks.remove(nextIndex)
        when {
            earlyStarted -> {
                markStarted(generation, nextIndex)
                onPromoteEarlyStart()
            }
            !reportsAsyncAcceptance || (trackingGeneration == generation && acceptedChunks.contains(nextIndex)) ->
                watchdog.armStartup(generation, nextIndex)
            else -> watchdog.armHandOff(generation, nextIndex)
        }
    }

    fun retireCompleted(
        generation: Long,
        indices: IntRange,
    ) {
        for (index in indices) {
            rates.remove(formatTtsUtteranceId(generation, index))
            if (trackingGeneration == generation) {
                acceptedChunks.remove(index)
                startedChunks.remove(index)
                earlyStartedChunks.remove(index)
            }
        }
        lastRangeStart = -1
    }

    fun advanceRangeStart(start: Int): Boolean {
        if (start <= lastRangeStart) return false
        lastRangeStart = start
        return true
    }

    private fun syncGeneration(generation: Long) {
        if (trackingGeneration != generation) {
            trackingGeneration = generation
            acceptedChunks.clear()
            startedChunks.clear()
            earlyStartedChunks.clear()
            lastRangeStart = -1
        }
    }
}
