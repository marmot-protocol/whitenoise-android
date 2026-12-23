package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationPageLoad
import dev.ipf.whitenoise.android.state.ConversationPagingOrigin
import dev.ipf.whitenoise.android.state.ConversationWindowFrame
import dev.ipf.whitenoise.android.state.NostrEntityAccountIdLookup
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isLoadingPage
import dev.ipf.whitenoise.android.state.loadNewerPageInternal
import dev.ipf.whitenoise.android.state.loadUntilMessageAvailable
import dev.ipf.whitenoise.android.state.lookupNostrEntityAccountIdForDisplay
import dev.ipf.whitenoise.android.state.tracedPagingSection
import dev.ipf.whitenoise.android.state.unreadReceivedMentionIds
import dev.ipf.whitenoise.android.ui.MentionDetectionCache
import dev.ipf.whitenoise.android.ui.documentMentionsAccount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first

/**
 * Visits the oldest unread mention from the jump chip: finds it (searching past the loaded window when the entry
 * count says one exists), positions the transcript at its reading start, marks it read and highlights it.
 *
 * An instance holds the owners it is remembered on, plus functions that read only the controller, the list state,
 * the viewport and the navigation state, which are keys as well. Everything the screen recomputes per composition
 * comes from [latest], read once per jump, so a jump keeps one consistent set of values for as long as it runs.
 */
@Suppress("LongParameterList") // Explicit screen dependencies, so a stale capture cannot hide in a provider.
internal class ConversationUnreadMentionJump(
    private val appState: WhiteNoiseAppState,
    private val controller: ConversationController,
    private val scope: CoroutineScope,
    private val navigationState: ConversationNavigationState,
    private val scrollCoordinator: ConversationScrollCoordinator,
    private val timelineViewport: ConversationTimelineViewport,
    private val mentionSeed: ConversationMentionJumpSeed,
    private val currentTimelineListIndex: (String) -> Int?,
    private val currentScrollAnchor: () -> ConversationScrollAnchor,
    private val mentionJumpLayout: (String, Int) -> ConversationMentionJumpLayout,
    private val latest: State<Inputs>,
    private val density: () -> Density,
) {
    /**
     * The values one composition of the screen computed for the jump. A plain class, compared by identity like the
     * closures it replaced. State is read through the members when the jump runs, never while composing.
     */
    internal class Inputs(
        val entryFirstUnreadMessageId: String?,
        val mentionsSelf: (TimelineMessage) -> Boolean,
        val messageNavigator: ConversationMessageNavigator,
        val unreadMentionMessageIds: () -> List<String>,
        val initialTimelineAnchored: () -> Boolean,
        val readAnchor: MutableState<String?>,
    )

    /**
     * The oldest unread mention, waiting for entry positioning and searching past the window if needed. Null when the
     * request was superseded or nothing was found; a search that ran out of history retires the seed. Every window
     * the search loads goes through [lookup], so a search that fails puts the reader back.
     */
    private suspend fun nextUnreadMentionTarget(
        inputs: Inputs,
        lookup: ConversationMentionLookup,
        isCurrent: () -> Boolean,
    ): String? {
        var readAnchorMessageId by inputs.readAnchor
        val search =
            mentionSeed.jumpTarget(
                awaitAnchored = {
                    if (!inputs.initialTimelineAnchored()) {
                        snapshotFlow { inputs.initialTimelineAnchored() }.first { it }
                    }
                },
                loadedTarget = { inputs.unreadMentionMessageIds().firstOrNull() },
            ) {
                resolveFirstUnreadMention(
                    readAnchorMessageId = readAnchorMessageId,
                    firstUnreadMessageId = inputs.entryFirstUnreadMessageId,
                    timeline = { controller.timeline },
                    mentionsActiveAccount = inputs.mentionsSelf,
                    loadMessage = {
                        lookup.load { controller.loadUntilMessageAvailable(it, isCurrent = isCurrent) }
                    },
                    hasMoreAfter = { controller.hasMoreAfterTimeline },
                    loadNewer = {
                        snapshotFlow { controller.isLoadingPage }.first { !it }
                        isCurrent() &&
                            lookup.load {
                                controller.loadNewerPageInternal(
                                    ConversationPagingOrigin.EXPLICIT,
                                    warmEventCards = false,
                                ) == ConversationPageLoad.ADVANCED
                            }
                    },
                    isCurrent = isCurrent,
                )
            }
        if (!isCurrent()) return null
        if (search !is ConversationMentionSearch.Found) {
            if (search == ConversationMentionSearch.Exhausted) mentionSeed.retire()
            lookup.failed()
        }
        return (search as? ConversationMentionSearch.Found)?.messageId
    }

    /** The latest jump's lookup, kept so a repeat tap can take over a position it has not returned yet. */
    private var activeLookup: ConversationMentionLookup? = null

    private fun mentionLookup(
        inputs: Inputs,
        navigationRequest: MessageTargetNavigationOwner.Request,
        unreturned: ConversationScrollBookmark?,
    ): ConversationMentionLookup =
        ConversationMentionLookup(
            ownsNavigation = navigationRequest::isCurrent,
            bookmark = { scrollCoordinator.bookmark(currentScrollAnchor()) },
            unavailable = { appState.present(R.string.toast_original_message_unavailable) },
            restoreReader = { before -> inputs.messageNavigator.restoreReader(before, navigationRequest::isCurrent) },
            unreturned = unreturned,
        )

    /** Scrolls to [targetMessageId]'s reading start and settles the landing while [navigationRequest] owns it. */
    private suspend fun approachMention(
        targetMessageId: String,
        navigationRequest: MessageTargetNavigationOwner.Request,
    ): Boolean =
        scrollCoordinator.jumpToMentionReadingStart(
            targetMessageId = targetMessageId,
            resolveTargetIndex = { currentTimelineListIndex(targetMessageId) },
            readLayout = { index ->
                timelineViewport.withMentionFadeClearance(mentionJumpLayout(targetMessageId, index), density())
            },
            onCompleted = {
                if (navigationRequest.isCurrent()) {
                    scrollCoordinator.settleLandingAt(
                        currentScrollAnchor(),
                        conversationLandingAtNewestEdge(
                            atNaturalTail = timelineViewport.isAtNaturalTail,
                            hasMoreAfter = controller.hasMoreAfterTimeline,
                        ),
                    )
                }
            },
        )

    /** Resolves presence using the same filter as the transcript, without walking its list indices. */
    private fun hasRenderedMention(messageId: String): Boolean =
        controller.timeline.any { row ->
            row.record.messageIdHex == messageId && controller.isVisibleConversationRow(row)
        }

    /** Looks up only an unloaded mention and confirms it still has a rendered row after measurement. */
    private suspend fun prepareMention(
        targetMessageId: String,
        lookup: ConversationMentionLookup,
        isCurrent: () -> Boolean,
    ): Boolean {
        if (targetMessageId in controller.unpublishedLocalHideIds()) return false
        val loaded = hasRenderedMention(targetMessageId)
        if (loaded && timelineViewport.hasMeasuredTimeline(controller.timeline)) return true
        return (
            loaded ||
                lookup.load { controller.loadUntilMessageAvailable(targetMessageId, isCurrent = isCurrent) }
        ) &&
            timelineViewport.awaitTimelineLayout { controller.timeline } &&
            hasRenderedMention(targetMessageId)
    }

    /** Visits the oldest unread mention, marks it read and highlights it; a later navigation supersedes it. */
    fun jumpToNextUnreadMention() {
        val inputs = latest.value
        var readAnchorMessageId by inputs.readAnchor
        if (inputs.unreadMentionMessageIds().isEmpty() && !mentionSeed.active) return
        var unreturned: ConversationScrollBookmark? = null
        val navigationRequest =
            navigationState.beginTranscriptTarget {
                // A repeat tap inherits the reading position before superseding the previous request.
                unreturned = activeLookup?.unreturnedBookmark()
            }
        val lookup = mentionLookup(inputs, navigationRequest, unreturned).also { activeLookup = it }
        navigationState.launchTranscriptNavigation(scope) {
            tracedPagingSection(ConversationMentionJumpTrace.TOTAL) {
                val targetMessageId =
                    controller.automaticPaging.whileExplicitNavigationRuns {
                        val resolved =
                            nextUnreadMentionTarget(inputs, lookup) { navigationRequest.isCurrent() }
                                ?: return@whileExplicitNavigationRuns null
                        val available =
                            tracedPagingSection(ConversationMentionJumpTrace.AVAILABILITY) {
                                prepareMention(resolved, lookup, navigationRequest::isCurrent)
                            }
                        if (!navigationRequest.isCurrent()) return@whileExplicitNavigationRuns null
                        if (!available) {
                            lookup.failed()
                            return@whileExplicitNavigationRuns null
                        }
                        resolved
                    } ?: return@launchTranscriptNavigation
                val reached = approachMention(targetMessageId, navigationRequest)
                if (!reached || !navigationRequest.isCurrent()) return@launchTranscriptNavigation
                lookup.landed()
                // Keep the landing point on the same process-track family as the async approach.
                tracedPagingSection(ConversationMentionJumpTrace.LANDED) { Unit }
                // Mark read up to the visited mention so the count — and the
                // chat-list @-badge — decrement in step; advance the local read
                // anchor so the chip's derived count updates immediately.
                readAnchorMessageId = targetMessageId
                mentionSeed.visited(targetMessageId)
                controller.markReadUpTo(targetMessageId)
                tracedPagingSection(ConversationMentionJumpTrace.HIGHLIGHT) {
                    inputs.messageNavigator.showTransientMessageHighlight(targetMessageId)
                }
            }
        }
    }
}

/**
 * The windows one mention jump loads, so a lookup that fails can put the reader back where the tap found them
 * (#4373). The reader's position is taken right before the jump first loads a window: a load can recenter the window
 * on the read boundary or page newer rows, while a jump that loaded nothing never moved the reader.
 */
internal class ConversationMentionLookup(
    private val ownsNavigation: () -> Boolean,
    private val bookmark: () -> ConversationScrollBookmark,
    private val unavailable: () -> Unit,
    private val restoreReader: suspend (ConversationScrollBookmark) -> Unit,
    unreturned: ConversationScrollBookmark? = null,
) {
    private var before: ConversationScrollBookmark? = unreturned
    private var settled = false

    /**
     * The reader's position from before this jump moved the window, while the jump still owns navigation and has
     * neither landed nor put the reader back. A repeat tap takes it over, so a drag or another navigation drops it.
     */
    fun unreturnedBookmark(): ConversationScrollBookmark? = before.takeIf { !settled && ownsNavigation() }

    /** The jump reached its mention; the reader's old position no longer needs returning to. */
    fun landed() {
        settled = true
    }

    /** Runs one window [load] of this jump, keeping the reader's position from before the first one. */
    suspend fun <T> load(load: suspend () -> T): T {
        if (before == null) before = bookmark()
        return load()
    }

    /**
     * Reports a lookup that found nothing to show, then returns the reader if a load moved the window. A superseded
     * jump reports and restores nothing, and the restore itself yields to a drag, newer jump or account switch.
     */
    suspend fun failed() {
        if (!ownsNavigation()) return
        unavailable()
        before?.let { restoreReader(it) }
        settled = true
    }
}

/** Remembers the jump on every owner it captures; [inputs] is refreshed each composition. */
@Composable
@Suppress("LongParameterList") // One parameter per owner the jump captures, so a stale capture cannot hide.
internal fun rememberConversationUnreadMentionJump(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    scope: CoroutineScope,
    navigationState: ConversationNavigationState,
    scrollCoordinator: ConversationScrollCoordinator,
    timelineViewport: ConversationTimelineViewport,
    mentionSeed: ConversationMentionJumpSeed,
    currentTimelineListIndex: (String) -> Int?,
    currentScrollAnchor: () -> ConversationScrollAnchor,
    mentionJumpLayout: (String, Int) -> ConversationMentionJumpLayout,
    inputs: ConversationUnreadMentionJump.Inputs,
): ConversationUnreadMentionJump {
    val latest =
        remember(appState, controller, scope, navigationState, scrollCoordinator, timelineViewport, mentionSeed) {
            mutableStateOf(inputs)
        }
    latest.value = inputs
    val latestDensity = rememberUpdatedState(LocalDensity.current)
    return remember(appState, controller, scope, navigationState, scrollCoordinator, timelineViewport, mentionSeed) {
        ConversationUnreadMentionJump(
            appState = appState,
            controller = controller,
            scope = scope,
            navigationState = navigationState,
            scrollCoordinator = scrollCoordinator,
            timelineViewport = timelineViewport,
            mentionSeed = mentionSeed,
            currentTimelineListIndex = currentTimelineListIndex,
            currentScrollAnchor = currentScrollAnchor,
            mentionJumpLayout = mentionJumpLayout,
            latest = latest,
            density = { latestDensity.value },
        )
    }
}

/** The screen's unread mentions: the entry seed, the detector, the loaded unread mention ids and the count shown. */
internal class ConversationUnreadMentions(
    val seed: ConversationMentionJumpSeed,
    val mentionsSelf: (TimelineMessage) -> Boolean,
    val messageIds: State<List<String>>,
    val count: State<Int>,
)

/**
 * Whether [message] mentions the active account for unread-mention targeting, paging and count reconciliation (#4381).
 * Prefers MDK's authoritative per-row `mentionsViewer` flag from the prepared conversation window (covering protocol
 * `p` tags, capped display lists and original edited bodies), falling back to Markdown detection only when no prepared
 * window has classified the row.
 */
internal fun timelineMessageMentionsSelf(
    message: TimelineMessage,
    selfAccountIdHex: String?,
    authoritativeMentionsViewer: (String) -> Boolean?,
    fallbackDocumentMentionsSelf: (TimelineMessage) -> Boolean,
): Boolean {
    if (selfAccountIdHex.isNullOrBlank()) return false
    return authoritativeMentionsViewer(message.record.messageIdHex) ?: fallbackDocumentMentionsSelf(message)
}

/** Snapshot inputs that can change which unread mentions are observed by the entry seed. */
private data class MentionSeedObservation(
    val rows: List<TimelineMessage>,
    val anchor: String?,
    val coverage: ConversationMentionCoverage,
    val frame: ConversationWindowFrame?,
    val unpublishedLocalHideIds: Set<String>,
)

/** Reads every state whose change can alter the seeded count, including local hides that have not published yet. */
private fun ConversationController.seedObservation(
    anchor: String?,
    coverage: ConversationMentionCoverage,
    frame: ConversationWindowFrame?,
) = MentionSeedObservation(timeline, anchor, coverage, frame, unpublishedLocalHideIds())

/** Remembers the unread mentions of the entry session; the screen reads each state only where it is used. */
@Composable
@Suppress("LongParameterList") // One parameter per owner the projection captures, so a stale capture cannot hide.
internal fun rememberConversationUnreadMentions(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    chat: ChatListItem,
    selfAccountIdHex: String?,
    entryUnreadSessionIdentity: Any,
    entryRow: ChatListRowFfi?,
    initialTimelineAnchoredState: State<Boolean>,
    readAnchor: State<String?>,
): ConversationUnreadMentions {
    val initialTimelineAnchored by initialTimelineAnchoredState
    val readAnchorMessageId by readAnchor
    // Unread messages (after the read anchor) that mention the active account,
    // oldest first — drives the in-conversation jump-to-mention chip. Uses MDK's
    // authoritative prepared-window classifier (#4381) so tag-only mentions match
    // unread_mention_count, falling back to cached Markdown detection on seams without a window.
    val mentionDetectionCache = remember(controller, chat.id, selfAccountIdHex) { MentionDetectionCache() }
    val mentionsSelf: (TimelineMessage) -> Boolean = mentionsSelf@{ msg ->
        // Keep masked rows available as chronology boundaries, but never offer them as jump targets.
        if (!controller.isVisibleConversationRow(msg)) return@mentionsSelf false
        timelineMessageMentionsSelf(
            message = msg,
            selfAccountIdHex = selfAccountIdHex,
            authoritativeMentionsViewer = controller.window::mentionsViewer,
        ) {
            var cold = false
            val hit =
                mentionDetectionCache.getOrCompute(msg.record.messageIdHex, msg.record.contentTokens) {
                    detectDocumentSelfMention(msg, selfAccountIdHex, appState) { cold = true }
                }
            hit.also { if (cold && !it) mentionDetectionCache.remove(msg.record.messageIdHex) }
        }
    }
    // Entry-session state objects can change while this controller and chat stay the same.
    // Capture the new state objects; their values still update the derived state as the reader moves.
    val unreadMentionMessageIdsState =
        remember(
            controller,
            chat.id,
            selfAccountIdHex,
            mentionDetectionCache,
            readAnchor,
            initialTimelineAnchoredState,
        ) {
            derivedStateOf {
                // Anchor on the UI read high-water mark. It advances immediately when
                // the user visits a mention and when the visible row settles, so a
                // recreated controller cannot briefly resurrect already-read mentions.
                if (!initialTimelineAnchored || selfAccountIdHex.isNullOrBlank() || readAnchorMessageId == null) {
                    emptyList()
                } else {
                    unreadReceivedMentionIds(controller.timeline, readAnchorMessageId, mentionsSelf)
                }
            }
        }
    // #4030: MDK's entry count shows the control on the first frame; the loaded rows take over as they settle.
    val mentionSeed = rememberConversationMentionJumpSeed(entryUnreadSessionIdentity, entryRow)
    val mentionCoverage by remember(controller, mentionSeed) {
        derivedStateOf {
            conversationMentionCoverage(
                initialTimelineAnchored,
                readAnchorMessageId,
                controller.timeline,
                controller.hasMoreAfterTimeline,
            )
        }
    }
    val unreadMentionMessageIds by unreadMentionMessageIdsState
    val unreadMentionCountState =
        remember(mentionSeed) {
            derivedStateOf { mentionSeed.count(unreadMentionMessageIds, mentionCoverage) }
        }
    LaunchedEffect(mentionSeed, controller, selfAccountIdHex) {
        snapshotFlow { controller.seedObservation(readAnchorMessageId, mentionCoverage, controller.window.frame) }
            .collect { observation ->
                mentionSeed.observe(observation.rows, observation.anchor, observation.coverage, mentionsSelf)
            }
    }
    return ConversationUnreadMentions(mentionSeed, mentionsSelf, unreadMentionMessageIdsState, unreadMentionCountState)
}

/**
 * Checks whether [msg]'s Markdown mentions [selfAccountIdHex] via the cache-only entity reader,
 * invoking [onColdEntity] when any uncached entity triggered an off-main warm so callers do not
 * pin a provisional false result across the subsequent entity-warm revision bump.
 */
private fun detectDocumentSelfMention(
    msg: TimelineMessage,
    selfAccountIdHex: String?,
    appState: WhiteNoiseAppState,
    onColdEntity: () -> Unit,
): Boolean =
    documentMentionsAccount(msg.record.contentTokens, selfAccountIdHex) { bech32 ->
        when (val lookup = appState.profiles.lookupNostrEntityAccountIdForDisplay(bech32)) {
            is NostrEntityAccountIdLookup.Hit -> lookup.accountIdHex
            NostrEntityAccountIdLookup.Miss -> {
                onColdEntity()
                null
            }
        }
    }
