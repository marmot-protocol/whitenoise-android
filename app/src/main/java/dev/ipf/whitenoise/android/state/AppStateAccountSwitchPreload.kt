package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberIdsFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Locale

private class AccountSwitchSnapshotSuperseded : RuntimeException()

internal fun WhiteNoiseAppState.isAccountSwitchCurrent(generation: Long) = accountSwitchHandoff.isCurrent(generation)

private fun WhiteNoiseAppState.ensureAccountSwitchRequestIsCurrent(generation: Long) {
    if (!isAccountSwitchCurrent(generation)) throw AccountSwitchSnapshotSuperseded()
}

/** Prepares both independent local reads before the coordinator's fenced publication. */
internal suspend fun WhiteNoiseAppState.projectActivation(
    request: AccountSessionActivationRequest,
    generation: Long,
    switchingAccounts: Boolean,
    restored: PreparedAccountSessionActivation,
): PreparedAccountSessionActivation =
    coroutineScope {
        val target = accounts.firstOrNull { it.label == request.label }
        val wanted = request.shouldActivate() && isAccountSwitchCurrent(generation)
        val plan =
            withoutUnseenFirstList(accountSwitchPreloadPlan(switchingAccounts, wanted, request.preloadPolicy))
        val snapshot =
            if (plan.loadLocalRows) {
                async { loadAccountSwitchLocalSnapshot(request.label, generation, plan) }
            } else {
                null
            }
        val profile =
            preloadStartupSelfProfile(
                policy = request.preloadPolicy,
                accountIdHex = target?.accountIdHex,
                activationWanted = wanted,
                loadProfile = ::loadAccountSwitchProfileSeed,
            )
        restored.copy(profilePresentation = profile, snapshot = snapshot?.await())
    }

/**
 * Reads the target account's local chat rows, and decodes their stored first-frame
 * avatars, before publishing the new active account. The first target composition gets
 * these rows instead of a loading placeholder; its controller owns full group and live
 * subscription admission after that seeded frame is visible.
 */
internal suspend fun WhiteNoiseAppState.loadAccountSwitchLocalSnapshot(
    accountRef: String,
    generation: Long,
    plan: AccountSwitchPreloadPlan,
): AccountSwitchLocalSnapshot? =
    try {
        takeWarmShortcutAccountSwitchSnapshot(accountRef, plan)?.also { warm ->
            ensureAccountSwitchRequestIsCurrent(generation)
            recordAccountSwitchPreloadStage(accountRef, "cached-chat-rows-ready", warm.rows.size)
        } ?: coroutineScope {
            // The picker identities depend only on the account list. Start their bounded read
            // alongside the target rows and discard it if the visible accounts change.
            val initial = startPickerRead(this, switchTopBarIds(accountRef, plan))
            val prefetch = if (plan.startupRestoration) awaitStartupChatListPrefetch(accountRef) else null
            val prefetched = prefetch?.rows
            val rowsRevision = prefetch?.rowsRevision ?: accountSwitchHandoff.firstList.capture(accountRef)
            val presentedRows =
                prefetched ?: marmotIo(MarmotTraceSection.CHAT_LIST_READ) {
                    presentedChatList(accountRef, includeArchived = true)
                }.rows
            ensureAccountSwitchRequestIsCurrent(generation)
            val rows = presentedRows.map { it.row }
            recordAccountSwitchPreloadStage(accountRef, "cached-chat-rows-ready", rows.size)
            val avatarsDeferred =
                startSwitchAvatarPrewarm(this, accountRef, presentedRows, generation, plan, prefetched == null)
            val mentionsDeferred = async { loadSwitchPreviewMentions(rows) }
            val currentIds = switchTopBarIds(accountRef, plan)
            val picker =
                if (initial.ids == currentIds) {
                    initial
                } else {
                    initial.profiles.cancel()
                    startPickerRead(this, currentIds)
                }
            val presentation = loadAccountSwitchPresentationSeeds(accountRef, generation, rows, plan, picker)
            val firstFrameAvatars = avatarsDeferred.await()
            val mentions = mentionsDeferred.await()
            ensureAccountSwitchRequestIsCurrent(generation)

            AccountSwitchLocalSnapshot(
                accountRef = accountRef,
                activeAccountIdHex = presentation.activeAccountIdHex,
                rows = rows,
                groups = emptyList(),
                memberIds = presentation.memberIds,
                profiles = mergePreviewMentionSeeds(presentation.profiles, mentions),
                presentedRows = presentedRows,
                rowsRevision = rowsRevision,
                firstFrameAvatars = firstFrameAvatars,
                pickerRevisions = picker.revisions,
                prewarmAvatarsAfterPublish = !plan.awaitColdAvatarWorkers && !plan.startupRestoration,
                previewMentionAccountIds = mentions.accountIds,
            ).also { snapshot ->
                if (plan.includePresentationSeeds) recordAccountSwitchIdentityState(accountRef, snapshot)
            }
        }
    } catch (_: AccountSwitchSnapshotSuperseded) {
        null
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (throwable: Throwable) {
        appStateDebug(throwable) {
            "account-switch local snapshot failed: ${throwable.readableMessage()}"
        }
        null
    }

internal suspend fun WhiteNoiseAppState.prewarmSwitchAvatars(
    accountRef: String,
    rows: List<PresentedChatRowFfi>,
    generation: Long,
    plan: AccountSwitchPreloadPlan,
    decode: Boolean,
): List<FirstFrameDurableAvatar> =
    prewarmFirstFrameDurableAvatars(
        accountRef,
        rows,
        preparation =
            FirstFrameAvatarPreparation(
                awaitColdWorkers = plan.awaitColdAvatarWorkers,
                decode = decode,
                stillCurrent = { accountSwitchHandoff.isCurrent(generation) },
            ),
        onPrepared =
            if (plan.startupRestoration) {
                { renderable, decoded ->
                    ensureAccountSwitchRequestIsCurrent(generation)
                    recordStartupAvatarPreparation(renderable, decoded)
                }
            } else {
                null
            },
    )

/** The bounded shortlist of top-bar identities rendered on the switched account's first frame. */
private fun WhiteNoiseAppState.switchTopBarIds(
    accountRef: String,
    plan: AccountSwitchPreloadPlan,
): List<String> {
    if (!plan.includeTopBarProfileSeeds) return emptyList()
    return accountSwitchProfileSeedIds(
        directPeerIds = emptyList(),
        accounts = accounts,
        targetAccountRef = accountRef,
        includeTargetSelf = !plan.includePresentationSeeds,
    )
}

/** Keeps the picker shortlist and its freshness checks together even when the account list changes. */
private class PickerRead(
    val ids: List<String>,
    val revisions: Map<String, ProfileAccountRevision>,
    val profiles: Deferred<List<AccountSwitchProfileSeed>>,
)

/** Capture the revision before starting each read so a concurrent profile save wins at publication. */
private fun WhiteNoiseAppState.startPickerRead(
    scope: CoroutineScope,
    ids: List<String>,
): PickerRead {
    val revisions = ids.associateBy({ it.lowercase(Locale.ROOT) }, ::profileAccountRevisionForCompose)
    val profiles =
        if (ids.isEmpty()) {
            CompletableDeferred(emptyList<AccountSwitchProfileSeed>())
        } else {
            // The profile scope owns the blocking native call on the bounded Marmot I/O dispatcher.
            // A cancelled, obsolete page may finish there, but cannot delay or publish into this switch.
            profileScope.async(Dispatchers.Default) { loadSwitchProfileSeeds(ids) }.also { read ->
                scope.coroutineContext.job.invokeOnCompletion { read.cancel() }
            }
        }
    return PickerRead(ids, revisions, profiles)
}

/** Loads the member identities for [rows] while the bounded [picker] read finishes. */
private suspend fun WhiteNoiseAppState.loadAccountSwitchPresentationSeeds(
    accountRef: String,
    generation: Long,
    rows: List<ChatListRowFfi>,
    plan: AccountSwitchPreloadPlan,
    picker: PickerRead,
): AccountSwitchPresentationSeeds =
    coroutineScope {
        val activeAccountIdHex = accounts.firstOrNull { it.label == accountRef }?.accountIdHex
        if (!plan.includePresentationSeeds) {
            recordAccountSwitchPreloadStage(accountRef, "member-derived-local-deferred", rows.size)
            // Off the main thread, and dropped wholesale if a later switch wins.
            val topBarProfiles = picker.profiles.await()
            ensureAccountSwitchRequestIsCurrent(generation)
            recordAccountSwitchPreloadStage(accountRef, "top-bar-profiles-ready", rows.size)
            return@coroutineScope AccountSwitchPresentationSeeds(activeAccountIdHex, emptyList(), topBarProfiles)
        }
        // Overlap bounded top-bar reads with the identity-critical member page.
        val topBarProfilesDeferred = picker.profiles
        val memberIds = loadAccountSwitchMemberIds(accountRef, rows)
        ensureAccountSwitchRequestIsCurrent(generation)
        recordAccountSwitchPreloadStage(
            accountRef,
            accountSwitchMemberStage(rows, memberIds),
            rows.size,
        )
        val directPeerProfileIds = accountSwitchDirectPeerProfileIds(rows, memberIds, activeAccountIdHex)
        val topBarKeys = picker.revisions.keys
        val directProfiles =
            loadSwitchProfileSeeds(
                directPeerProfileIds.filterNot { it.lowercase(Locale.ROOT) in topBarKeys },
            )
        ensureAccountSwitchRequestIsCurrent(generation)
        val topBarProfiles = topBarProfilesDeferred.await()
        ensureAccountSwitchRequestIsCurrent(generation)
        recordAccountSwitchPreloadStage(accountRef, "persisted-profiles-ready", rows.size)
        AccountSwitchPresentationSeeds(
            activeAccountIdHex = activeAccountIdHex,
            memberIds = memberIds,
            profiles = (directProfiles + topBarProfiles).distinctBy { it.accountIdHex.lowercase(Locale.ROOT) },
        )
    }

private suspend fun WhiteNoiseAppState.loadAccountSwitchMemberIds(
    accountRef: String,
    rows: List<ChatListRowFfi>,
): List<AppGroupMemberIdsFfi> {
    val identityGroupIds = accountSwitchFirstFrameMemberGroupIds(rows)
    if (identityGroupIds.isEmpty()) return emptyList()
    return runCatchingCancellable {
        loadGroupMemberIdsPages(identityGroupIds) { page ->
            marmotIo(MarmotTraceSection.MEMBER_IDS_READ) { groupMemberIdsPage(accountRef, page) }
        }
    }.onFailure { error ->
        appStateDebug(error) {
            "account-switch local member projection failed: ${error.readableMessage()}"
        }
    }.getOrDefault(emptyList())
}

internal suspend fun WhiteNoiseAppState.loadSwitchProfileSeeds(ids: List<String>): List<AccountSwitchProfileSeed> =
    if (profileReader != null || profileDisplayNameReader != null) {
        // Existing injected single-identity readers retain their fixture contract.
        coroutineScope {
            val gate = Semaphore(WhiteNoiseAppState.PROFILE_PRESENTATION_WARM_FANOUT)
            ids
                .map { id -> async { gate.withPermit { loadAccountSwitchProfileSeed(id) } } }
                .awaitAll()
        }
    } else {
        loadAccountSwitchIdentityPages(ids) { page ->
            marmotIo(MarmotTraceSection.PROFILE_READ) { cachedIdentityProjections(page) }
        }
    }

internal fun WhiteNoiseAppState.stageAccountSwitchLocalSnapshot(
    label: String,
    switchingAccounts: Boolean,
    requestGeneration: Long,
    localSnapshot: AccountSwitchLocalSnapshot?,
) {
    if (localSnapshot != null) {
        // The target account's local SQLite rows are authoritative at the
        // same generation boundary as the first target composition. Replace
        // a stale/unknown picker value before activeAccountRef changes.
        accountUnreadStore.updateValue(label) {
            accountUnreadValueFromRows(
                rows = localSnapshot.rows,
                activeAccountIdHex = localSnapshot.activeAccountIdHex,
            )
        }
        localSnapshot.profiles.forEach(::applyAccountSwitchProfileSeed)
        localSnapshot.previewMentionAccountIds.forEach { (reference, accountIdHex) ->
            profiles.publishNostrEntityAccountId(reference, accountIdHex)
        }
        accountSwitchHandoff.publish(requestGeneration, localSnapshot)
    } else if (switchingAccounts) {
        // A failed or intentionally deferred local snapshot cannot certify
        // the previous aggregate. Retain it for reconciliation, but stop
        // presenting it as current on the target account's first frame.
        accountUnreadStore.markUnknown(label)
    }
}
