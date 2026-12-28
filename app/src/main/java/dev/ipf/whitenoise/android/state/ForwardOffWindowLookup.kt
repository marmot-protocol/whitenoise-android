package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.ConversationOpenModeFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.withAuthoritativeEdits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.reflect.KProperty

/** Compose state delegate with a monotonic [version] counter so repeated mutations cannot alias via ABA equality. */
internal class VersionedState<T>(
    initial: T,
) {
    private var state by mutableStateOf(initial)

    @Volatile
    var version: Long = 0L
        private set

    /** Reads the current Compose state value. */
    operator fun getValue(
        thisRef: Any?,
        property: KProperty<*>,
    ): T = state

    /** Writes [value] and bumps [version] whenever the reference or value changes. */
    operator fun setValue(
        thisRef: Any?,
        property: KProperty<*>,
        value: T,
    ) {
        if (state !== value) {
            version += 1L
        }
        state = value
    }

    /** Bumps [version] for a write that was skipped because it would only repeat the current value. */
    fun noteUnchangedWrite() {
        version += 1L
    }
}

/** Authoritative off-window validation outcome for one restored text or media forward source. */
internal enum class ForwardOffWindowSourceOutcome {
    /** Source message exists in MDK, is unchanged, non-expired and forward-eligible aside from local bytes. */
    Valid,

    /** Source message is authoritatively absent, deleted, invalidated, edited, expired or otherwise mismatched. */
    Invalid,

    /** Lookup failed transiently or ownership changed before settling; retry rather than discarding. */
    Indeterminate,
}

/** One text source's verdict and the disappearing deadline its row carries, when a row was read. */
internal data class TextSourceCheck(
    val outcome: ForwardOffWindowSourceOutcome,
    val expiresAtSeconds: ULong? = null,
)

/** Result of an indexed single-row lookup in MDK's group timeline. */
internal sealed interface TimelineRecordLookupResult {
    data class Found(
        val record: TimelineMessageRecordFfi,
    ) : TimelineRecordLookupResult

    data object Missing : TimelineRecordLookupResult

    data object TransientError : TimelineRecordLookupResult
}

/**
 * Validates one restored media payload against live controller state first, falling back to an owner-scoped
 * authoritative MDK lookup when the source row is outside the controller's bounded timeline window.
 */
@Suppress("ReturnCount") // Live verdicts and an unowned lookup each settle without nesting.
internal suspend fun ConversationController.validateOffWindowMediaForwardPayload(
    payload: ForwardMessagePayload.Media,
    nowSeconds: ULong = (System.currentTimeMillis() / OFF_WINDOW_MILLIS_PER_SECOND).toULong(),
): ForwardOffWindowSourceOutcome {
    when (validateLiveMediaForwardPayload(payload, allowOffWindowRetained = false, nowSeconds = nowSeconds)) {
        ForwardMediaSourceState.Valid -> return ForwardOffWindowSourceOutcome.Valid
        ForwardMediaSourceState.Invalid -> return ForwardOffWindowSourceOutcome.Invalid
        ForwardMediaSourceState.Pending -> Unit
    }
    val lookup =
        lookupOffWindowForwardSource(payload.sourceMessageIdHex) ?: return ForwardOffWindowSourceOutcome.Indeterminate
    return evaluateOffWindowLookupResult(lookup, payload, nowSeconds)
}

/**
 * Looks one forward source up in MDK for this controller's bound owner, fenced by the hidden-message set read before
 * and after, so a row hidden meanwhile reads as missing. Returns null when the owner, runtime or group changed before
 * the lookup settled, which callers treat as indeterminate rather than as absence.
 */
@Suppress("ReturnCount") // Distinct local/owner/lookup branches fail closed without nesting.
internal suspend fun ConversationController.lookupOffWindowForwardSource(
    messageIdHex: String,
): TimelineRecordLookupResult? {
    val account = boundAccountRef ?: return null
    val generation = appState.runtimeGeneration
    val groupIdHex = group.groupIdHex
    if (appState.activeAccountRef != account) return null
    val lookup =
        runCatchingCancellable {
            appState.marmotIo {
                val hiddenBefore =
                    appState.hiddenMessageIdsInGroupOrNull(account, groupIdHex)
                        ?: return@marmotIo TimelineRecordLookupResult.TransientError
                if (!isTimelineMessageVisible(messageIdHex, hiddenBefore)) {
                    return@marmotIo TimelineRecordLookupResult.Missing
                }
                val result = lookupTimelineMessageRecord(account, groupIdHex, messageIdHex)
                val hiddenAfter =
                    appState.hiddenMessageIdsInGroupOrNull(account, groupIdHex)
                        ?: return@marmotIo TimelineRecordLookupResult.TransientError
                if (!isTimelineMessageVisible(messageIdHex, hiddenAfter)) {
                    return@marmotIo TimelineRecordLookupResult.Missing
                }
                result
            }
        }.getOrElse { TimelineRecordLookupResult.TransientError }
    val stillOwned =
        appState.activeAccountRef == account &&
            appState.runtimeGeneration == generation &&
            group.groupIdHex == groupIdHex
    return lookup.takeIf { stillOwned }
}

/** Projects a completed off-window lookup result into a tri-state forward validation outcome. */
private fun ConversationController.evaluateOffWindowLookupResult(
    lookup: TimelineRecordLookupResult,
    payload: ForwardMessagePayload.Media,
    nowSeconds: ULong,
): ForwardOffWindowSourceOutcome =
    when (lookup) {
        TimelineRecordLookupResult.TransientError -> ForwardOffWindowSourceOutcome.Indeterminate
        TimelineRecordLookupResult.Missing -> ForwardOffWindowSourceOutcome.Invalid
        is TimelineRecordLookupResult.Found -> {
            val recordEdit =
                withAuthoritativeEdits(emptyMap(), authoritativeEditsOf(listOf(lookup.record)))[
                    payload.sourceMessageIdHex,
                ]
            val state =
                ForwardMediaSourceState.validateLoadedItem(
                    controller = this,
                    liveItem = timelineMessageFromProjection(lookup.record),
                    payload = payload,
                    liveEdit = recordEdit ?: editsByTarget[payload.sourceMessageIdHex],
                    nowSeconds = nowSeconds,
                )
            when (state) {
                ForwardMediaSourceState.Valid -> ForwardOffWindowSourceOutcome.Valid
                ForwardMediaSourceState.Invalid -> ForwardOffWindowSourceOutcome.Invalid
                ForwardMediaSourceState.Pending -> ForwardOffWindowSourceOutcome.Indeterminate
            }
        }
    }

/**
 * Opens an atomic one-message MDK window on [messageIdHex] (matching `PlaybackSourceAvailability` and
 * `AgentActivityThreadParents`), separating typed authoritative absence (`ConversationWindowMessageNotRetained`
 * or an authoritative snapshot without the row) from transient failures while always releasing the native handle.
 */
@Suppress("SwallowedException", "TooGenericExceptionCaught")
internal suspend fun MarmotInterface.lookupTimelineMessageRecord(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
): TimelineRecordLookupResult {
    if (messageIdHex.isBlank()) return TimelineRecordLookupResult.Missing
    currentCoroutineContext().ensureActive()
    return try {
        withContext(NonCancellable) {
            openConversationWindow(
                accountRef = account,
                groupIdHex = groupIdHex,
                mode = ConversationOpenModeFfi.MESSAGE,
                messageIdHex = messageIdHex,
                initialRows = 1u,
                timeoutMs = CONVERSATION_WINDOW_DEFAULT_DEADLINE,
            ).use { native ->
                try {
                    val snapshot = native.snapshot() ?: return@use TimelineRecordLookupResult.TransientError
                    val matched =
                        try {
                            snapshot.messages
                                .firstOrNull { message ->
                                    message.timeline.messageIdHex.equals(messageIdHex, ignoreCase = true) &&
                                        message.timeline.groupIdHex.equals(groupIdHex, ignoreCase = true)
                                }?.timeline
                        } finally {
                            snapshot.destroy()
                        }
                    if (matched != null) {
                        TimelineRecordLookupResult.Found(matched)
                    } else {
                        TimelineRecordLookupResult.Missing
                    }
                } finally {
                    withContext(NonCancellable) { native.cancel() }
                }
            }
        }
    } catch (_: MarmotKitException.ConversationWindowMessageNotRetained) {
        TimelineRecordLookupResult.Missing
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        TimelineRecordLookupResult.TransientError
    }
}

/** Resolved native target paired with its originating forward slot for one batched FFI query. */
internal data class ResolvedForwardNativeSlot(
    val slot: ForwardLocalAttachmentSlot,
    val target: NativeAttachmentTarget,
)

/** Batch of resolved native targets paired with whether off-window history scanning succeeded cleanly. */
internal data class ResolvedForwardTargetBatch(
    val targets: List<ResolvedForwardNativeSlot>,
    val authoritative: Boolean,
)

/** Resolves direct timeline targets and batches off-window targets into one native history scan. */
@Suppress("ReturnCount")
internal suspend fun ConversationController.resolveForwardNativeTargets(
    account: String,
    generation: Int,
    groupIdHex: String,
    slots: List<ForwardLocalAttachmentSlot>,
    sourceMessageIdByMessage: Map<String, String> = emptyMap(),
): ResolvedForwardTargetBatch? {
    val direct = mutableListOf<ResolvedForwardNativeSlot>()
    val pendingHistory = mutableListOf<Pair<ForwardLocalAttachmentSlot, AttachmentTransferRequest>>()
    for (slot in slots) {
        if (!ownsForwardProbe(account, generation, groupIdHex)) return null
        val request =
            AttachmentTransferRequest(
                accountRef = account,
                groupIdHex = groupIdHex,
                messageIdHex = slot.messageIdHex,
                attachmentIndex = slot.attachmentIndex,
                sourceMessageIdHex =
                    nativeAttachmentSourceId(slot.messageIdHex) ?: sourceMessageIdByMessage[slot.messageIdHex],
            )
        val immediate = runCatching { request.nativeTarget() }.getOrNull()
        if (immediate != null) {
            direct += ResolvedForwardNativeSlot(slot, immediate)
        } else {
            pendingHistory += slot to request
        }
    }
    if (pendingHistory.isEmpty()) return ResolvedForwardTargetBatch(direct, authoritative = true)
    if (!ownsForwardProbe(account, generation, groupIdHex)) return null
    val historyMatches =
        runCatchingCancellable {
            appState.findNativeAttachmentTargets(account, groupIdHex, pendingHistory.map { it.second })
        }.getOrNull()
    historyMatches?.let { found ->
        pendingHistory.forEach { (slot, request) ->
            found[request]?.let { direct += ResolvedForwardNativeSlot(slot, it) }
        }
    }
    return ResolvedForwardTargetBatch(direct, authoritative = historyMatches != null)
}

private const val OFF_WINDOW_MILLIS_PER_SECOND = 1000L
