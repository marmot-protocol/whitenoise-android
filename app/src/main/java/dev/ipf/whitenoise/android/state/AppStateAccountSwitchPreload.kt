package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberIdsFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
        val plan = accountSwitchPreloadPlan(switchingAccounts, wanted, request.preloadPolicy)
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
        coroutineScope {
            // The picker identities depend only on the account list. Start their bounded read
            // alongside the target rows and discard it if the visible accounts change.
            val topBarIds = if (plan.includePresentationSeeds) emptyList() else switchTopBarIds(accountRef, plan)
            val revisions = topBarIds.associateBy({ it.lowercase(Locale.ROOT) }, ::profileAccountRevisionForCompose)
            val topBarProfiles =
                if (topBarIds.isEmpty()) null else async { loadSwitchProfileSeeds(topBarIds) }
            val prefetched =
                if (plan.startupRestoration) awaitStartupChatListPrefetch(accountRef) else null
            val presentedRows =
                prefetched ?: marmotIo(MarmotTraceSection.CHAT_LIST_READ) {
                    presentedChatList(accountRef, includeArchived = true)
                }.rows
            ensureAccountSwitchRequestIsCurrent(generation)
            val rows = presentedRows.map { it.row }
            recordAccountSwitchPreloadStage(accountRef, "cached-chat-rows-ready", rows.size)
            val avatarsDeferred =
                async { prewarmSwitchAvatars(accountRef, presentedRows, generation, plan, prefetched == null) }
            val currentIds = switchTopBarIds(accountRef, plan)
            val reusable = topBarProfiles?.takeIf { topBarIds == currentIds }
            if (reusable == null) topBarProfiles?.cancel()
            val presentation =
                loadAccountSwitchPresentationSeeds(
                    accountRef,
                    generation,
                    rows,
                    plan,
                    currentIds,
                    reusable,
                )
            val firstFrameAvatars = avatarsDeferred.await()
            ensureAccountSwitchRequestIsCurrent(generation)

            AccountSwitchLocalSnapshot(
                accountRef = accountRef,
                activeAccountIdHex = presentation.activeAccountIdHex,
                rows = rows,
                groups = emptyList(),
                memberIds = presentation.memberIds,
                profiles = presentation.profiles,
                presentedRows = presentedRows,
                firstFrameAvatars = firstFrameAvatars,
                pickerRevisions = if (reusable != null) revisions else emptyMap(),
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

private suspend fun WhiteNoiseAppState.prewarmSwitchAvatars(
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

/** The bounded shortlist of other-account identities the top-bar picker renders. */
private fun WhiteNoiseAppState.switchTopBarIds(
    accountRef: String,
    plan: AccountSwitchPreloadPlan,
): List<String> =
    if (plan.includeTopBarProfileSeeds) accountSwitchProfileSeedIds(emptyList(), accounts, accountRef) else emptyList()

/**
 * Loads the member and top-bar identity seeds for [rows]. A [prefetchedProfiles] read is reused
 * only when it was started for the same [topBarProfileIds] shortlist.
 */
private suspend fun WhiteNoiseAppState.loadAccountSwitchPresentationSeeds(
    accountRef: String,
    generation: Long,
    rows: List<ChatListRowFfi>,
    plan: AccountSwitchPreloadPlan,
    topBarProfileIds: List<String>,
    prefetchedProfiles: Deferred<List<AccountSwitchProfileSeed>>?,
): AccountSwitchPresentationSeeds =
    coroutineScope {
        val activeAccountIdHex = accounts.firstOrNull { it.label == accountRef }?.accountIdHex
        if (!plan.includePresentationSeeds) {
            recordAccountSwitchPreloadStage(accountRef, "member-derived-local-deferred", rows.size)
            // Off the main thread, and dropped wholesale if a later switch wins.
            val topBarProfiles = prefetchedProfiles?.await() ?: loadSwitchProfileSeeds(topBarProfileIds)
            ensureAccountSwitchRequestIsCurrent(generation)
            recordAccountSwitchPreloadStage(accountRef, "top-bar-profiles-ready", rows.size)
            return@coroutineScope AccountSwitchPresentationSeeds(activeAccountIdHex, emptyList(), topBarProfiles)
        }
        // Overlap bounded top-bar reads with the identity-critical member page.
        val topBarProfilesDeferred = async { loadSwitchProfileSeeds(topBarProfileIds) }
        val memberIds = loadAccountSwitchMemberIds(accountRef, rows)
        ensureAccountSwitchRequestIsCurrent(generation)
        recordAccountSwitchPreloadStage(
            accountRef,
            accountSwitchMemberStage(rows, memberIds),
            rows.size,
        )
        val directPeerProfileIds = accountSwitchDirectPeerProfileIds(rows, memberIds, activeAccountIdHex)
        val topBarKeys = topBarProfileIds.mapTo(mutableSetOf()) { it.lowercase(Locale.ROOT) }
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

private suspend fun WhiteNoiseAppState.loadSwitchProfileSeeds(ids: List<String>): List<AccountSwitchProfileSeed> =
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

/** The prepared snapshot, with picker profiles refreshed for edits that landed during activation. */
internal fun WhiteNoiseAppState.latestPickerSnapshot(prepared: PreparedAccountSessionActivation) =
    prepared.snapshot?.let(::latestPickerProfiles)

/** An authoritative profile edit can land while rows, avatars or shortcut removal are pending. */
internal fun WhiteNoiseAppState.latestPickerProfiles(snapshot: AccountSwitchLocalSnapshot): AccountSwitchLocalSnapshot {
    val revisions = snapshot.pickerRevisions
    if (revisions.isEmpty() || revisions.all { (id, revision) -> profileAccountRevisionForCompose(id) == revision }) {
        return snapshot
    }
    val profiles =
        snapshot.profiles.map { seed ->
            val id = seed.accountIdHex
            val revision = revisions[id.lowercase(Locale.ROOT)]
            val changed = revision != null && profileAccountRevisionForCompose(id) != revision
            val newer = if (changed) userProfileCached(id) else null
            newer?.let { accountSwitchProfileSeed(id, it, null) } ?: seed
        }
    return snapshot.copy(profiles = profiles)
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
        accountSwitchHandoff.publish(requestGeneration, localSnapshot)
    } else if (switchingAccounts) {
        // A failed or intentionally deferred local snapshot cannot certify
        // the previous aggregate. Retain it for reconciliation, but stop
        // presenting it as current on the target account's first frame.
        accountUnreadStore.markUnknown(label)
    }
}
