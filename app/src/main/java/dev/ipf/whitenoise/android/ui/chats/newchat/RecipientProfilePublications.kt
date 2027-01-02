package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshots.SnapshotStateList
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

internal data class RecipientProfilePublications(
    val presentations: Map<String, ProfilePresentation>,
    val selectedProfiles: Map<String, UserProfileMetadataFfi>,
)

/** Retains this visit's suggested and selected recipients across eviction from the shared profile cache. */
@Composable
internal fun rememberRecipientProfileUpdates(
    appState: WhiteNoiseAppState,
    candidates: List<RecipientSearch.Candidate>,
    selectedIds: Set<String>,
    selection: SnapshotStateList<RecipientSearch.Candidate>?,
): RecipientProfilePublications {
    val account = appState.activeAccountRef
    val runtime = appState.runtimeGeneration
    val epoch = appState.profiles.revisions.epoch
    val owns = appState.ownsRecipientPicker(account, runtime)
    val updates = remember(appState, account, runtime, epoch, owns) { mutableStateMapOf<String, ProfilePresentation>() }
    val selectedProfiles = remember(updates) { mutableStateMapOf<String, UserProfileMetadataFfi>() }
    val idSet = remember(candidates, selectedIds) { candidates.mapTo(selectedIds.toMutableSet()) { it.accountIdHex } }
    val currentIds = rememberUpdatedState(idSet)
    val currentSelectedIds = rememberUpdatedState(selectedIds)
    val currentSelection = rememberUpdatedState(selection)

    fun stillOwnsVisit() = appState.ownsRecipientPicker(account, runtime) && appState.profiles.revisions.epoch == epoch

    LaunchedEffect(updates, idSet, selectedIds) {
        updates.keys.retainAll(idSet)
        selectedProfiles.keys.retainAll(selectedIds)
        if (owns && stillOwnsVisit()) {
            appState.seedSelectedPresentations(selectedIds, updates)
            for (id in selectedIds) {
                val presentation = appState.profiles.cachedPresentation(id)
                appState.recordSelectedProfile(id, presentation, selectedProfiles, currentSelection.value)
            }
        }
    }
    DisposableEffect(updates, owns) {
        val stop =
            if (owns) {
                appState.profiles.observePublications { id, profile ->
                    val eligible = id in currentIds.value && profile != ProfilePresentation.Empty
                    if (eligible && stillOwnsVisit()) {
                        updates[id] = profile.withRetainedAvatar(updates[id])
                        if (id in currentSelectedIds.value) {
                            appState.recordSelectedProfile(id, profile, selectedProfiles, currentSelection.value)
                        }
                    }
                }
            } else {
                null
            }
        onDispose { stop?.invoke() }
    }
    return RecipientProfilePublications(updates.toMap(), selectedProfiles.toMap())
}

/** Keeps the selected claims current even if the cached profile is later cleared or evicted. */
private fun WhiteNoiseAppState.recordSelectedProfile(
    id: String,
    presentation: ProfilePresentation?,
    published: MutableMap<String, UserProfileMetadataFfi>,
    selection: SnapshotStateList<RecipientSearch.Candidate>?,
) {
    val profile =
        profiles.cachedUserProfile(id)
            ?: presentation?.displayName?.let { name ->
                val previous = published[id] ?: selection?.firstOrNull { it.accountIdHex == id }?.searchProfile
                previous.withPublishedName(name)
            }
            ?: return
    published[id] = profile
    selection?.recordSelectionProfile(id, profile)
}

/** Commits each observed change to the active selection so a later clear cannot revive directory claims. */
private fun SnapshotStateList<RecipientSearch.Candidate>.recordSelectionProfile(
    id: String,
    profile: UserProfileMetadataFfi,
) {
    val index = indexOfFirst { it.accountIdHex == id }
    if (index < 0) return
    val previous = this[index]
    val updated = previous.withObservedClaims(profile)
    if (updated != previous) this[index] = updated
}

/** A name-only read updates the name without discarding other locally published fields already seen here. */
private fun UserProfileMetadataFfi?.withPublishedName(name: String): UserProfileMetadataFfi =
    this?.copy(name = null, displayName = name)
        ?: UserProfileMetadataFfi(
            name = null,
            displayName = name,
            about = null,
            picture = null,
            nip05 = null,
            lud16 = null,
        )

/** Retains a warm selection's current picture data without starting any profile reads. */
private fun WhiteNoiseAppState.seedSelectedPresentations(
    selectedIds: Set<String>,
    updates: MutableMap<String, ProfilePresentation>,
) {
    for (id in selectedIds) {
        if (id in updates) continue
        profiles.cachedPresentation(id)?.let { updates[id] = it }
    }
}

/** A name-only publication after eviction preserves any earlier authoritative picture or removal for this visit. */
private fun ProfilePresentation.withRetainedAvatar(previous: ProfilePresentation?): ProfilePresentation =
    if (previous != null && avatarUrl == null && !avatarExplicitlyAbsent) {
        copy(avatarUrl = previous.avatarUrl, avatarExplicitlyAbsent = previous.avatarExplicitlyAbsent)
    } else {
        this
    }
