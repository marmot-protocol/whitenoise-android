package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ReferenceContextFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.MdkReferenceDecoder
import dev.ipf.whitenoise.android.core.nostrEventReferenceTokens
import dev.ipf.whitenoise.android.core.withAuthoritativeEdits
import dev.ipf.whitenoise.android.ui.conversation.media.hasStoredStill
import dev.ipf.whitenoise.android.ui.conversation.nostr.mayRenderNostrEventCard
import dev.ipf.whitenoise.android.ui.markdownDocumentProfileReferenceBech32s
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Read a raw message record from the in-memory window, recent store tail, or kind-7 reaction history. */
internal suspend fun ConversationController.lookupMessageRecord(messageIdHex: String): AppMessageRecordFfi? {
    messageById[messageIdHex]?.let { return it.takeUnless(AppMessageRecordFfi::invalidated) }
    val account = conversationAccountRef ?: return null
    return withContext(Dispatchers.IO) { lookupMessageRecordFromStore(account, messageIdHex) }
}

/**
 * Pages the window older, keeping the reader's oldest visible row as the window anchor.
 *
 * True only when new rows arrived, so callers that page in a loop still stop on no progress.
 */
internal suspend fun ConversationController.loadOlderPage(
    anchorMessageIdHex: String? = null,
    origin: PagingOrigin = PagingOrigin.EXPLICIT,
): Boolean = loadOlderPageInternal(anchorMessageIdHex, origin) == ConversationPageLoad.ADVANCED

/** Pages the window newer for [origin]; true only when new rows arrived. */
internal suspend fun ConversationController.loadNewerPage(origin: PagingOrigin = PagingOrigin.EXPLICIT): Boolean =
    loadNewerPageInternal(origin) == ConversationPageLoad.ADVANCED

/**
 * Replaces the timeline only when no newer page or live update superseded the read.
 *
 * With a conversation window installed, that window is the page [ConversationController.applyTimelinePage]
 * commits, so it is re-applied at once. Reading a separate native page first would make a replacement that is
 * still being prepared stale for as long as the read takes, and for good when the read fails: the inviter's first
 * message then stayed hidden after Join until another message brought a new window (#4718).
 */
internal suspend fun ConversationController.refreshCurrentTimeline(
    account: String,
    pageLoader: (suspend () -> TimelinePageFfi)? = null,
) {
    val page =
        if (pageLoader == null) {
            timelineSubscription?.latestInstalledWindow()?.page
        } else {
            null
        } ?: run {
            val refreshGeneration = timelineWindowGeneration.advance()
            val loaded =
                pageLoader?.invoke()
                    ?: appState.marmotIo(MarmotTraceSection.TIMELINE_READ) {
                        timelineMessages(
                            account,
                            TimelineMessageQueryFfi.page(
                                groupIdHex = group.groupIdHex,
                                search = null,
                                before = null,
                                beforeMessageId = null,
                                after = null,
                                afterMessageId = null,
                                limit = ConversationTimelinePageLimit,
                            ),
                        )
                    }
            loaded.takeIf { timelineWindowGeneration.isCurrent(refreshGeneration) }
        } ?: return
    hasLoadedOlderPages = false
    protectedTimelineMessageIds.clear()
    applyTimelinePage(warmLaterPageEventCards(page), replaceWindow = true, updatePagination = true)
}

/** Returns loaded ordinary-message ids eligible for the foreground expiry sweep. */
internal fun ConversationController.testSweepExpiryIds(): List<String> =
    loadedTimelineMessagesInDisplayOrder()
        .filter { shouldApplyLocalDisappearingExpiry(it.record) }
        .map { it.record.messageIdHex }

/** Drops indexes owned by the previous authoritative bounded window. */
internal fun ConversationController.trimStateForWindowReplacement() {
    clearTimelineRecords()
    timelineItemsById.clear()
    timelineOrder.clear()
    authoritativeTimelineOrderByMessageId.clear()
    projectedMessageIds.clear()
    // Drop stale projected records so messageById doesn't grow unbounded
    // as older pages are loaded; keep in-flight optimistic records so a
    // pending send still reconciles across a window replacement. See #68.
    val optimisticIds = optimisticMessages.values.mapTo(mutableSetOf()) { it.record.messageIdHex }
    messageById.keys.retainAll(optimisticIds)
    // Same unbounded-growth trim for the optimistic position/timestamp
    // overrides: the reconcile path below re-adds them for any optimistic
    // message that reconciles into this page, so scrolled-out entries
    // don't accumulate for the controller's lifetime.
    localTimelineOrderOverrides.keys.retainAll(optimisticIds)
    localTimelineTimestampOverrides.keys.retainAll(optimisticIds)
    optimisticSendPositionPreserves.retainAll(localTimelineTimestampOverrides.keys)
}

/**
 * Warms existing local profile presentation state, the newest images' persisted display thumbnails and cached event
 * cards. Only viewport-near event cards participate in the blocking readiness barrier (up to its tight budget); any
 * remaining off-screen cards warm independently in a replaceable background job (#2238, #5641).
 */
internal fun ConversationController.scheduleProfilePresentationWarm(
    records: List<TimelineMessageRecordFfi>,
    hydratedRecords: Deferred<List<TimelineMessageRecordFfi>>?,
    markInitialPresentationReady: Boolean,
) {
    if (!markInitialPresentationReady) return
    val eventCardOrder = initialPresentationEventCardOrder(records, window.frame, latestChatListRow)
    val nearCardRecords =
        if (isHoldingInitialPageForEventCards) {
            initialPresentationEventCardHoldRecords(records, window.frame, latestChatListRow)
                .filter(::mayRenderNostrEventCard)
        } else {
            emptyList()
        }
    val nearCardIds = nearCardRecords.mapTo(HashSet()) { it.messageIdHex }
    val backgroundCardRecords =
        records.filter { it.messageIdHex !in nearCardIds && mayRenderNostrEventCard(it) }
    val barrierHydrated =
        eventCardPresentation.priorityHydratedRecords.also {
            eventCardPresentation.priorityHydratedRecords = null
        } ?: hydratedRecords
    initialPresentationWarmCoordinator.prepare(
        InitialPresentationWarmWork(
            senders = initialPresentationProfileSenders(records),
            eventCardRecords = nearCardRecords,
            hydratedRecords = barrierHydrated,
            displayThumbnails = initialPresentationThumbnailTargets(records, hasStill = ::hasStoredStill),
            eventCardOrder = eventCardOrder,
        ),
    )
    eventCardPresentation.scheduleBackgroundEventCards(
        scope = conversationScope,
        work =
            InitialPresentationWarmWork(
                senders = emptyList(),
                eventCardRecords = backgroundCardRecords,
                hydratedRecords = hydratedRecords,
                eventCardOrder = eventCardOrder,
            ),
        awaitInitialPresentationReady = initialPresentationWarmCoordinator::awaitReady,
    )
}

/**
 * Marks an applied page published, unless it is a first page that names event cards near the initial viewport
 * (#2238, #5641). Recalculates viewport eligibility on every pre-ready replacement so a replacement without
 * viewport-near cards publishes immediately instead of staying stuck behind a prior page's hold.
 */
internal fun ConversationController.markPagePublishedUnlessHeldForEventCards(
    preparingInitialPresentation: Boolean,
    records: List<TimelineMessageRecordFfi>,
) {
    val nearCards =
        if (preparingInitialPresentation) {
            initialPresentationEventCardHoldRecords(records, window.frame, latestChatListRow)
                .filter(::mayRenderNostrEventCard)
        } else {
            emptyList()
        }
    isHoldingInitialPageForEventCards = preparingInitialPresentation && nearCards.isNotEmpty()
    eventCardPresentation.heldInitialCardIds =
        if (isHoldingInitialPageForEventCards) nearCards.mapTo(HashSet()) { it.messageIdHex } else emptySet()
    if (isHoldingInitialPageForEventCards) return
    hasPublishedAuthoritativeTimeline = true
    initialTimelineSeedActive = false
}

/**
 * Suspends until no page is held unpublished for its event cards (#2238). Only a page committed before the first
 * presentation is ready is held, until readiness, which the card budget bounds, so this returns at once otherwise.
 */
internal suspend fun ConversationController.awaitEventCardHoldReleased() {
    if (isHoldingInitialPageForEventCards) initialPresentationWarmCoordinator.awaitReady()
}

/** Times the page's publication now, or, for a page held for its event cards, when the hold releases it. */
internal fun ConversationController.recordPagePublicationUnlessHeld() {
    if (!isHoldingInitialPageForEventCards) windowPresentationTiming.timelinePublished()
}

/**
 * Publishes the first page held for its event cards, together with the flags that say it is published. Called
 * once the card warm settled or its budget ran out, so a held row composes with its snapshot in place, or, past
 * the budget, as an ordinary unwarmed card.
 */
internal fun ConversationController.releaseInitialPageEventCardHold() {
    if (!isHoldingInitialPageForEventCards) return
    isHoldingInitialPageForEventCards = false
    hasPublishedAuthoritativeTimeline = true
    initialTimelineSeedActive = false
    publishTimelineFromIndexes()
    windowPresentationTiming.timelinePublished()
}

/**
 * Publishes [records], then hydrates their Markdown, and returns that hydration's parsed records when one runs.
 * With [warmEventCards], cards are read from MDK's cache before the hydrated rows apply. Otherwise the caller's
 * initial warm reads them from the returned records, so the same messages are never parsed twice. The returned
 * records complete only after they applied, so a first page held for its cards is released with them in place.
 */
internal fun ConversationController.publishTimelinePageBeforeMarkdownHydration(
    records: List<TimelineMessageRecordFfi>,
    warmEventCards: Boolean,
    precomputedPending: List<TimelineMessageRecordFfi>? = null,
    publish: () -> Unit = ::publishTimelineFromIndexes,
): Deferred<List<TimelineMessageRecordFfi>>? {
    val priorityIds =
        eventCardPresentation.heldInitialCardIds.also { eventCardPresentation.heldInitialCardIds = emptySet() }
    val scope =
        conversationScope ?: run {
            eventCardPresentation.priorityHydratedRecords = null
            publish()
            return null
        }
    val priorityHydrated =
        if (priorityIds.isNotEmpty()) CompletableDeferred<List<TimelineMessageRecordFfi>>() else null
    eventCardPresentation.priorityHydratedRecords = priorityHydrated
    val hydratedRecords = CompletableDeferred<List<TimelineMessageRecordFfi>>()
    var priorityDone = emptyList<TimelineMessageRecordFfi>()
    val hydration =
        publishTimelineBeforeMarkdownHydration(
            scope = scope,
            records = records,
            publish = publish,
            // Cards appear once their message's Markdown does, so viewport-near cards hydrate and apply first.
            hydrate = { pending ->
                val (priorityPending, restPending) =
                    if (priorityIds.isEmpty()) {
                        emptyList<TimelineMessageRecordFfi>() to pending
                    } else {
                        pending.partition { it.messageIdHex in priorityIds }
                    }
                if (priorityPending.isNotEmpty()) {
                    priorityDone = hydrateTimelineMarkdown(priorityPending)
                    withContext(Dispatchers.Main.immediate) { applyHydratedTimelineMarkdown(priorityDone) }
                }
                priorityHydrated?.complete(priorityDone)
                hydrateTimelineMarkdown(restPending).also { restHydrated ->
                    if (warmEventCards) {
                        eventCardPresentation.warmEventCardSnapshots(restHydrated.filter(::mayRenderNostrEventCard))
                    }
                }
            },
            applyHydrated = { restHydrated ->
                if (restHydrated.isNotEmpty()) applyHydratedTimelineMarkdown(restHydrated)
                hydratedRecords.complete(priorityDone + restHydrated)
            },
            precomputedPending = precomputedPending,
        )
    // A cancelled or failed hydration still releases any warm waiting on it, with whatever applied.
    hydration?.invokeOnCompletion {
        priorityHydrated?.complete(priorityDone)
        hydratedRecords.complete(priorityDone)
    }
    if (hydration == null) {
        priorityHydrated?.complete(emptyList())
        eventCardPresentation.priorityHydratedRecords = null
    }
    return hydratedRecords.takeIf { hydration != null }
}

/** Requests profiles and pre-warms member/sender npubs and mention account IDs off-main for a prepared window. */
internal fun ConversationController.warmPreparedWindowIdentities(prepared: PreparedWindowApply) {
    if (prepared.profileIds.isNotEmpty()) {
        appState.requestProfiles(prepared.profileIds)
        appState.preWarmNpubs(prepared.profileIds)
    }
    if (prepared.mentionBech32s.isNotEmpty()) {
        appState.preWarmNostrEntityAccountIds(prepared.mentionBech32s)
    }
    if (prepared.eventReferenceTokens.isNotEmpty()) {
        MdkReferenceDecoder.preWarm(prepared.eventReferenceTokens, ReferenceContextFfi.PROSE)
    }
}

/** Requests profiles and schedules off-main identity warms for one live upserted timeline row. */
private fun ConversationController.warmUpsertedRecordIdentities(record: TimelineMessageRecordFfi) {
    val profileIds =
        buildList {
            add(record.sender)
            record.replyPreview?.sender?.let(::add)
            record.reactions.userReactions.forEach { add(it.sender) }
        }
    appState.requestProfiles(profileIds)
    appState.preWarmNpubs(profileIds)
    val mentions = markdownDocumentProfileReferenceBech32s(record.contentTokens)
    if (mentions.isNotEmpty()) appState.preWarmNostrEntityAccountIds(mentions)
    val eventTokens = nostrEventReferenceTokens(record.contentTokens)
    if (eventTokens.isNotEmpty()) MdkReferenceDecoder.preWarm(eventTokens, ReferenceContextFfi.PROSE)
}

/** Applies live timeline changes and invalidates suspended whole-window refreshes. */
internal fun ConversationController.applyTimelineChanges(changes: List<TimelineMessageChangeFfi>) {
    timelineWindowGeneration.advance()
    val reactionTargets = linkedSetOf<String>()
    changes.forEach { change ->
        when (change) {
            is TimelineMessageChangeFfi.Upsert -> {
                val record = change.message
                recordMembershipProjectionArrival(change)
                upsertProjectedRecord(
                    record,
                    reconcileOptimistic = change.trigger == TimelineUpdateTriggerFfi.NEW_MESSAGE,
                    allowDelayedProjection = change.trigger == TimelineUpdateTriggerFfi.NEW_MESSAGE,
                )
                if (change.trigger.recomputesReactions()) {
                    reactionTargets.add(record.messageIdHex)
                }
                warmUpsertedRecordIdentities(record)
                if (record.deleted) {
                    optimisticDeleteTombstones = optimisticDeleteTombstones - record.messageIdHex
                }
            }
            is TimelineMessageChangeFfi.Remove -> {
                noteMessagesGone(setOf(change.messageIdHex))
                removeProjectedRecord(change.messageIdHex)
                messageById.remove(change.messageIdHex)
                reactionTargets.add(change.messageIdHex)
                optimisticMessages.remove("msg:${change.messageIdHex}")
            }
        }
    }
    pruneConfirmedOptimisticMessages()
    reactionState.pruneConfirmedOptimisticReactions()
    reactionState.recomputeReactions(reactionTargets)
    // The engine streams Upserts for new messages but never Removes ones that
    // scroll out, so the live indexes grow without bound for a conversation
    // kept open while messages arrive. Cap live rows to the newest entries;
    // after loadOlder(), deliberately-loaded history is preserved and only
    // post-pagination live Upserts are trimmed (#1163 / #537).
    trimLiveTimelineWindow(LIVE_TIMELINE_WINDOW_CAP)
    retentionAtSendByMessageId.retainTimelineWindow()
    // Live Upsert/Projection batches add to messageById but never trim it;
    // prune to the (now-bounded) window + optimistic records so it doesn't
    // grow unbounded for an actively-watched conversation (#373).
    messageById.retainTimelineWindow()
    optimisticEdits.retainTimelineWindow()
    pruneMessageOverlaysToWindow()
    publishTimelineFromIndexes()
}

/** Hydrates missing Markdown tokens off-main and pre-warms referenced mention entities before publish. */
private suspend fun ConversationController.hydrateTimelineMarkdown(records: List<TimelineMessageRecordFfi>): List<TimelineMessageRecordFfi> {
    if (records.none(::needsTimelineMarkdownHydration)) return records
    val parseGate = Semaphore(4)
    val hydrated =
        coroutineScope {
            records
                .map { record ->
                    async {
                        if (!needsTimelineMarkdownHydration(record)) return@async record
                        val existingDocument =
                            timelineRecords[record.messageIdHex]
                                ?.takeIf { existing -> existing.plaintext == record.plaintext }
                                ?.contentTokens
                                ?.takeIf { document -> document.blocks.isNotEmpty() }
                        val document =
                            existingDocument
                                ?: parseGate.withPermit {
                                    appState.parseMarkdownOrEmpty(record.plaintext)
                                }
                        if (document.blocks.isEmpty()) record else record.withMarkdownTokens(document)
                    }
                }.awaitAll()
        }
    val mentions =
        buildSet {
            hydrated.forEach { record ->
                addAll(markdownDocumentProfileReferenceBech32s(record.contentTokens))
            }
        }
    if (mentions.isNotEmpty()) {
        appState.warmNostrEntityAccountIdsBlocking(mentions)
    }
    val eventTokens =
        buildSet {
            hydrated.forEach { record ->
                addAll(nostrEventReferenceTokens(record.contentTokens))
            }
        }
    if (eventTokens.isNotEmpty()) {
        MdkReferenceDecoder.warmBlocking(eventTokens, ReferenceContextFfi.PROSE)
    }
    return hydrated
}

/** Applies off-main parsed Markdown tokens to currently shown rows and republishes in place when possible. */
internal fun ConversationController.applyHydratedTimelineMarkdown(records: List<TimelineMessageRecordFfi>) {
    assertMainThread { "applyHydratedTimelineMarkdown" }
    val canReplacePublishedRows = publishedTimelineMatchesIndexRevision
    val baseSnapshot = cachedWindowIndexSnapshot?.takeIf { it.revision == timelineIndexRevision.value }
    val previousItemCount = timelineItemsById.size
    val previousRecordCount = timelineRecords.size
    val hydratedById = linkedMapOf<String, TimelineMessageRecordFfi>()
    records.forEach { hydrated ->
        val document = hydrated.contentTokens.takeIf { it.blocks.isNotEmpty() } ?: return@forEach
        val current = timelineRecords[hydrated.messageIdHex] ?: return@forEach
        if (!needsTimelineMarkdownHydration(current) || current.plaintext != hydrated.plaintext) {
            return@forEach
        }
        val updated = current.withMarkdownTokens(document)
        upsertProjectedRecord(updated)
        hydratedById[hydrated.messageIdHex] = updated
    }
    if (hydratedById.isEmpty()) return
    if (timelineItemsById.size == previousItemCount && timelineRecords.size == previousRecordCount) {
        advanceCachedIndexSnapshot(baseSnapshot, hydratedById, emptyMap())
    } else {
        cachedWindowIndexSnapshot = null
    }
    val publishedInPlace =
        canReplacePublishedRows &&
            tryPublishHydratedRowsInPlace(hydratedById.keys, previousItemCount, previousRecordCount)
    if (!publishedInPlace) {
        publishTimelineFromIndexes()
    }
}

/** Aggregates authoritative edit summaries across only the rows known to carry edits. */
internal fun ConversationController.aggregateTimelineEdits(): Map<String, EditState> =
    if (editedTimelineRecordIds.isEmpty()) {
        emptyMap()
    } else {
        withAuthoritativeEdits(
            emptyMap(),
            authoritativeEditsOf(editedTimelineRecordIds.mapNotNull(timelineRecords::get)),
        )
    }

internal fun ConversationController.pruneConfirmedOptimisticEdits(aggregated: Map<String, EditState>) {
    if (optimisticEdits.isEmpty()) return
    // Admission projects the revised body before publication. The original row's
    // delivery state cannot confirm its edit; retain the overlay until the edit's
    // own native publication and exact revision agree.
    optimisticEdits.entries
        .filter { (target, edit) ->
            isConfirmedOptimisticEdit(edit, aggregated[target], timelineRecords[target])
        }.map { it.key }
        .forEach(optimisticEdits::remove)
}

internal fun ConversationController.withOptimisticEditOverlays(visible: List<TimelineMessage>): List<TimelineMessage> =
    if (optimisticEdits.isEmpty()) {
        visible
    } else {
        visible.map { message ->
            message.withOptimisticEditStatus(optimisticEdits[message.record.messageIdHex])
        }
    }

/** Owns projected timeline records together with their derived invalidation and edit lookup sets. */
internal class TimelineRecordIndex {
    private val mutableRecords = linkedMapOf<String, TimelineMessageRecordFfi>()
    private val mutableInvalidatedIds = hashSetOf<String>()
    private val mutableEditedIds = hashSetOf<String>()

    val records: Map<String, TimelineMessageRecordFfi> get() = mutableRecords
    val invalidatedIds: Set<String> get() = mutableInvalidatedIds
    val editedIds: Set<String> get() = mutableEditedIds

    /** Stores [record] and updates the derived invalidation and edit index sets together. */
    fun put(
        messageIdHex: String,
        record: TimelineMessageRecordFfi,
    ) {
        mutableRecords[messageIdHex] = record
        if (record.invalidationStatus != null) {
            mutableInvalidatedIds += messageIdHex
        } else {
            mutableInvalidatedIds -= messageIdHex
        }
        if (record.edit != null) mutableEditedIds += messageIdHex else mutableEditedIds -= messageIdHex
    }

    /** Removes [messageIdHex] from the record map and both derived index sets. */
    fun remove(messageIdHex: String) {
        mutableRecords.remove(messageIdHex)
        mutableInvalidatedIds.remove(messageIdHex)
        mutableEditedIds.remove(messageIdHex)
    }

    /** Clears all stored records and both derived index sets together. */
    fun clear() {
        mutableRecords.clear()
        mutableInvalidatedIds.clear()
        mutableEditedIds.clear()
    }
}

internal val ConversationController.invalidatedTimelineRecordIds: Set<String>
    get() = timelineRecordIndex.invalidatedIds

internal val ConversationController.editedTimelineRecordIds: Set<String>
    get() = timelineRecordIndex.editedIds

/** Stores [record] in [ConversationController.timelineRecords] while keeping derived indexes consistent. */
internal fun ConversationController.putTimelineRecord(
    messageIdHex: String,
    record: TimelineMessageRecordFfi,
) {
    timelineRecordIndex.put(messageIdHex, record)
    timelineItemsById.onRecordPut(messageIdHex)
}

/** Removes [messageIdHex] from [ConversationController.timelineRecords] and its derived indexes. */
internal fun ConversationController.removeTimelineRecord(messageIdHex: String) {
    if (timelineRecords[messageIdHex]?.deleted == true) window.goneMessageIds += messageIdHex
    timelineRecordIndex.remove(messageIdHex)
    timelineItemsById.onRecordRemoved(messageIdHex)
}

/** Clears [ConversationController.timelineRecords] and its derived indexes together. */
internal fun ConversationController.clearTimelineRecords() {
    timelineRecords.values.filter { it.deleted }.mapTo(window.goneMessageIds) { it.messageIdHex }
    timelineRecordIndex.clear()
    timelineItemsById.onRecordsCleared()
}

/** Returns whether a legacy media projection should wait for an exact optimistic bridge before reconciling. */
internal fun ConversationController.shouldDeferLegacyMediaProjection(
    record: TimelineMessageRecordFfi,
    draftAction: AppMessageRecordFfi,
    reconcileOptimistic: Boolean,
    allowDelayedProjection: Boolean,
    hasKnownBridge: Boolean,
): Boolean {
    val reconcileLegacyMedia =
        optimisticMessages.isNotEmpty() &&
            record.clientToken == null &&
            reconcileOptimistic &&
            draftAction.tags.any { it.values.firstOrNull() == "imeta" }
    val hasExactOptimistic = optimisticMessages.values.any { it.record.messageIdHex == record.messageIdHex }
    if (!reconcileLegacyMedia || hasKnownBridge || hasExactOptimistic) return false
    val pendingMediaCount =
        optimisticMessages.values.count {
            isSendableOptimisticStatus(it.status, allowDelayedProjection) &&
                it.record.tags.any { tag -> tag.values.firstOrNull() == "_media_pending" }
        }
    return pendingMediaCount > 1
}

/** Drops projected timeline indexes for an invalidated fallback row that maps to a failed optimistic send. */
internal fun ConversationController.removeInvalidatedFallbackRecord(
    messageIdHex: String,
    previousItemId: String?,
) {
    removeTimelineRecord(messageIdHex)
    authoritativeTimelineOrderByMessageId.remove(messageIdHex)
    projectedMessageIds.remove(messageIdHex)
    messageById.remove(messageIdHex)
    if (previousItemId != null) {
        timelineItemsById.remove(previousItemId)
        timelineOrder.remove(previousItemId)
    }
}

/** Matches an incoming projected row to an unbridged local optimistic send when fallback matching is allowed. */
internal fun ConversationController.resolveReconciledOptimisticId(
    record: TimelineMessageRecordFfi,
    actionRecord: AppMessageRecordFfi,
    skipReconcile: Boolean,
    reconcileOptimistic: Boolean,
    allowDelayedProjection: Boolean,
): String? =
    if (skipReconcile || record.recipientConfirmed) {
        null
    } else {
        optimisticMessageIdForProjection(
            optimisticMessages.values,
            actionRecord,
            allowDelayedProjection = allowDelayedProjection,
        ).takeIf { reconcileOptimistic }
    }
