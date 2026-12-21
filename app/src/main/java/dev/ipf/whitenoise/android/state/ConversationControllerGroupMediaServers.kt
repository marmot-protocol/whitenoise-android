package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R

/**
 * Replaces this group's encrypted-media blob endpoints in one admin commit.
 * Preserves every entry's `locatorKind` end-to-end, guards optimistic updates against account,
 * runtime, group, and subscription-authority races, and maps MDK policy refusals without exposing
 * raw diagnostic details.
 */
suspend fun ConversationController.replaceGroupMediaServers(endpoints: List<AppBlobEndpointFfi>): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        val account = conversationAccountRef ?: return@withMutationLockResult false
        val runtimeGenerationBefore = conversationRuntimeGeneration
        val groupIdHex = group.groupIdHex
        val authorityEpochBefore = mutationPresentation.groupAuthorityEpoch
        val submitted = endpoints.map { AppBlobEndpointFfi(it.locatorKind, it.baseUrl) }
        runCatchingCancellable {
            appState.withGroupCommitLock(account, groupIdHex) {
                appState.runGroupChange(
                    account,
                    groupIdHex,
                    actionLabel = R.string.group_media_servers,
                ) {
                    appState.marmotIo {
                        replaceEncryptedMediaBlobEndpoints(account, groupIdHex, submitted)
                    }
                }
            }
            val ownsCurrentConversation =
                appState.activeAccountRef == account &&
                    conversationAccountRef == account &&
                    appState.runtimeGeneration == runtimeGenerationBefore &&
                    conversationRuntimeGeneration == runtimeGenerationBefore &&
                    group.groupIdHex == groupIdHex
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
