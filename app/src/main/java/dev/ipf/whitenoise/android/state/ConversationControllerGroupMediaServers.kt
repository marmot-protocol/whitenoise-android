package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R

/**
 * Replaces this group's encrypted-media blob endpoints in one admin commit.
 * Preserves every entry's `locatorKind` end-to-end, guards both admission and optimistic updates
 * against account, runtime, group, controller teardown, and subscription-authority races, and maps
 * MDK policy refusals without exposing raw diagnostic details.
 */
suspend fun ConversationController.replaceGroupMediaServers(endpoints: List<AppBlobEndpointFfi>): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        val account = conversationAccountRef ?: return@withMutationLockResult false
        val runtimeGenerationBefore = conversationRuntimeGeneration
        val groupIdHex = group.groupIdHex
        val authorityEpochBefore = mutationPresentation.groupAuthorityEpoch
        val submitted = endpoints.map { AppBlobEndpointFfi(it.locatorKind, it.baseUrl) }
        val isCurrentOwner: () -> Boolean = {
            ownsMediaServerMutation(account, runtimeGenerationBefore, groupIdHex)
        }
        runCatchingCancellable {
            val committed =
                appState.withGroupCommitLock(account, groupIdHex) {
                    // Queuing behind another commit can outlive this conversation or account.
                    if (!isCurrentOwner()) return@withGroupCommitLock false
                    appState.runGroupChange(
                        account,
                        groupIdHex,
                        stillWanted = isCurrentOwner,
                        actionLabel = R.string.group_media_servers,
                    ) {
                        // A retry the user continued past must reach MDK, or its acknowledgement outlives it.
                        val admitted = isAdmittedGroupChange()
                        appState.marmotIo {
                            if (!admitted && !isCurrentOwner()) {
                                false
                            } else {
                                replaceEncryptedMediaBlobEndpoints(account, groupIdHex, submitted)
                                true
                            }
                        }
                    }
                }
            val ownsCurrentConversation = committed && isCurrentOwner()
            if (ownsCurrentConversation && mutationPresentation.groupAuthorityEpoch == authorityEpochBefore) {
                val allowedKinds = submitted.map(AppBlobEndpointFfi::locatorKind).distinct()
                group =
                    group.copy(
                        encryptedMedia =
                            group.encryptedMedia.copy(
                                allowedLocatorKinds = allowedKinds,
                                defaultBlobEndpoints = submitted,
                            ),
                    )
            }
            ownsCurrentConversation
        }.onFailure { error ->
            val detail =
                if (error is MarmotKitException.InvalidMediaReference) {
                    AppText.Resource(R.string.group_media_servers_refused)
                } else {
                    AppText.Resource(R.string.error_try_again)
                }
            recordMutationFailure(
                R.string.toast_couldnt_update_group_media_servers,
                "GROUP_MEDIA_SERVERS_UPDATE",
                error,
                detail,
            )
        }.getOrDefault(false)
    }

/** True while this controller still owns the captured account, runtime generation, group, and presentation. */
private fun ConversationController.ownsMediaServerMutation(
    account: String,
    runtimeGenerationBefore: Int,
    groupIdHex: String,
): Boolean =
    when {
        appState.activeAccountRef != account || conversationAccountRef != account -> false
        appState.runtimeGeneration != runtimeGenerationBefore -> false
        conversationRuntimeGeneration != runtimeGenerationBefore -> false
        group.groupIdHex != groupIdHex -> false
        else -> mutationPresentation.ownsCurrentPresentation()
    }
