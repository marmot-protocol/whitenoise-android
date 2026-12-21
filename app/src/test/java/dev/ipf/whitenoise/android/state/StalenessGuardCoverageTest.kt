package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.chatsControllerFiles
import dev.ipf.whitenoise.android.chatsControllerSource
import dev.ipf.whitenoise.android.conversationControllerFiles
import dev.ipf.whitenoise.android.conversationControllerSource
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.notificationDeliveryControllerFiles
import dev.ipf.whitenoise.android.notificationDeliveryControllerSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StalenessGuardCoverageTest {
    /** Keeps the audited atomic guard as the only owner of latest-wins counters. */
    @Test
    fun latestWinsStateUsesTheSharedPrimitive() {
        val sources = productionSources()
        val joined = sources.values.joinToString("\n")
        listOf(
            "NotificationPostEpoch",
            "GroupRosterRefreshGeneration",
            "StartupUnreadRevisionGuard",
        ).forEach { legacyType ->
            assertFalse("legacy staleness primitive must stay deleted: $legacyType", legacyType in joined)
        }
        val migratedOwners =
            mapOf(
                "AppState.kt" to
                    listOf(
                        "accountListLifetime",
                        "profileCacheLifetime",
                        "mediaUploadSessionLifetime",
                        "notificationRuntimeRecovery",
                        "notificationPostEpoch",
                    ),
                "MessageForwarding.kt" to listOf("dismissals"),
                "ChatsController.kt" to
                    listOf("bindLifetime", "memberCacheLifetime"),
                "ConversationController.kt" to
                    listOf(
                        "memberRosterRefreshGeneration",
                        "timelineWindowGeneration",
                        "managementStateLifetime",
                        "groupRecoveryLifetime",
                    ),
                "AccountUnreadStore.kt" to listOf("refreshes"),
                "AttachmentOpenCoordinator.kt" to listOf("dispatchLifetimes", "userActions"),
                "AttachmentTransferCoordinator.kt" to listOf("terminalLifetimes", "refreshLifetimes"),
                "ConversationInitialPresentationWarm.kt" to listOf("preparations"),
                "ConversationCardPostSynchronizer.kt" to listOf("dismissals", "shows"),
                "TtsPaceTracker.kt" to listOf("engineQueueLifetime"),
                "MessageDraftLocks.kt" to listOf("lifetimes"),
            )
        migratedOwners.forEach { (fileName, owners) ->
            val source = sources.getValue(fileName)
            owners.forEach { owner ->
                assertTrue("$fileName must route $owner through StalenessGuard", owner in source)
            }
        }
        assertTrue(
            "the guard must state its one atomic concurrency posture",
            "AtomicLong" in sources.getValue("StalenessGuard.kt") &&
                "publicationLock" in sources.getValue("StalenessGuard.kt"),
        )
    }

    /** Pins every audited suspend-then-publish boundary to a guard or a reasoned exemption. */
    @Suppress("LongMethod") // Keep guarded paths beside their complete per-entry exemption audit.
    @Test
    fun awaitThenPublishPathsAreGuardedOrExplicitlyExempt() {
        val appState = productionSource("AppState.kt")
        val profilePresentations = productionSource("AppProfilePresentations.kt")
        val launcherShortcuts = productionSource("AppLauncherShortcuts.kt")
        val contactDetails = productionSource("AppContactDetails.kt")
        val identityImport = productionSource("AppIdentityImport.kt")
        val notificationContent = productionSource("AppStateNotificationContent.kt")
        val notificationDelivery = productionSource("NotificationDeliveryController.kt")
        val chats = productionSource("ChatsController.kt")
        val memberFetches = productionSource("ChatsControllerMemberFetches.kt")
        val conversation = productionSource("ConversationController.kt")
        val nativePushFallback = productionSource("NativePushFallbackRuntime.kt")
        val directChatResolution = productionSource("DirectChatResolution.kt")
        val timelineSession = productionSource("ConversationTimelineSession.kt")
        val groupRecovery = productionSource("ConversationControllerGroupRecovery.kt")
        val mutationPresentation = productionSource("ConversationMutationPresentation.kt")
        val guardedPaths =
            mapOf(
                // Sign-out push cleanup is admitted only after both push locks and a still-owned sign-out check.
                "AppState.kt:finishRevokedAccountSignOut" to
                    listOf(
                        "nativePushSyncMutex.lock()",
                        "accountSwitchHandoff.isCurrent(selectionEpoch)",
                        "accountSession.retireSelectionsForSignOut()",
                    ),
                "NotificationDeliveryController.kt:drainPendingPushDisables" to
                    listOf("runtime.marmot.setNativePushEnabled", "marmotRuntime !== runtime"),
                "AppStateAccountUnread.kt:refreshAccountUnreadCounts" to
                    listOf("accountListLifetime.capture", "accountListLifetime.isCurrent"),
                "AppState.kt:refreshAccountSnapshot" to
                    listOf("accountListLifetime.advance", "accountListLifetime.runIfCurrent"),
                "AppState.kt:refreshLocalNotificationSettings" to
                    listOf(
                        "accountSwitchHandoff.capture()",
                        "accountSwitchHandoff.isCurrent(activationGeneration)",
                        "activeAccountRef == account",
                        "runtimeGeneration == requestRuntimeGeneration",
                        "localNotificationSettings = settings",
                    ),
                "AppState.kt:startDeferredStartupUnreadRefresh" to
                    listOf("accountListLifetime.isCurrent", "stillCurrent = accountListIsCurrent"),
                "AppLauncherShortcuts.kt:refreshPinnedConversationPresentation" to
                    listOf("isPublicationCurrent(publicationGeneration)", "runtimeGeneration == runtime"),
                "AppProfilePresentations.kt:refreshProfile" to
                    listOf("profileCacheLifetime.capture", "profileCacheLifetime.isCurrent"),
                "AppProfilePresentations.kt:materializeProfileLocally" to
                    listOf("profileCacheLifetime.capture", "profileCacheLifetime.isCurrent"),
                "AppStateNotificationContent.kt:processNotificationUpdate" to
                    listOf(
                        "notificationPostEpoch.capture",
                        "resolveNotificationFirstPost",
                        "postEpoch,",
                        "postInitialNotificationUpdate",
                    ),
                "AppStateNotificationContent.kt:resolveNotificationFirstPost" to
                    listOf("postEpoch: Long", "epoch = postEpoch"),
                "NotificationDeliveryController.kt:reconcileUnavailableNativePushFallback" to
                    listOf(
                        "captureNativePushFallbackOwner",
                        "ownsNativePushFallback(owner)",
                        "nativePushFallback.reconcile",
                    ),
                "NotificationDeliveryController.kt:clearPushRegistrationForOwnerLocked" to
                    listOf("ownsNativePushFallback(owner)", "clearPending(owner.accountRef)"),
                "PushWakeRecoveryController.kt:acknowledgePendingPushWakeCatchUp" to
                    listOf("isCatchUpKeyCurrent(key)", "recordPendingPushWakeCatchUp"),
                "NotificationDeliveryController.kt:ensureNotificationRenderingEnabled" to
                    listOf("ownsNotificationDeliveryMode(owner)", "localNotificationSettings = it"),
                "NotificationDeliveryController.kt:selectFcmTransport" to
                    listOf("ownsNotificationDeliveryMode(owner)", "settleFailedFcmDelivery"),
                "NotificationDeliveryController.kt:configureNativeDeliveryForAccount" to
                    listOf("ownsNotificationDeliveryMode(owner)", "localNotificationSettings = updated"),
                "NotificationDeliveryController.kt:disableNativePushForPersistentDelivery" to
                    listOf("ownsNotificationDeliveryMode(modeOwner)", "nativePushFallback.isReady(fallbackOwner)"),
                "NotificationDeliveryController.kt:rollbackNativePushMode" to
                    listOf("ownsNotificationDeliveryMode(owner)", "localNotificationSettings = restored"),
                "NotificationDeliveryController.kt:restorePersistentPreference" to
                    listOf("ownsNotificationDeliveryMode(owner)", "backgroundConnectionEnabled = enabled"),
                "NotificationDeliveryController.kt:finishNotificationDeliveryModeTransaction" to
                    listOf("notificationDeliveryModeIntent.isCurrent", "notificationDeliveryModeIntent.runIfCurrent"),
                "NativePushFallbackRuntime.kt:reconcile" to
                    listOf("readNativePushFallbackSettings", "ownerIsCurrent", "ensurePersistentFallback"),
                "NativePushFallbackRuntime.kt:ensurePersistentFallback" to
                    listOf(
                        "requiresPersistentConnection",
                        "ensureNativePushFallbackRuntime",
                        "ownerIsCurrent",
                        "intentLifetime.isCurrent",
                    ),
                "NativePushFallbackRuntime.kt:ensureNativePushFallbackRuntime" to
                    listOf(
                        "persistBackgroundConnectionEnabled",
                        "intentIsCurrent",
                        "readiness.request",
                        "ownerIsCurrent",
                    ),
                "NativePushFallbackRuntime.kt:disableNativePushAfterFallbackReady" to
                    listOf("recordPendingRegistrationClear", "ensureActive", "ownerIsCurrent", "fallbackIsReady"),
                "ChatsController.kt:bind" to listOf("bindLifetime.advance", "bindEpoch"),
                "ChatsController.kt:departJoinedChat" to
                    listOf("if (!attempt.isCurrent()) return false", "requireDepartureRoster"),
                "ChatsControllerDeparture.kt:requireDepartureRoster" to
                    listOf(
                        "resolveAuthoritativeGroupRoster(details, activeAccountId)",
                        "details.group.groupIdHex.equals(groupIdHex, ignoreCase = true) && " +
                            "resolution.invariant == null",
                    ),
                // The captured account/bind/runtime/view owner fences both native ordering and complete UI settlement.
                "ChatListBatchActions.kt:movePinnedSelection" to
                    listOf(
                        "chatListActionIsCurrent(owner)",
                        "authoritativePinOrder(owner)",
                        "val confirmed =",
                        "applyPinState(ChatPinStateFfi(confirmed))",
                    ),
                "ChatsControllerMemberFetches.kt:schedulePendingMemberFetches" to
                    listOf("host.bindEpoch", "host.memberCacheEpoch", "host.memberCacheLifetime.isCurrent"),
                "ChatsController.kt:applyFetchedMemberSnapshot" to
                    listOf("isActiveBindEpoch(epoch)", "memberCacheLifetime.isCurrent"),
                "DirectChatResolution.kt:resolveDirectChatGroup" to
                    listOf("accountStillBound", "isActiveBindEpoch(epoch)"),
                "ConversationController.kt:refreshCurrentTimeline" to
                    listOf("timelineWindowGeneration.advance", "timelineWindowGeneration.isCurrent"),
                "ConversationController.kt:applyTimelinePage" to
                    listOf("timelineWindowGeneration.advance", "timelineWindowGeneration.isCurrent"),
                "ConversationController.kt:beginMemberRosterRefresh" to
                    listOf("accountTeardownRequested", "controllerCleared", "memberRosterRefreshGeneration.advance"),
                "ConversationController.kt:refreshMembers" to
                    listOf(
                        "beginMemberRosterRefresh",
                        "memberRosterRefreshGeneration.runIfCurrent",
                        "ownsCurrentMemberRead",
                        "readAndApplyMembers",
                    ),
                "ConversationController.kt:readAndApplyMembers" to
                    listOf("memberRosterRefreshGeneration.runIfCurrent", "ownsCurrentMemberRead"),
                "ConversationController.kt:settleMemberReadFailure" to
                    listOf("memberRosterRefreshGeneration.runIfCurrent", "ownsCurrentMemberRead"),
                "ConversationController.kt:ownsCurrentMemberRead" to
                    listOf(
                        "!controllerCleared",
                        "!accountTeardownRequested",
                        "memberRosterRefreshGeneration.isCurrent",
                        "appState.runtimeGeneration == runtimeGeneration",
                    ),
                "ConversationController.kt:performMediaUpload" to
                    listOf("appState.trackInFlightMediaUpload", "currentCoroutineContext().ensureActive()"),
                "ConversationController.kt:refreshManagementState" to
                    listOf("managementStateLifetime.advance", "managementStateLifetime.runIfCurrent"),
                "ConversationControllerGroupRecovery.kt:runGroupConvergenceEventLoop" to
                    listOf(
                        "val runtime = host.conversationRuntimeGeneration",
                        "ownsGroupRecoveryRead(account, groupId, runtime)",
                        "synchronized(host.timelineSessionLock)",
                        "if (owned) host.advanceAccountDevicesGroupRevision()",
                        "if (!invalidateEligibility()) return",
                        "watchGroupConvergenceEvents(stream, account, groupId, ::ownsStream, ::invalidateEligibility)",
                    ),
                "ConversationControllerGroupRecovery.kt:watchGroupConvergenceEvents" to
                    listOf("stream.next()", "if (!invalidateEligibility()) return", "requestGroupConvergenceRead()"),
                "ConversationControllerGroupRecovery.kt:refreshGroupRecoveryStatus" to
                    listOf("groupRecoveryLifetime.capture", "groupRecoveryLifetime.runIfCurrent"),
                "ConversationControllerGroupRecovery.kt:confirmGroupRejoin" to
                    listOf("groupRecoveryLifetime.capture", "groupRecoveryLifetime.runIfCurrent"),
                "ConversationControllerGroupRecovery.kt:dismissGroupHistoryNotices" to
                    listOf(
                        "groupRecoveryLifetime.capture",
                        "groupRecoveryLifetime.runIfCurrent",
                        "ownsGroupRecoveryGroup",
                    ),
                "ConversationControllerGroupRecovery.kt:declineGroupRejoin" to
                    listOf(
                        "groupRecoveryLifetime.capture",
                        "groupRecoveryLifetime.runIfCurrent",
                        "refreshGroupRecoveryStatus",
                    ),
            )
        guardedPaths.forEach { (path, markers) ->
            val (fileName, functionName) = path.split(':', limit = 2)
            val source =
                when (fileName) {
                    "AppState.kt" -> appState
                    "AppStateNotificationContent.kt" -> notificationContent
                    "NotificationDeliveryController.kt" -> notificationDelivery
                    "NativePushFallbackRuntime.kt" -> nativePushFallback
                    "DirectChatResolution.kt" -> directChatResolution
                    else -> productionSource(fileName)
                }
            val body = source.functionSection(functionName)
            markers.forEach { marker ->
                assertTrue("$path must retain $marker", marker in body)
            }
        }
        val departure = productionSource("ChatsControllerDeparture.kt").functionSection("departJoinedChat")
        val read = departure.indexOf("marmotIo { groupDetails(")
        val fence = departure.indexOf("if (!attempt.isCurrent()) return false")
        val resolve = departure.indexOf("requireDepartureRoster(")
        assertTrue(
            "departure must recheck the captured owner after reading roles",
            read >= 0 && read < fence && fence < resolve,
        )
        assertTrue(
            "pin movement needs its owner fence after settlement read and before projection",
            productionSource("ChatListBatchActions.kt").hasPinMoveSettlementFence(),
        )
        val permissions = productionSource("AppAttachmentPermissionRefresh.kt")
        val apply = permissions.functionSection("applyNativeAttachmentPermissions")
        val update = apply.indexOf("permissions.update(")
        val current = apply.indexOf("if (!permissions.isCurrent(revision, runtime)) return")
        val publish = apply.indexOf("onApplied()")
        assertTrue(
            "native approval needs a current revision after updating and before publication",
            update >= 0 && update < current && current < publish,
        )
        val exemptions =
            mapOf(
                // NotificationJobSlot coalesces every canceller behind one monitor-owned completion.
                "AppState.kt:cancelAndJoin" to "monitor-owned single cancellation completion",
                // BootstrapAttemptCoordinator admits only one process-owned attempt.
                "AppState.kt:bootstrap" to "single-flight bootstrap coordinator",
                // Explicit retry only changes presentation, then delegates to the same single-flight coordinator.
                "AppState.kt:retryBootstrap" to "user-owned presentation transition before single-flight bootstrap",
                // bootstrapLocked is called only by the coordinator's sole attempt.
                "AppState.kt:bootstrapLocked" to "single-flight bootstrap body",
                // BootstrapRuntimeCoordinator serializes construct/configure/start and terminal cleanup.
                "AppState.kt:startBootstrapRuntime" to "mutex-owned runtime lifecycle",
                // Identity creation is an accepted engine mutation, not a replaceable cache read.
                "AppState.kt:createIdentity" to "authoritative identity command result",
                // A successful import receipt owns its policy qualification and activation sequence.
                "AppIdentityImport.kt:activateImportedIdentity" to "authoritative imported identity command result",
                // One external-signer login completion creates and activates its own account.
                "AppIdentityImport.kt:loginWithAmber" to "authoritative identity command result",
                // Durable per-account clears are idempotent and fenced against later contact writes.
                "AppState.kt:clearContactPrivateDetailsForAccount" to "idempotent account-private clear",
                // Commits check editor/account ownership under the cleanup lock; refreshes reread current pixels.
                "AppContactDetails.kt:saveContactPrivateDetails" to
                    "serialized private command with current-state refresh",
                // Sign-out completion is an accepted destructive command whose engine result is authoritative.
                "AppState.kt:signOutActiveAccount" to "authoritative destructive command result",
                // The wipe owns a cancellation-safe lifecycle bracket and serialized native-push teardown.
                "AppState.kt:signOutAndWipeActiveAccount" to "serialized destructive lifecycle",
                // Both completion bodies run inside withRevokedPinnedTarget, retaining native command ownership.
                "AppState.kt:finishRevokedAccountSignOut" to "durably fenced authoritative sign-out completion",
                "AppState.kt:finishRevokedAccountWipe" to "durably fenced serialized native wipe completion",
                // Lifetime and both push locks are owned, so the native disable receipt is the authoritative state.
                "AppState.kt:admittedNativeSignOutLocked" to "lock-owned authoritative sign-out command result",
                "AppState.kt:signOutAfterNativeDisableLocked" to "lock-owned authoritative sign-out command result",
                // Runs inside the owned lifetime after admission; it publishes the authoritative native outcome.
                "AppState.kt:finishOwnedSignOutLocked" to "lifetime-owned authoritative sign-out completion",
                // Busy is claimed before suspension; one retry owns this instance's flag until finally releases it.
                "AppState.kt:retryPushStorageRecovery" to "single-flight push storage recovery command",
                // Existing settings snapshot refresh is outside the audited stale-counter migration inventory.
                "AppState.kt:refreshSecurityPrivacySettings" to "pre-existing settings snapshot path",
                // Account generation and selection are rechecked under the lifetime before first-run publication.
                "AppState.kt:completeStartupWithoutAccount" to "account-lifetime-owned startup route selection",
                // Setter completions are authoritative engine commands; every accepted toggle must apply.
                "NotificationDeliveryController.kt:setLocalNotificationsEnabled" to
                    "authoritative settings command result",
                // Foreground-service and preference side effects belong to every accepted toggle.
                "NotificationDeliveryController.kt:setBackgroundConnectionEnabled" to
                    "authoritative settings command result",
                // The caller holds nativePushSyncMutex and re-reads the runtime setting before caching.
                "NotificationDeliveryController.kt:syncPushForAccount" to "serialized sync with authoritative re-read",
                // Enable/disable is an authoritative command and rollback is transactionally explicit.
                "NotificationDeliveryController.kt:setNativePushEnabled" to
                    "authoritative settings command with rollback",
                // The caller rechecks ownership under the lifetime and delivery-mode locks before this body runs.
                "NotificationDeliveryController.kt:setNativePushEnabledLocked" to
                    "lock-owned authoritative settings command with rollback",
                // The durable attempted flag makes this a one-shot orchestration, not a refresh race.
                "AppState.kt:enableDefaultNotificationsIfReady" to "durable one-shot orchestration",
                // Follow/unfollow is an accepted server mutation; the revision only notifies Compose afterward.
                "AppState.kt:setProfileFollowing" to "authoritative relationship command result",
                // Search returns a value to its caller and does not publish shared controller state.
                "ChatsController.kt:searchOneChat" to "pure returned search result",
                // Both leave entry points serialize the engine mutation through the group commit lock.
                "ChatsController.kt:runChatListDeparture" to "serialized authoritative group mutation",
                "ConversationController.kt:leaveGroup" to "serialized authoritative group mutation",
                // One subscription attempt owns its handles and consults account teardown under a monitor.
                "ConversationController.kt:runConversationSubscriptionIteration" to
                    "attempt-owned subscription state machine",
                // One admitted timeline subscription consumes and publishes its ordered windows serially.
                "ConversationController.kt:runTimelineSubscriptionPipeline" to
                    "single-owner ordered subscription pipeline",
                // One admitted group-state subscription publishes updates serially under teardown check.
                "ConversationController.kt:runGroupStateSubscriptionLoop" to
                    "single-owner ordered group-state subscription loop",
                // Runs only inside bind()'s active attempt and checks isActiveBindEpoch(epoch) per event.
                "ChatsController.kt:receiveLiveGroupUpdates" to
                    "bind-epoch-checked live group stream consumer",
                // The paging mutex serializes the transfer. The monitor rechecks the handle, page and retirement.
                "ConversationTimelineSession.kt:adoptWiderInitialTimeline" to
                    "identity-checked startup handle transfer",
                // Handle identity is compared under the subscription monitor before clearing.
                "ConversationTimelineSession.kt:closeTimeline" to "identity-checked handle teardown",
                // Delete rollback is conditional on its optimistic tombstone and the commit is group-serialized.
                "ConversationController.kt:deleteMessageResult" to
                    "serialized optimistic command with conditional rollback",
                // Retry resumes one retained optimistic mutation; media retries also recheck the account session.
                "ConversationController.kt:retryFailedSend" to "retained optimistic command ownership",
                // Sends retain identity across routes; locked admission and caller tokens settle them.
                "ConversationController.kt:send" to "serialized authoritative send with token-bound reconciliation",
                // The conversation mutation mutex serializes decline and its local projection update.
                "ConversationController.kt:declineInvite" to "conversation mutation mutex",
                // Both archive entry points serialize commits and reconcile by optimistic-intent identity.
                "ChatsController.kt:setArchived" to "serialized command with identity reconciliation",
                "ConversationController.kt:setArchived" to "serialized command with identity reconciliation",
                // The conversation mutation mutex serializes this group profile command.
                "ConversationController.kt:updateGroupAvatarUrl" to "conversation mutation mutex",
                // The conversation mutation mutex serializes group media-server commits with owner/epoch checks.
                "ConversationController.kt:replaceGroupMediaServers" to "conversation mutation mutex",
                // The conversation mutation mutex serializes public/encrypted image replacement.
                "ConversationController.kt:updateGroupImage" to "conversation mutation mutex",
                // Runs inside updateGroupImage's mutation mutex. Native entry rechecks the captured viewer owner.
                "ConversationController.kt:commitGroupImageMutation" to
                    "serialized group command with captured owner checks",
                // Retention update and its timeline refresh are one serialized group mutation.
                "ConversationController.kt:updateMessageRetention" to "conversation mutation mutex",
                // Export returns a temporary file and does not publish controller state.
                "ConversationController.kt:exportConversationTranscriptFile" to "pure returned export result",
                // MDK advances read state monotonically and rollback only restores the matching read request.
                "ConversationController.kt:submitVisibleReadUpTo" to
                    "monotonic engine cursor with conditional rollback",
                // Runs under cancelBlockedLeave's mutation lock and the group commit lock, rechecking the owner first.
                "ConversationController.kt:cancelNativeBlockedLeave" to
                    "serialized group command with captured owner checks",
                // One in-flight discard per message, its cache purge is account-keyed and notices recheck the owner.
                "ConversationController.kt:applyDiscardOutcome" to
                    "single-flight discard command result with captured owner checks",
            )
        assertTrue(
            "every exemption must explain why no latest-wins guard is required",
            exemptions.values.all { it.isNotBlank() },
        )
        val guardedNames = guardedPaths.keys
        val candidates =
            asyncPublicationCandidates("AppState.kt", appState) +
                asyncPublicationCandidates("AppProfilePresentations.kt", profilePresentations) +
                asyncPublicationCandidates("AppLauncherShortcuts.kt", launcherShortcuts) +
                asyncPublicationCandidates("AppContactDetails.kt", contactDetails) +
                asyncPublicationCandidates("AppIdentityImport.kt", identityImport) +
                asyncPublicationCandidates(
                    "AppStateNotificationContent.kt",
                    appState,
                    notificationContent.functionSections(indentation = ""),
                ) +
                asyncPublicationCandidates(
                    "NotificationDeliveryController.kt",
                    notificationDelivery,
                    controllerFunctionSections(notificationDeliveryControllerFiles()),
                ) +
                asyncPublicationCandidates(
                    "ChatsController.kt",
                    chats,
                    controllerFunctionSections(chatsControllerFiles()),
                ) +
                asyncPublicationCandidates("ChatsControllerMemberFetches.kt", memberFetches) +
                asyncPublicationCandidates(
                    "ConversationController.kt",
                    conversation,
                    controllerFunctionSections(conversationControllerFiles()),
                ) +
                asyncPublicationCandidates("ConversationControllerGroupRecovery.kt", groupRecovery) +
                asyncPublicationCandidates("DirectChatResolution.kt", directChatResolution) +
                asyncPublicationCandidates("ConversationTimelineSession.kt", timelineSession) +
                asyncPublicationCandidates("ConversationMutationPresentation.kt", mutationPresentation)
        val unclassified = candidates - guardedNames - exemptions.keys
        assertTrue(
            "suspend-then-publish paths need a StalenessGuard or a commented exemption: $unclassified",
            unclassified.isEmpty(),
        )
    }

    /** Requires every retained generation-like field to explain why it is not a guard owner. */
    @Test
    fun retainedCountersDocumentTheirDifferentConcern() {
        val requiredExemptions =
            mapOf(
                "AppState.kt" to
                    listOf(
                        "mediaCacheRevisionState",
                        "relationshipRevision",
                        "runtimeGeneration",
                        "attachmentDownloadPolicyRevision",
                        "draftHydrationRevision",
                        "notificationDrainSequence",
                    ),
                "AppContactDetails.kt" to listOf("contactNicknameRevision"),
                "TransientNotices.kt" to listOf("transientNoticeSequence"),
                "ProfilePresentationNames.kt" to
                    listOf("global", "profileAccountRevisionEpoch", "profileAccountRevisionSequence"),
                "ChatsController.kt" to
                    listOf(
                        "retryGeneration",
                        "materializedGroupsRevision",
                        "forwardTargetsRevision",
                        "memberSnapshotsRevision",
                        "nextActivitySequence",
                    ),
                "ConversationController.kt" to listOf("retryGeneration"),
                "ConversationTimelineSession.kt" to listOf("lastStartedGeneration"),
                "TtsPlaybackQueue.kt" to
                    listOf("messageProgressGeneration", "edgeRequestGeneration", "parkedTerminalGeneration"),
                "NotificationStreamForegroundService.kt" to
                    listOf("pendingPushWakeGeneration", "completedPushWakeGeneration"),
                "NativePushFallbackRuntime.kt" to listOf("sequence"),
                "AvatarImageLoader.kt" to listOf("preWarmQueuedGeneration"),
                "AccountUnreadStore.kt" to listOf("revision"),
            )
        requiredExemptions.forEach { (fileName, fields) ->
            val source = productionSource(fileName)
            val lines = source.lineSequence().toList()
            fields.forEach { field ->
                val privateDeclaration = Regex("""\bprivate\s+(?:var|val)\s+${Regex.escape(field)}\b""")
                val anyDeclaration = Regex("""\b(?:var|val)\s+${Regex.escape(field)}\b""")
                val declaration =
                    lines
                        .indexOfFirst(privateDeclaration::containsMatchIn)
                        .takeIf { it >= 0 }
                        ?: lines.indexOfFirst(anyDeclaration::containsMatchIn)
                assertTrue("missing retained field $fileName:$field", declaration >= 0)
                val context = lines.subList((declaration - 3).coerceAtLeast(0), declaration + 1)
                assertTrue(
                    "$fileName:$field needs a nearby staleness-exempt reason",
                    context.any { "staleness-exempt:" in it },
                )
            }
        }
    }

    /** Keeps extracted top-level helper checks inside their own declaration boundary. */
    @Test
    fun topLevelGuardWindowsDoNotBorrowFromTheNextHelper() {
        val source =
            """
            internal suspend fun firstHelper() {
                persistBackgroundConnectionEnabled()
            }
            internal suspend fun nextHelper() {
                ownerIsCurrent()
            }
            """.trimIndent()
        val first = source.functionSection("firstHelper")
        assertTrue("the helper must retain its own persistence boundary", "persistBackgroundConnectionEnabled" in first)
        assertFalse("a later helper cannot satisfy this helper's ownership guard", "ownerIsCurrent" in first)
        assertTrue(
            "the next helper remains independently auditable",
            "ownerIsCurrent" in source.functionSection("nextHelper"),
        )
    }

    /** A pre-write guard or the next helper cannot justify this post-read projection. */
    @Test fun pinMoveSettlementFenceStaysBetweenItsReadAndProjection() {
        val guard =
            "if (confirmed == null || !controller.chatListActionIsCurrent(owner)) { " +
                "return@runExclusive ChatListPinMoveResult.UNCONFIRMED }"
        val source =
            """
            internal suspend fun movePinnedSelection() {
                if (!chatListActionIsCurrent(owner)) return
                setPinnedChatOrder(owner.accountRef, next)
                val confirmed = authoritativePinOrder(owner)
                $guard
                applyPinState(ChatPinStateFfi(confirmed))
            }
            """.trimIndent()
        assertTrue(source.hasPinMoveSettlementFence())
        assertFalse(source.replace(guard, "").hasPinMoveSettlementFence())
        val nextHelper = "\ninternal fun nextHelper() { $guard }"
        assertFalse((source.replace(guard, "") + nextHelper).hasPinMoveSettlementFence())
        val publish = "applyPinState(ChatPinStateFfi(confirmed))"
        assertFalse(source.replace("$guard\n    $publish", "$publish\n    $guard").hasPinMoveSettlementFence())
    }

    private fun String.hasPinMoveSettlementFence(): Boolean {
        val body = functionSection("movePinnedSelection")
        val write = body.indexOf("setPinnedChatOrder(owner.accountRef, next)")
        val read = body.indexOf("val confirmed =", write.coerceAtLeast(0))
        val publish = body.indexOf("applyPinState(ChatPinStateFfi(confirmed))", read.coerceAtLeast(0))
        if (write < 0 || read < write || publish < read) return false
        val guard =
            Regex(
                "if\\s*\\(\\s*confirmed\\s*==\\s*null\\s*\\|\\|\\s*" +
                    "!controller\\.chatListActionIsCurrent\\(owner\\)\\s*\\)\\s*\\{\\s*" +
                    "return@runExclusive\\s+ChatListPinMoveResult\\.UNCONFIRMED",
            )
        return guard.containsMatchIn(body.substring(read, publish))
    }

    /** Finds suspended functions that later assign mutable state owned by their class. */
    private fun asyncPublicationCandidates(
        fileName: String,
        source: String,
        sections: List<Pair<String, String>> = source.functionSections(),
    ): Set<String> {
        val mutableFields =
            Regex("""(?m)^ {4}(?:(?:private|internal|public|protected)\s+)?(?:lateinit\s+)?var\s+(\w+)""")
                .findAll(source)
                .map { it.groupValues[1] }
                .toSet()
        return sections.mapNotNullTo(mutableSetOf()) { (name, body) ->
            if ("suspend" !in body.substringBefore('(')) {
                return@mapNotNullTo null
            }
            val suspensionIndex =
                listOf(
                    "withContext(",
                    ".await()",
                    "awaitAll()",
                    "delay(",
                    "marmotIo {",
                    "marmotTransfer {",
                    "marmotTransfer(",
                ).map(body::indexOf)
                    .filter { it >= 0 }
                    .minOrNull()
                    ?: return@mapNotNullTo null
            val afterSuspension = body.substring(suspensionIndex)
            val writesSharedField =
                mutableFields.any { field ->
                    Regex("""\b${Regex.escape(field)}\s*(?:=|\+=|-=|\+\+|--)""")
                        .containsMatchIn(afterSuspension)
                }
            if (writesSharedField) "$fileName:$name" else null
        }
    }

    /** Splits class members, plus the top-level extension functions of each controller topic file. */
    private fun controllerFunctionSections(files: List<File>): List<Pair<String, String>> {
        val (classFile, topicFiles) = files.first() to files.drop(1)
        return classFile.readText().functionSections() +
            topicFiles.flatMap { it.readText().functionSections(indentation = "") }
    }

    /** Splits functions at one declaration indentation into bounded source-policy windows. */
    private fun String.functionSections(indentation: String = "    "): List<Pair<String, String>> {
        val declarations =
            Regex(
                """(?m)^${Regex.escape(indentation)}(?:(?:private|internal|public|protected)\s+)?""" +
                    """(?:(?:suspend|inline|operator|override|open)\s+)*fun\s+(?:\w+\.)?(\w+)\s*\(""",
            ).findAll(this).toList()
        return declarations.mapIndexed { index, match ->
            val end = declarations.getOrNull(index + 1)?.range?.first ?: length
            match.groupValues[1] to substring(match.range.first, end)
        }
    }

    /** Finds the named class member or top-level helper without borrowing the next helper's guards. */
    private fun String.functionSection(functionName: String): String =
        (functionSections() + functionSections(indentation = "")).firstOrNull { it.first == functionName }?.second
            ?: error("Missing function $functionName")

    /** Loads the production files that own audited latest-wins paths. */
    private fun productionSources(): Map<String, String> =
        listOf(
            "StalenessGuard.kt",
            "AppState.kt",
            "AppProfilePresentations.kt",
            "AppLauncherShortcuts.kt",
            "AppContactDetails.kt",
            "AppIdentityImport.kt",
            "NotificationDeliveryController.kt",
            "ChatsController.kt",
            "ConversationController.kt",
            "ConversationTimelineSession.kt",
            "ConversationMutationPresentation.kt",
            "AccountUnreadStore.kt",
            "AttachmentOpenCoordinator.kt",
            "AttachmentTransferCoordinator.kt",
            "ConversationInitialPresentationWarm.kt",
            "ConversationCardPostSynchronizer.kt",
            "TtsController.kt",
            "TtsPaceTracker.kt",
            "MessageDraftLocks.kt",
            "MessageForwarding.kt",
            "DirectChatResolution.kt",
        ).associateWith(::productionSource)

    /** Loads one production source; split controllers include their topic files. */
    private fun productionSource(fileName: String): String =
        when (fileName) {
            "ChatsController.kt" -> chatsControllerSource()
            "ConversationController.kt" -> conversationControllerSource()
            "NotificationDeliveryController.kt" -> notificationDeliveryControllerSource()
            else -> packageSource(fileName)
        }

    /** Locates one production source from either the module or repository working directory. */
    private fun packageSource(fileName: String): String {
        val packages = listOf("state", "audio/tts", "core", "media/editor", "notifications")
        val root = mainSourceFile()
        return packages
            .asSequence()
            .map { packageName -> File(root, "$packageName/$fileName") }
            .firstOrNull(File::isFile)
            ?.readText()
            ?: error("Missing production source $fileName")
    }
}
