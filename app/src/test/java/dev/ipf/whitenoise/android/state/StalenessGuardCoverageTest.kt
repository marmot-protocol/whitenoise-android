package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.chatsControllerFiles
import dev.ipf.whitenoise.android.conversationControllerFiles
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.notificationDeliveryControllerFiles
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StalenessGuardCoverageTest {
    /** A pending commit read must retain both latest-wins and conversation ownership before publication. */
    @Test
    fun pendingCommitReadsFenceTheirPublication() {
        val source = productionSource("GroupPendingCommitWatch.kt")
        val body = source.functionSection("readOnce")
        assertTrue("pending reads must use the shared primitive", "private val reads = StalenessGuard()" in source)
        val read = body.indexOf("val result = read()")
        val owner = body.indexOf("if (!owns())", (read + 1).coerceAtLeast(0))
        val guard = body.indexOf("reads.runIfCurrent(captured)")
        assertTrue("capture the read lifetime before suspending", body.indexOf("reads.capture()") in 0 until read)
        assertTrue(
            "recheck ownership after the read and before publication",
            read >= 0 && owner > read && guard > owner,
        )
        val guarded = body.kotlinBlockFrom(body.indexOf('{', guard), "pending read publication")
        assertTrue("the shared guard must enclose publication", "pending = result.record" in guarded)
    }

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
                    ),
                "ConversationGroupRecovery.kt" to listOf("groupRecoveryLifetime = StalenessGuard()"),
                "AccountUnreadStore.kt" to listOf("refreshes"),
                "AttachmentOpenCoordinator.kt" to listOf("dispatchLifetimes", "userActions"),
                "AttachmentTransferCoordinator.kt" to listOf("terminalLifetimes", "refreshLifetimes"),
                "ConversationInitialPresentationWarm.kt" to listOf("preparations"),
                "ConversationCardPostSynchronizer.kt" to listOf("dismissals", "shows"),
                "TtsPaceTracker.kt" to listOf("engineQueueLifetime"),
                "MessageDraftLocks.kt" to listOf("lifetimes"),
                "GroupPendingCommitWatch.kt" to listOf("reads.capture()", "reads.runIfCurrent"),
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
        val managementSnapshot = productionSource("ManagementSnapshotRead.kt")
        val nativePushFallback = productionSource("NativePushFallbackRuntime.kt")
        val directChatResolution = productionSource("DirectChatResolution.kt")
        val timelineSession = productionSource("ConversationTimelineSession.kt")
        val groupRecovery = productionSource("ConversationGroupRecovery.kt")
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
                "AppProfileFollows.kt:confirm" to
                    listOf(
                        "follow.wanted != null || revision != appState.relationshipRevision",
                        "!overtaken && appState.ownsHostPerformanceRuntimeOwner(runtime)",
                    ),
                // The two checks sendWanted relies on are pinned below, so neither can be emptied behind its name.
                "AppProfileFollows.kt:sendWanted" to
                    listOf("&& canSend(sending)", "!isOnCurrentRuntime(sending) -> Unit"),
                "AppProfileFollows.kt:canSend" to
                    listOf(
                        "return isOnCurrentRuntime(sending) &&",
                        "copyLifetimes.isCurrent(account, sending.copy) &&",
                        "appState.signedInAccountEligible(account)",
                    ),
                "AppProfileFollows.kt:isOnCurrentRuntime" to
                    listOf(
                        "val current = appState.captureHostPerformanceRuntimeOwner()?.runtime",
                        "return current === sending.runtime",
                    ),
                "AppProfilePresentations.kt:refreshProfile" to
                    listOf(
                        "refreshOwner(profileCacheLifetime.capture())",
                        "var asked = isCurrentRefresh(owner)",
                        "if (!asked) return\n",
                        "refreshProfileFor(owner, accountIdHex) { isCurrentRefresh(owner) }",
                        "publishRefresh(accountIdHex, owner, profile)",
                    ),
                "AppProfilePresentations.kt:publishRefresh" to
                    listOf(
                        "if (!isCurrentRefresh(owner)) return",
                        "if (isCurrentRefresh(owner)) {",
                        "applyProfilePresentation(",
                    ),
                "RosterProfileRefresh.kt:requestRosterProfiles" to
                    listOf("account != activeAccountRef", "if (!profiles.isCurrentRefresh(owner)) break"),
                "RosterProfileRefresh.kt:recoverRosterProfile" to
                    listOf("if (isCurrentRefresh(owner)) refreshProfile", "refreshProfile(id, owner, result)"),
                "ProfileRefreshOwner.kt:isCurrentRefresh" to
                    listOf("profileCacheLifetime.isCurrent(owner.epoch)", "owner.accountRef == activeAccountRef"),
                "ProfileRefreshOwner.kt:refreshProfileFor" to
                    listOf(
                        "if (!isCurrent()) return false",
                        "accountNip65Relays(it)",
                        "refreshProfile(accountIdHex, relays)",
                    ),
                "AppProfilePresentations.kt:requestProfile" to listOf("enqueueProfile(accountIdHex)"),
                "ProfileRefreshOwner.kt:enqueueProfile" to
                    listOf("refreshOwner(profileCacheLifetime.capture())", "refreshProfile(id, owner)"),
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
                "ConversationControllerGroupManagement.kt:refreshManagementState" to
                    listOf("refreshListedSnapshot(forMutation = false)"),
                "ManagementSnapshotRead.kt:readManagementSnapshot" to
                    listOf("managementStateLifetime.advance", "managementStateLifetime.runIfCurrent"),
                "ConversationGroupRecovery.kt:runGroupConvergenceEventLoop" to
                    listOf(
                        "val runtime = host.conversationRuntimeGeneration",
                        "ownsGroupRecoveryRead(account, groupId, runtime)",
                        "synchronized(host.timelineSessionLock)",
                        "if (owned) host.advanceAccountDevicesGroupRevision()",
                        "if (!invalidateEligibility()) break",
                        "watchGroupConvergenceEvents(stream, account, groupId, ::ownsStream, ::invalidateEligibility)",
                    ),
                "ConversationGroupRecovery.kt:watchGroupConvergenceEvents" to
                    listOf("stream.next()", "if (!invalidateEligibility()) return", "requestGroupConvergenceRead()"),
                // Every call that returns or changes the recovery status holds one lock until its answer is published.
                "ConversationGroupRecovery.kt:refreshGroupRecoveryStatus" to
                    listOf("recoveryLock.withLock", "readGroupRecoveryStatus(", "publishReadFailure(call, failure)"),
                "ConversationGroupRecovery.kt:readGroupRecoveryStatus" to
                    listOf("captureRecoveryCall()", "publishGroupRecoveryStatus(call, it)", "publishReadFailure(call"),
                "ConversationGroupRecovery.kt:publishGroupRecoveryStatus" to
                    listOf("publishRecovery(call)"),
                "ConversationGroupRecovery.kt:publishRecovery" to
                    listOf("groupRecoveryLifetime.runIfCurrent(call.epoch)", "ownsRecovery(call)"),
                "ConversationGroupRecovery.kt:requestChatRepair" to
                    listOf(
                        "recoveryLock.withLock",
                        "captureRecoveryCall()",
                        "publishGroupRecoveryStatus(call, it)",
                        "ownsRecovery(call)",
                    ),
                "ConversationGroupRecovery.kt:answerChatRepairOffer" to
                    listOf(
                        "recoveryLock.withLock",
                        "groupRecoveryLifetime.isCurrent(call.epoch)",
                        "groupRecoveryStatus.pendingSiblingRepairOffer == offer",
                        "if (!ownsOffer()) return@marmotIo null",
                        "publishGroupRecoveryStatus(call, status)",
                    ),
                "ConversationGroupRecovery.kt:confirmGroupRejoin" to
                    listOf("recoveryLock.withLock", "captureRecoveryCall()", "publishGroupRecoveryStatus(call, it)"),
                "ConversationGroupRecovery.kt:dismissGroupHistoryNotices" to
                    listOf("recoveryLock.withLock", "captureRecoveryCall()", "publishRecovery(call)"),
                "ConversationGroupRecovery.kt:declineGroupRejoin" to
                    listOf(
                        "recoveryLock.withLock",
                        "captureRecoveryCall()",
                        "publishRecovery(call)",
                        "readGroupRecoveryStatus(call)",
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
                    "ManagementSnapshotRead.kt" -> managementSnapshot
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
                "ConversationController.kt:commitPreparedBatchDelete" to
                    "single batch owner, group-serialized commit, and post-commit runtime and account ownership checks",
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
                // Local ranking helper; resolveExistingDirectChat rechecks the binding before returning its result.
                "DirectChatResolution.kt:resolve" to "call-local candidate cache, published by a guarded caller",
            )
        assertTrue(
            "every exemption must explain why no latest-wins guard is required",
            exemptions.values.all { it.isNotBlank() },
        )
        val guardedNames = guardedPaths.keys
        val candidates =
            asyncPublicationCandidates("AppState.kt", appState) +
                asyncPublicationCandidates("AppProfilePresentations.kt", profilePresentations) +
                asyncPublicationCandidates("AppProfileFollows.kt", productionSource("AppProfileFollows.kt")) +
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
                asyncPublicationCandidates(
                    "ManagementSnapshotRead.kt",
                    conversation,
                    managementSnapshot.functionSections(indentation = ""),
                ) +
                asyncPublicationCandidates("ConversationGroupRecovery.kt", groupRecovery) +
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
}
