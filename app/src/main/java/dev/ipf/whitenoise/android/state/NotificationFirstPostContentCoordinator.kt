package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.notifications.LocalNotificationContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull

/** Resolved override inputs shared by initial and late notification formatting. */
internal data class NotificationFirstPostContent(
    val conversationTitle: String?,
    val senderName: String?,
    val previewText: String?,
    val reactedToPreview: String?,
    val mediaKind: ReplyMediaKind,
    val recipientAccountSubtext: String?,
    val isDirectConversation: Boolean = false,
    val tapMessageIdHex: String? = null,
)

/**
 * Merges a late enrichment [resolvedContent] with the established [firstPostContent], preserving
 * direct-conversation layout and resolved reaction [tapMessageIdHex] when a later local read misses.
 */
internal fun mergeFirstPostNotificationContent(
    firstPostContent: NotificationFirstPostContent?,
    resolvedContent: NotificationFirstPostContent,
): NotificationFirstPostContent {
    val directContent =
        if (firstPostContent?.isDirectConversation == true && !resolvedContent.isDirectConversation) {
            resolvedContent.copy(conversationTitle = null, isDirectConversation = true)
        } else {
            resolvedContent
        }
    val preservedTapId = directContent.tapMessageIdHex ?: firstPostContent?.tapMessageIdHex
    return if (preservedTapId != directContent.tapMessageIdHex) {
        directContent.copy(tapMessageIdHex = preservedTapId)
    } else {
        directContent
    }
}

/** Exact user-visible text/subtext produced for one notification write. */
internal data class NotificationContentPresentation(
    val content: LocalNotificationContent?,
    val recipientAccountSubtext: String?,
)

/** Immutable eligibility, account-cache, content, and presentation state for one typed update. */
internal data class NotificationFirstPost(
    val epoch: Long,
    val accountCacheEpoch: Long,
    val engineMuted: Boolean,
    val shouldPost: Boolean,
    val content: NotificationFirstPostContent?,
    val presentation: NotificationContentPresentation,
    val emojiLabel: (String) -> String = { it },
    val avatars: PreWarmedNotificationAvatars = PreWarmedNotificationAvatars(null, null),
    val lateCorrectionPermit: NotificationLateCorrectionPermit = NotificationLateCorrectionPermit(),
    val contentRemovalVersion: Long = 0L,
    val profileDirectConversation: Boolean = false,
    val pendingUpgradeMoves: List<NotificationUpgradePostGate> = emptyList(),
    val fallbackDelivery: NotificationUpgradeFallback? = null,
    val upgradeChoicesReady: Boolean = false,
)

/** Privacy-safe stages exposed to deterministic JVM and device timing probes. */
internal enum class NotificationFirstPostTimingStage {
    Received,
    EligibilityComplete,
    ContentComplete,
    CandidateGateComplete,
    NotifyWritten,
}

/** PII-free timing event measured from receipt, with optional stage duration. */
internal data class NotificationFirstPostTimingEvent(
    val stage: NotificationFirstPostTimingStage,
    val observedAtElapsedRealtimeNanos: Long,
    val elapsedSinceReceiptMillis: Long,
    val stageElapsedMillis: Long? = null,
    val outcome: String,
)

/** Process-local single-writer permit shared by every late-correction source for one post. */
internal class NotificationLateCorrectionPermit {
    private val mutex = Mutex()
    private var consumed = false

    /** Waits for an in-flight claimant, then claims the slot unless an earlier write consumed it. */
    suspend fun acquire(): Boolean {
        mutex.lock()
        if (consumed) {
            mutex.unlock()
            return false
        }
        return true
    }

    /** Releases a failed claim or permanently consumes the slot after a successful write. */
    fun complete(written: Boolean) {
        if (written) consumed = true
        mutex.unlock()
    }
}

/** Bounded first-draw outcome; every non-resolved value selects the safe formatter fallback. */
internal sealed interface NotificationFirstPostContentResult<out T : Any> {
    data class Resolved<T : Any>(
        val value: T,
    ) : NotificationFirstPostContentResult<T>

    data object TimedOut : NotificationFirstPostContentResult<Nothing>

    data object Failed : NotificationFirstPostContentResult<Nothing>

    data object Busy : NotificationFirstPostContentResult<Nothing>
}

/** Fixed privacy-safe timing labels; values contain no notification identity. */
internal fun NotificationFirstPostContentResult<*>.timingOutcome(): String =
    when (this) {
        is NotificationFirstPostContentResult.Resolved -> "resolved_before_deadline"
        NotificationFirstPostContentResult.TimedOut -> "timeout_fallback"
        NotificationFirstPostContentResult.Failed -> "failed_fallback"
        NotificationFirstPostContentResult.Busy -> "busy_fallback"
    }

/**
 * The sole optional text correction permitted after a notification's first successful post. A card drawn without its
 * picture has a separate, single silent picture rewrite (#3311).
 */
internal enum class NotificationLateCorrectionPlan {
    Content,
    None,
}

/** Allows a late text write only when user-visible text changed, and imagery never triggers a text correction. */
internal fun notificationLateCorrectionPlan(
    firstPresentation: NotificationContentPresentation,
    resolvedPresentation: NotificationContentPresentation,
): NotificationLateCorrectionPlan =
    when {
        firstPresentation != resolvedPresentation -> NotificationLateCorrectionPlan.Content
        else -> NotificationLateCorrectionPlan.None
    }

/** One caller-started content-stage budget tied to its originating coordinator clock. */
internal class NotificationFirstPostContentStage internal constructor(
    internal val owner: Any,
    val startedAtElapsedMillis: Long,
    internal val deadlineAtElapsedMillis: Long,
    private val now: () -> Long,
) {
    // Read independently after the bounded wait. One slow resolver must not discard the other's timely result.
    @Volatile
    var pictureRow: ChatListItem? = null
        private set

    @Volatile
    var content: NotificationFirstPostContent? = null
        private set

    /** Never accept a late native return, even if timeout dispatch is delayed. */
    fun recordPictureRow(row: ChatListItem?) {
        if (now() < deadlineAtElapsedMillis) pictureRow = row
    }

    /** Preserve timely text when the row read uses up the remaining budget. */
    fun recordContent(value: NotificationFirstPostContent) {
        if (now() < deadlineAtElapsedMillis) content = value
    }
}

/** Outcome stamped to reject late resolver completion when timeout dispatch loses its race. */
private data class NotificationFirstPostContentCompletion<T : Any>(
    val result: NotificationFirstPostContentResult<T>,
    val completedAtElapsedMillis: Long,
)

/** Classifies captionless notification media from the exact stored message, if available. */
internal suspend fun resolveNotificationMediaKind(
    update: NotificationUpdateFfi,
    messageRecord: suspend (NotificationUpdateFfi) -> AppMessageRecordFfi?,
): ReplyMediaKind = messageRecord(update)?.let(MessageProjector::mediaKind) ?: ReplyMediaKind.None

/**
 * Runs all bounded local first-draw resolvers under one absolute deadline.
 * Timed-out synchronous work keeps the sole permit until it really returns, so
 * a stuck binding cannot grow an unbounded queue while later updates promptly
 * choose their privacy-correct fallback.
 */
internal class NotificationFirstPostContentCoordinator(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val elapsedRealtimeMillis: () -> Long,
    private val timeoutMillis: Long = FIRST_POST_CONTENT_TIMEOUT_MILLIS,
) {
    private val gate = Semaphore(permits = 1)
    private val stageOwner = Any()

    init {
        require(timeoutMillis > 0L)
    }

    /** Starts the sole absolute content budget before the caller enters coordinator setup. */
    fun startStage(): NotificationFirstPostContentStage {
        val startedAt = elapsedRealtimeMillis()
        return NotificationFirstPostContentStage(
            owner = stageOwner,
            startedAtElapsedMillis = startedAt,
            deadlineAtElapsedMillis = startedAt + timeoutMillis,
            now = elapsedRealtimeMillis,
        )
    }

    /** Resolves within the caller-started stage without renewing time spent on coordinator setup. */
    suspend fun <T : Any> resolve(
        stage: NotificationFirstPostContentStage,
        block: suspend () -> T,
    ): NotificationFirstPostContentResult<T> {
        require(stage.owner === stageOwner)
        return when {
            remainingMillis(stage) <= 0L -> NotificationFirstPostContentResult.TimedOut
            !gate.tryAcquire() -> NotificationFirstPostContentResult.Busy
            else -> resolveAfterAdmission(stage, block)
        }
    }

    /** Rechecks expiry after admission before constructing any resolver work. */
    private suspend fun <T : Any> resolveAfterAdmission(
        stage: NotificationFirstPostContentStage,
        block: suspend () -> T,
    ): NotificationFirstPostContentResult<T> {
        if (remainingMillis(stage) <= 0L) {
            gate.release()
            return NotificationFirstPostContentResult.TimedOut
        }
        val callerReadScope = currentCoroutineContext()[NotificationUpdateReadScope]
        val read = startRead(callerReadScope, block)
        return if (read == null) {
            NotificationFirstPostContentResult.Failed
        } else {
            awaitRead(stage, read)
        }
    }

    /** Creates lazy resolver work while releasing admission if construction itself fails. */
    private fun <T : Any> startRead(
        callerReadScope: NotificationUpdateReadScope?,
        block: suspend () -> T,
    ): Deferred<NotificationFirstPostContentCompletion<T>>? =
        try {
            val context = if (callerReadScope != null) dispatcher + callerReadScope else dispatcher
            scope.async(context, start = CoroutineStart.LAZY) {
                val result =
                    try {
                        NotificationFirstPostContentResult.Resolved(block())
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Throwable) {
                        NotificationFirstPostContentResult.Failed
                    }
                NotificationFirstPostContentCompletion(result, elapsedRealtimeMillis())
            }
        } catch (cancellation: CancellationException) {
            gate.release()
            throw cancellation
        } catch (_: Throwable) {
            gate.release()
            null
        }

    /** Awaits lazy resolver work within the unspent budget and releases admission on completion. */
    private suspend fun <T : Any> awaitRead(
        stage: NotificationFirstPostContentStage,
        read: Deferred<NotificationFirstPostContentCompletion<T>>,
    ): NotificationFirstPostContentResult<T> {
        read.invokeOnCompletion { gate.release() }
        return try {
            val remainingMillis = remainingMillis(stage)
            val completed =
                if (remainingMillis <= 0L) {
                    null
                } else {
                    withTimeoutOrNull(remainingMillis) { read.await() }
                }
            when {
                completed == null -> NotificationFirstPostContentResult.TimedOut
                completed.completedAtElapsedMillis >= stage.deadlineAtElapsedMillis ->
                    NotificationFirstPostContentResult.TimedOut
                else -> completed.result
            }
        } finally {
            if (!read.isCompleted) read.cancel()
        }
    }

    /** Returns only the unspent part of the caller-owned absolute budget. */
    private fun remainingMillis(stage: NotificationFirstPostContentStage): Long {
        val remainingMillis = stage.deadlineAtElapsedMillis - elapsedRealtimeMillis()
        return remainingMillis.coerceAtLeast(0L)
    }

    private companion object {
        // End local work before the observed 100 ms ceiling to leave room for caller resumption.
        const val FIRST_POST_CONTENT_TIMEOUT_MILLIS = 75L
    }
}
