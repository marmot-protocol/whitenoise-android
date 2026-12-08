package dev.ipf.whitenoise.android

import dev.ipf.whitenoise.android.audio.kotlinFunctionBody
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.ui.common.relativeTimeRefreshDelayMillis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

class FreshSweepCoverageTest {
    /** Selection projections are remembered by their real inputs, and names resolve only for the selected set. */
    @Test
    fun conversationSelectionDerivationsAreRememberedByTheirRealInputs() {
        val source = source("ui/conversation/ConversationScreen.kt")
        val block = source.section("val selectableMessageProjector =", "LaunchedEffect(")

        val projectorStart = block.indexOf("val selectableMessageProjector =")
        val selectableStart = block.indexOf("val selectableMessages =", projectorStart)
        val projectionsBlock = block.substring(projectorStart, selectableStart)
        val selectableBlock = block.substring(selectableStart)
        val rememberStart = projectionsBlock.indexOf("remember(")
        val rememberEnd = projectionsBlock.indexOf(") {", rememberStart)
        assertTrue(
            "the projector must be remembered by the inputs every row reads",
            "val selectableMessageProjector =\n        remember(" in projectionsBlock && rememberEnd > rememberStart,
        )
        val rememberInputs = projectionsBlock.substring(rememberStart, rememberEnd)

        assertTrue("deletions must invalidate projections", "controller.deletedMessageIds" in rememberInputs)
        assertTrue("edits must invalidate projections", "controller.editsByTarget" in rememberInputs)
        assertTrue("retention expiry must invalidate projections", "eligibilityNowSeconds" in rememberInputs)
        assertTrue("admin changes must invalidate projections", "controller.isSelfAdmin" in rememberInputs)
        assertTrue("send capability must invalidate projections", "controller.canSendMessages" in rememberInputs)
        // The projector carries no identity key because a controller's account never changes.
        val controllerSource = source("state/ConversationController.kt")
        assertTrue(
            "self identity must stay fixed per controller",
            "internal val conversationAccountIdHex =" in controllerSource &&
                "get() = conversationAccountIdHex" in controllerSource,
        )
        // The remembered computation lives in its own file so the screen method stays within its DEX budget.
        assertTrue(
            "timeline changes must re-run the projector",
            "val selectableMessages =\n        remember(renderedTimeline, selectableMessageProjector)" in
                selectableBlock,
        )
        assertTrue(
            "remembered projections must run the shared projector",
            "selectableMessageProjector.project(renderedTimeline, controller)" in selectableBlock,
        )
        assertFalse("profile changes must not rebuild text projections", "appState.profileRevisionForCompose" in projectionsBlock)
        // The whole-timeline selectable map must never key on the profile
        // revision: that re-ran an O(n) rebuild on every profile resolution
        // anywhere. Names are resolved only for the selected few, downstream.
        assertFalse(
            "profile changes must not rebuild the selectable map",
            "appState.profileRevisionForCompose" in selectableBlock,
        )
        assertFalse("profile changes must not re-project copy text", "MessageProjector.copyableText" in selectableBlock)
        assertFalse("profile changes must not re-project forward text", "MessageProjector.forwardableText" in selectableBlock)
        assertTrue("invalid ids must be memoized", "remember(renderedTimeline, selectableMessages)" in block)

        val batchSource = source("ui/conversation/ConversationBatchSelection.kt")
        val actionItemsStart = batchSource.indexOf("internal fun rememberConversationBatchSelectionUiState(")
        assertTrue("batch selection UI state helper must exist", actionItemsStart >= 0)
        val actionItemsEnd = batchSource.indexOf("internal data class ConversationBatchSelection(", actionItemsStart)
        val actionItemsBlock = batchSource.substring(actionItemsStart, actionItemsEnd)
        assertTrue(
            "profile changes must refresh names for the selected set",
            "appState.profileRevisionForCompose" in actionItemsBlock,
        )
        assertTrue("names resolve lazily on the selected set", "appState.displayName(" in actionItemsBlock)
        assertFalse("selection must not re-project copy text", "MessageProjector.copyableText" in actionItemsBlock)
        assertTrue("copy text must derive from cached action items", "batchCopyText(actionItems)" in actionItemsBlock)
    }

    /** Selection projections snapshot copy and forward text from the controller and never read profile state. */
    @Test
    fun selectableMessageProjectionsSnapshotTextFromTheirRealInputs() {
        val source = source("ui/conversation/ConversationSelectableMessages.kt")
        val projection =
            source.functionBody("project") +
                source.functionBody("selectableMessageProjection") +
                source.functionBody("liveSelectableMessage")

        assertTrue("each message must be projected", "selectableMessageProjection(item, controller" in projection)
        assertTrue("projected deletions must come from the controller", "controller.deletedMessageIds" in projection)
        assertTrue("projected edits must come from the controller", "controller.editsByTarget" in projection)
        assertTrue(
            "copy text must be projected once per timeline change",
            "MessageProjector.copyableText" in projection,
        )
        assertTrue(
            "forward text must be projected once per timeline change",
            "MessageProjector.forwardableText" in projection,
        )
        // SelectableMessageProjectionTest checks the copy and forward results for invalidated and edited rows.
        assertFalse("projections must not read the profile revision", "profileRevisionForCompose" in source)
    }

    /** Every unread-derived state must invalidate when its visible controller or projection inputs change. */
    @Test
    fun conversationUnreadDerivationsRebindToTheVisibleController() {
        val source =
            source("ui/conversation/ConversationScreen.kt")
                .section("val projectionUnread =", "// Reading the raw IME inset")
                .replace(Regex("\\s+"), " ")
        val tracking = source("ui/conversation/ConversationUnreadTracking.kt").replace(Regex("\\s+"), " ")

        // The badge owner is state keyed to the visible controller and chat, and the tracking scope that
        // reconciles it re-runs on every input the count depends on (#2726). The screen holds the owner
        // without reading it, so a moved read anchor recomposes only the tracking scope.
        val badgeOwner =
            source
                .substringAfter("rememberConversationUnreadBadge(")
                .substringBefore("ConversationUnreadTracking(")
        assertTrue(
            "badge owner must follow the visible controller",
            "identity = Triple(controller, chat.id" in badgeOwner,
        )
        assertTrue(
            "an anchored open must seed from the read anchor",
            "readAnchorMessageId = readAnchor.value" in badgeOwner,
        )
        val badgeEffectInputs =
            source
                .substringAfter("ConversationUnreadTracking(")
                .substringBefore("// Read only by the jump control")
        assertTrue("badge must re-reconcile for the visible controller", "controller = controller" in badgeEffectInputs)
        assertTrue("read anchor changes must re-reconcile the badge", "readAnchor = readAnchor" in badgeEffectInputs)
        assertTrue(
            "projected unread changes must re-reconcile the badge",
            "val projectionUnread = projectedUnreadCount" in source &&
                "projectionUnread = projectionUnread" in badgeEffectInputs,
        )
        assertTrue(
            "projection availability changes must re-reconcile the badge",
            "projectedUnreadCount.takeIf { entryProjectionAvailable }" in source,
        )
        assertTrue(
            "the window reaching the tail must re-reconcile the badge",
            "windowReachesTail = !controller.hasMoreAfterTimeline" in tracking,
        )
        assertTrue(
            "read anchor changes must re-reconcile the badge",
            "readAnchorMessageId = readAnchorMessageId" in tracking,
        )
        assertTrue(
            "the badge count shown must wait for the first reconciliation and then be the owner's count",
            source.contains("unreadBadge.value.uiState(initialTimelineAnchored).count") &&
                tracking.contains("val badgeUi = badge.value.uiState(initialTimelineAnchored)") &&
                tracking.contains("if (!badgeUi.reconciled) return@LaunchedEffect"),
        )
    }

    /** Mention ids follow the visible chat and entry-session state objects while reusing the detection cache. */
    @Test
    fun conversationUnreadMentionsRebindToTheVisibleController() {
        val mentions =
            source("ui/conversation/ConversationUnreadMentionJump.kt")
                .functionBody("rememberConversationUnreadMentions")
                .replace(Regex("\\s+"), " ")
        val cacheKeys = "remember(controller, chat.id, selfAccountIdHex)"
        assertTrue("val mentionDetectionCache = $cacheKeys { MentionDetectionCache() }" in mentions)
        val mentionIds = mentions.section("val unreadMentionMessageIdsState =", "// #4030")
        val sessionKeys = "mentionDetectionCache, readAnchor, initialTimelineAnchoredState"
        assertTrue("remember( controller, chat.id, selfAccountIdHex, $sessionKeys, )" in mentionIds)
        assertTrue("mentionDetectionCache.getOrCompute(msg.record.messageIdHex, msg.record.contentTokens)" in mentions)
    }

    @Test
    fun mediaCacheFileProbesRunOffTheComposeThread() {
        val video = mediaVideoSources()
        val voice = source("ui/conversation/media/MediaVoice.kt")

        assertFalse(Regex("remember\\([^)]*\\) \\{\\s*cachedVideoAttachmentFile").containsMatchIn(video))
        assertFalse(Regex("remember\\([^)]*\\) \\{\\s*cachedVoiceAttachmentFile").containsMatchIn(voice))
        assertTrue(video.helperBody("rememberCachedVideoAttachmentFileState").contains("withContext(Dispatchers.IO)"))
        assertTrue(voice.helperBody("rememberCachedVoiceAttachmentFileState").contains("withContext(Dispatchers.IO)"))
        assertEquals(3, Regex("rememberCachedVideoAttachmentFileState\\(").findAll(video).count() - 1)
        assertEquals(1, Regex("rememberCachedVoiceAttachmentFileState\\(").findAll(voice).count() - 1)
    }

    @Test
    fun twoStepLeavesAndInviteFailuresStayInsideTheirSafetyBoundaries() {
        val adminLeave = source("state/AdminGroupLeave.kt")
        val departure = source("state/ChatsControllerDeparture.kt")
        val source = source("state/ChatsController.kt") + "\n" + conversationControllerSource()
        val chatListLeave =
            source.section("suspend fun leaveGroup(\n        groupIdHex", "suspend fun deleteGroupLocal") +
                departure.section(
                    "suspend fun ChatsController.demoteAndLeaveChat",
                    "fun ChatsController.chatListDepartureAllowed",
                )
        val conversationLeave =
            source("state/ConversationControllerGroupManagement.kt").kotlinFunctionBody("leaveGroup")
        val invite =
            source.section(
                "suspend fun ConversationController.inviteMembers",
                "suspend fun ConversationController.removeMember",
            )

        assertTrue(chatListLeave.contains("withContext(NonCancellable)"))
        assertTrue(conversationLeave.contains("leaveWithRoster("))
        assertTrue(adminLeave.kotlinFunctionBody("demoteThenLeave").contains("withContext(NonCancellable)"))
        val legacyLeave = "leaveAsAdmin(account, group.groupIdHex) { demoteThenLeave(account, onDemoted) }"
        assertTrue(adminLeave.contains(legacyLeave))
        val resolver =
            source.section(
                "suspend fun ConversationController.resolveCanonicalInviteRefs",
                "fun ConversationController.presentAdminCommitOutcome",
            )
        val guardedResolution = resolver.indexOf("try {")
        assertTrue(guardedResolution >= 0)
        assertTrue(guardedResolution < resolver.indexOf("canonicalGroupInviteRefs("))
        assertTrue(resolver.contains("catch (throwable: Throwable)"))
        assertTrue(resolver.contains("diagnostic?.failed(DmCreationPhase.RECIPIENTS, throwable)"))
        assertTrue(resolver.contains("throwable.rethrowIfCancellation()"))
        assertTrue(resolver.contains("recordMutationFailure("))
        assertTrue(
            invite.contains(
                "resolveCanonicalInviteRefs(memberRefs, diagnostic, resolve) ?: " +
                    "return@withMutationLockResult false",
            ),
        )
        assertTrue(
            invite.contains("resolveCanonicalInviteRefs(initialAdminRefs, diagnostic, resolve) ?: return@track false"),
        )
        val adminResolution = invite.indexOf("resolveCanonicalInviteRefs(initialAdminRefs, diagnostic, resolve)")
        val recipientSuccess = "DmCreationPhase.RECIPIENTS, DmCreationOutcome.SUCCESS"
        val acceptedRecipients = invite.indexOf(recipientSuccess, adminResolution)
        assertTrue(adminResolution >= 0)
        assertTrue(acceptedRecipients > adminResolution)
    }

    /** Successful acceptance still settles UI state before best-effort warmup, with account fencing. */
    @Test
    fun acceptInviteAcknowledgesSuccessBeforeLifecycleScopedWarmup() {
        val body = conversationControllerSource().kotlinFunctionBody("acceptInvite")
        val resolution = conversationControllerSource().kotlinFunctionBody("resolveInviteAttempt")
        val optimisticProjection = body.indexOf("group = optimisticGroup")
        val optimisticLocalUpdate = body.indexOf("applyLocalGroupUpdate(optimisticGroup")
        val accept = body.indexOf("resolveInviteAttempt(attempt)")
        val nativeAccept = resolution.indexOf("inviteAcceptor(")
        val confirmedProjection = body.indexOf("applyAcceptedInviteGroup(acceptedGroup")
        val confirmedLocalUpdate = body.indexOf("applyLocalGroupUpdate(group", confirmedProjection)
        val dismiss = body.indexOf("dismissConversationNotifications")
        val clearSelfLeft = body.indexOf("clearSelfLeft()")
        val toast = body.indexOf("toast_invite_accepted")
        val warmupLaunch = body.indexOf("inviteStreamScope.launch")
        val postCommit = body.indexOf("runBestEffortPostCommitSteps(")
        val members = body.indexOf("\"members\" to { refreshMembers() }")
        val timeline = body.indexOf("refreshCurrentTimeline(account)")
        val readState = body.indexOf("\"read-state\" to { initializeReadState(account) }")

        assertTrue(
            "optimistic projection must precede its local snapshot",
            optimisticProjection in 0 until optimisticLocalUpdate,
        )
        assertTrue("native resolution must retain the fenced invite acceptor", nativeAccept >= 0)
        assertTrue("optimistic snapshot must precede the engine accept", optimisticLocalUpdate < accept)
        assertTrue("engine accept must precede the confirmed projection", accept < confirmedProjection)
        assertTrue("confirmed projection must precede its local snapshot", confirmedProjection < confirmedLocalUpdate)
        assertTrue("confirmed snapshot must precede notification dismissal", confirmedLocalUpdate < dismiss)
        assertTrue("notification dismissal must precede clearing the self-left latch", dismiss < clearSelfLeft)
        assertTrue("self-left latch must clear before durable success is shown", clearSelfLeft < toast)
        assertTrue("success must precede the post-accept warm-up launch", toast < warmupLaunch)
        assertTrue("warm-up must run from the controller lifecycle scope", warmupLaunch < postCommit)
        assertTrue("member refresh must remain background work", postCommit < members)
        assertTrue("timeline refresh must remain background work", postCommit < timeline)
        assertTrue("read-state initialization must remain background work", postCommit < readState)
    }

    @Test
    fun notificationReplyEncryptionLeavesReceiverMainThreadAndReportsFailure() {
        val receiver = source("notifications/NotificationActionReceiver.kt")
        val onReceive = receiver.section("override fun onReceive(", "private suspend fun enqueueReplyAction")
        val enqueueReply = receiver.section("private suspend fun enqueueReplyAction", "private suspend fun enqueueMarkReadAction")

        assertTrue("reply handling must be protected by goAsync", "val pending = goAsync()" in onReceive)
        assertFalse(
            "reply handling must not return before goAsync",
            "if (action.kind == NotificationActionKind.REPLY)" in onReceive,
        )
        assertTrue("keystore work must run on the IO dispatcher", "withContext(Dispatchers.IO)" in enqueueReply)
        assertTrue("enqueue failures must be visible to the user", "R.string.toast_send_failed" in enqueueReply)
        val worker = source("notifications/NotificationReplyWorker.kt")
        val workerEnqueue = worker.section("suspend fun enqueue(", "internal fun shouldRetryAfterFailure")
        assertTrue("WorkManager enqueue must be awaited without blocking the receiver thread", ".await()" in workerEnqueue)
        assertFalse("receiver timeout must remain cancellation-aware", ".get()" in workerEnqueue)
    }

    @Test
    fun notificationActionsAreDurableAndMessagingUpdatesDoNotPreCancel() {
        val receiver = source("notifications/NotificationActionReceiver.kt")
        val markReadEnqueue = receiver.section("private suspend fun enqueueMarkReadAction", "\n}")
        val markReadWorker = source("notifications/NotificationMarkReadWorker.kt")
        val replyWorker = source("notifications/NotificationReplyWorker.kt")
        val presenter = localNotificationPresenterSource()
        val mainConfinedMutations =
            Regex(
                """withContext\(Dispatchers\.Main\.immediate\) \{\s*""" +
                    """application\.appState\.ensureNotificationRuntimeStarted\(\)\s*""" +
                    """if \(!application\.appState\.appLock\.notificationActionsAllowed\) """ +
                    """return@withContext null\s*""" +
                    """application\.appState\.markNotificationMessageReadIfAllowed\(""",
            )

        assertTrue("mark-read broadcasts must only enqueue durable work", "NotificationMarkReadWorker.enqueue" in markReadEnqueue)
        assertTrue("mark-read mutations must remain main-confined", mainConfinedMutations.containsMatchIn(markReadWorker))
        // Locked-deferral and KEEP-dedupe behavior is executed directly by
        // NotificationMarkReadWorkerTest, replacing the former source-text pins.
        // Encrypted-defer versus legacy-plaintext-failure behind the app lock
        // is executed directly by NotificationReplyWorkerTest, replacing the
        // former source-text pin of the lock branch.
        assertFalse(
            "a lock race must not terminally record a dropped reply as success",
            "markAbandoned(completionKey, NotificationReplyAbandonedOutcome.Success)" in replyWorker,
        )
        assertTrue(
            "mark-read cleanup must preserve a newer conversation-card generation",
            "cancelConversationCardIfSameGeneration(notificationTag, notificationId, actedMessageIdHex)" in
                source("notifications/ConversationNotificationRetirement.kt"),
        )
        assertTrue(
            "mark-read cleanup reaches the generation-checked retirement owner",
            "retirement.dismissActionNotificationAndOlderSiblings(" in
                presenter.section(
                    "fun dismissActionNotificationAndOlderSiblings",
                    "fun dismissConversationSiblingCardsNotNewerThan",
                ),
        )
        val postPath = presenter.section("if (messaging != null)", "notificationDebug {")
        val firstPostAttempt = postPath.indexOf("postNotificationSafely(")
        val firstFailureCleanup = postPath.indexOf("notificationManager.cancel(")
        assertTrue("messaging updates must attempt notify before any failure cleanup", firstPostAttempt >= 0)
        assertTrue(
            "routine notification updates must not cancel before notify",
            firstFailureCleanup < 0 || firstFailureCleanup > firstPostAttempt,
        )
    }

    @Test
    fun relativeTimeRefreshesOnResumeAndMinuteBoundaries() {
        val source = source("ui/common/CopyBundles.kt")
        val bubbleTime = source.section("internal fun rememberedMessageBubbleTime", "internal fun rememberedClockTime")
        val clock = source("ui/common/SharedRelativeTimeClock.kt")

        assertTrue(clock.contains("Lifecycle.Event.ON_RESUME"))
        assertTrue(clock.contains("Lifecycle.Event.ON_PAUSE"))
        assertTrue(clock.contains("delay(relativeTimeRefreshDelayMillis(nowSource()))"))
        assertTrue(
            "bubble times must observe the lifecycle-aware minute clock",
            bubbleTime.contains("rememberRelativeTimeNow()"),
        )
        assertTrue("bubble times must feed that clock into the formatter", bubbleTime.contains("now = currentTime"))
        assertEquals(60_000L, relativeTimeRefreshDelayMillis(Instant.ofEpochMilli(120_000L)))
        assertEquals(1L, relativeTimeRefreshDelayMillis(Instant.ofEpochMilli(179_999L)))
    }

    /**
     * Keeps retained-file revalidation wired: an evicted voice or video file is downloaded again in place and is never
     * opened or played once it returns.
     */
    @Test
    fun retainedMediaFilesAreRevalidatedBeforePlayback() {
        val voice = source("ui/conversation/media/MediaVoice.kt")
        val voiceBubble = voice.section("internal fun MediaVoiceBubble(", "internal fun VoiceAttachmentContent(")
        val videoBubble = source("ui/conversation/media/MediaVideo.kt").functionBody("MediaVideoBubble")
        val videoGridTile = source("ui/conversation/media/MediaVideoGridTile.kt").functionBody("MediaVideoGridTile")

        assertTrue(
            "voice playback must rematerialize a retained file that LRU eviction removed",
            "validatedAttachmentCacheFile(file)" in voiceBubble &&
                "localFile = null" in voiceBubble &&
                "controller.requestAttachmentDownload(messageIdHex, attachmentIndex)" in voiceBubble &&
                "persistedAttachmentDownloadEffect(" in voiceBubble,
        )
        assertTrue(
            "video playback must download an evicted file again in place rather than open it",
            "validatedAttachmentCacheFile(localFile)" in videoBubble &&
                "localFile = null" in videoBubble &&
                "requestDownload()" in videoBubble &&
                "persistedAttachmentDownloadEffect(" in videoBubble,
        )
        assertTrue(
            "album video tiles must keep their download armed across recreation",
            "controller.requestAttachmentDownload(messageIdHex, attachmentIndex)" in videoGridTile &&
                "persistedAttachmentDownloadEffect(" in videoGridTile,
        )
    }

    private fun source(relativePath: String): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$relativePath"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$relativePath"),
        ).firstOrNull(File::exists)?.motionOwnerSource()
            ?: error("Missing source file: $relativePath")

    /** Reads the attachment-video sources split across the bubble, grid tile, cache and viewer files. */
    private fun mediaVideoSources(): String =
        listOf("MediaVideo.kt", "MediaVideoGridTile.kt", "MediaVideoCache.kt", "MediaVideoViewer.kt")
            .joinToString("\n") { source("ui/conversation/media/$it") }

    private fun String.section(
        start: String,
        end: String,
    ): String {
        val startIndex = indexOf(start)
        val endIndex = indexOf(end, startIndex + start.length)
        check(startIndex >= 0 && endIndex > startIndex) { "Missing section $start .. $end" }
        return substring(startIndex, endIndex)
    }

    private fun String.helperBody(name: String): String {
        val start = Regex("""(?:private|internal) fun $name\(""").find(this)?.range?.first ?: -1
        val end = indexOf("\n}", start)
        check(start >= 0 && end > start) { "Missing helper $name" }
        return substring(start, end + 2)
    }
}
