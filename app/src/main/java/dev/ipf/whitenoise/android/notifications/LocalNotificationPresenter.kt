package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.LocusIdCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val CONVERSATION_DISMISSAL_RETRY_DELAY_MS = 25L

@SuppressLint("MissingPermission")
private fun postLocalNotification(
    manager: NotificationManagerCompat,
    tag: String,
    id: Int,
    notification: Notification,
) {
    manager.notify(tag, id, notification)
}

class LocalNotificationPresenter(
    internal val context: Context,
    private val shortcutPublisher: (ShortcutInfoCompat) -> Unit = { shortcut ->
        check(ConversationShortcutWrites.push(context, shortcut))
    },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val notificationPoster: (NotificationManagerCompat, String, Int, Notification) -> Unit =
        ::postLocalNotification,
    private val cachedAvatarBitmap: (String?) -> Bitmap? = { url ->
        url?.let(AvatarImageLoader::peekBitmap)
    },
    internal val avatarBitmapResolver: suspend (String?) -> Bitmap? = ::resolveNotificationAvatarBitmap,
    private val enrichmentLauncher: (suspend () -> Unit) -> Unit = { block ->
        notificationEnrichmentScope.launch { block() }
    },
    private val quickReactionChoices: () -> List<String> = { notificationQuickReactionChoices(context) },
    private val notificationCanceller: (NotificationManagerCompat, String, Int) -> Unit = { manager, tag, id ->
        manager.cancel(tag, id)
    },
    internal val postPacer: NotificationPostPacer = NotificationPostPacer.shared,
    private val alertBudget: NotificationAlertBudget = NotificationAlertBudget(),
    private val spokenAudioPlaying: () -> Boolean = { quietAlertForSpokenAudio(context) },
    private val dismissalRetryDelay: suspend () -> Unit = { delay(CONVERSATION_DISMISSAL_RETRY_DELAY_MS) },
    private val groupReconciliation: () -> Unit = { NotificationGroupReconciler.shared(context).request() },
    private val emojiArtworkPreparer: suspend (String, String?) -> NotificationEmojiArtifact? = { text, source ->
        notificationEmojiArtwork(context, text, source)
    },
    private val emojiArtworkTimeoutMs: Long = NOTIFICATION_EMOJI_PREPARE_TIMEOUT_MS,
    // First argument is opaque account scope, never the local account label stored in a system payload.
    internal val contactAvatarOverride: (String, String) -> Pair<Boolean, Bitmap?> = { _, _ -> false to null },
    // The platform's current dynamic shortcut ids, read before trusting a cached publication snapshot.
    private val dynamicShortcutIds: () -> Set<String> = {
        ShortcutManagerCompat.getDynamicShortcuts(context).mapTo(mutableSetOf()) { it.id }
    },
    // Kept last so callers may still pass it as a trailing lambda.
    private val activeNotificationsProvider: (NotificationManager) -> Array<StatusBarNotification> = { manager ->
        manager.activeNotifications
    },
) {
    /** The catch-up cohort boundary first posts are judged against; the catch-up coordinator drives it. */
    internal val catchUpWindow: NotificationCatchUpWindow
        get() = alertBudget.catchUpWindow

    internal val enrichmentRunner = NotificationEnrichmentRunner(enrichmentLauncher)

    private val tapTokens = NotificationTapTokens.create(context)
    private val interactions = NotificationInteractionFactory(context, tapTokens, emojiArtworkTimeoutMs)
    internal val cardContent = NotificationCardContent(context, contactAvatarOverride)
    internal val conversationShortcuts =
        NotificationConversationShortcuts(
            context = context,
            shortcutPublisher = shortcutPublisher,
            dynamicShortcutIds = dynamicShortcutIds,
            activeNotificationsProvider = activeNotificationsProvider,
            currentContactAvatar = this::currentContactAvatar,
            interactions = interactions,
        )
    private val conversationVibrationPreferences = ConversationVibrationPreferences(context)
    internal val profileNotificationOverrides by lazy { ProfileNotificationOverridePreferences(context) }
    internal val profileNotificationChannels by lazy { ProfileNotificationChannels(context) }

    // First used from show()'s Default-dispatcher routing block, so defer the
    // SharedPreferences-backed construction instead of adding disk-backed work
    // to AppState's main-thread initialization.
    internal val conversationNotificationRouting by lazy { ConversationNotificationRouting(context) }
    internal val publisher =
        NotificationCardPublisher(
            context,
            cardContent,
            conversationShortcuts,
            notificationPoster,
            notificationCanceller,
            activeNotificationsProvider,
            groupReconciliation,
        )
    private val retirement =
        ConversationNotificationRetirement(
            context,
            publisher,
            tapTokens,
            nowMillis,
            dismissalRetryDelay,
            activeNotificationsProvider,
        )
    private val reconciler = ConversationNotificationContentReconciler(context, publisher, retirement)
    private val replyCompletion = NotificationReplyCompletion(context, publisher)
    private val senderNameRefresh =
        NotificationSenderNameRefresh(
            context,
            publisher,
            cardContent,
            { profileNotificationOverrides },
            { profileNotificationChannels },
            activeNotificationsProvider,
        )

    fun ensureChannels() {
        NotificationChannels.ensureChannels(context)
        reconcileNotificationGroup()
    }

    /** Rechecks OS cards on process start/resume and after auto-cancel notification taps. */
    fun reconcileNotificationGroup() = groupReconciliation()

    fun hideConversationShortcutsFromDirectShare() = conversationShortcuts.hideConversationShortcutsFromDirectShare()

    suspend fun clearRevokedConversationShortcutsForAccount(
        accountRef: String,
        includeUnscopedLegacy: Boolean,
        knownGroupIds: Collection<String> = emptySet(),
    ) {
        knownGroupIds.forEach { groupIdHex ->
            retirement.dismissConversationMessages(accountRef, groupIdHex, Dispatchers.IO)
        }
        conversationShortcuts.clearRevokedConversationShortcutsForAccount(
            accountRef,
            includeUnscopedLegacy,
            knownGroupIds,
        )
        groupReconciliation()
    }

    /** Called off the main thread in the same publication-lock section as platform removal. */
    internal fun forgetConversationShortcut(
        accountRef: String,
        groupIdHex: String,
    ) = conversationShortcuts.forgetConversationShortcut(accountRef, groupIdHex)

    fun canPostNotifications(): Boolean = notificationPermissionGranted(context)

    /**
     * Silently reconciles active sender lines for one account-scoped contact nickname.
     * Cards are re-read under their normal write lock so dismissed or replaced cards are never resurrected.
     */
    suspend fun refreshContactSenderName(
        accountRef: String,
        senderAccountIdHex: String,
        senderName: String,
        isRefreshCurrent: () -> Boolean = { true },
    ): Int = senderNameRefresh.refresh(accountRef, senderAccountIdHex, senderName, isRefreshCurrent)

    /** Invalidates in-flight cards and captures the exact opening-time cleanup boundary. */
    internal fun captureConversationDismissal(
        accountRef: String,
        groupIdHex: String,
    ): ConversationDismissalRequest? = retirement.captureConversationDismissal(accountRef, groupIdHex)

    /** Captures and clears every opening-time card for one conversation. */
    suspend fun dismissConversationMessages(
        accountRef: String,
        groupIdHex: String,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        shouldContinue: () -> Boolean = { true },
    ): Boolean = retirement.dismissConversationMessages(accountRef, groupIdHex, dispatcher, shouldContinue)

    /** Clears one captured opening boundary while its navigation owner remains current. */
    internal suspend fun dismissConversationMessages(
        request: ConversationDismissalRequest,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        shouldContinue: () -> Boolean = { true },
    ): Boolean = retirement.dismissConversationMessages(request, dispatcher, shouldContinue)

    /**
     * Runs one synchronous cancellation pass for callers that already own an
     * off-main lane. UI route cleanup uses [dismissConversationMessages] so it
     * can retry on its dedicated dispatcher.
     */
    fun dismissConversationMessagesImmediately(
        accountRef: String,
        groupIdHex: String,
    ): Boolean = retirement.dismissConversationMessagesImmediately(accountRef, groupIdHex)

    /**
     * Silently reconciles every deterministic card of one conversation with the messages that may still be shown
     * (#3323, #2065). Each retained entry carries its own message id and the time it was shown; an entry for which
     * [isEntryValid] fails is dropped. A card left with nothing is cancelled, and a card that lost only some entries
     * is rewritten from the live card with just the valid ones, silently and under its card lock, so a newer valid
     * sibling survives without a second alert. A reaction card quotes a target the card does not identify, so it is
     * cancelled when [cancelReactionCards] is set. Membership cards carry no message content and are left alone.
     * Returns whether every card was confirmed reconciled.
     */
    fun reconcileConversationContent(
        accountRef: String,
        groupIdHex: String,
        cancelReactionCards: Boolean,
        isEntryValid: (entryMessageIdHex: String?, shownAtMs: Long) -> Boolean,
    ): Boolean = reconciler.reconcileConversationContent(accountRef, groupIdHex, cancelReactionCards, isEntryValid)

    /** Lists the conversation cards this app currently shows, for bounded restart reconciliation. */
    internal fun activeConversationCards(): List<ActiveConversationCard> = reconciler.activeConversationCards()

    /** Cancels [update]'s card only while it still shows that same newest message, keeping newer siblings. */
    internal fun cancelNotificationUpdateCardIfCurrent(update: NotificationUpdateFfi) =
        retirement.cancelNotificationUpdateCardIfCurrent(
            update = update,
        )

    // Replying / marking read owns the acted-on card, so cancel it before taking
    // the sibling snapshot. Both action paths share this operation so their
    // ordering and newer-sibling preservation cannot drift apart.
    fun dismissActionNotificationAndOlderSiblings(
        notificationTag: String,
        notificationId: Int,
        actedMessageIdHex: String?,
        accountRef: String,
        groupIdHex: String,
        sinceMs: Long,
    ): Boolean =
        retirement.dismissActionNotificationAndOlderSiblings(
            notificationTag,
            notificationId,
            actedMessageIdHex,
            accountRef,
            groupIdHex,
            sinceMs,
        )

    // Clear reaction, mention, and invite sibling cards, but keep any that were
    // (re)posted after [sinceMs] — a reaction, mention, or invite that landed
    // during the action window is genuinely new and must survive.
    fun dismissConversationSiblingCardsNotNewerThan(
        accountRef: String,
        groupIdHex: String,
        sinceMs: Long,
    ): Boolean = retirement.dismissConversationSiblingCardsNotNewerThan(accountRef, groupIdHex, sinceMs)

    /** Retains one dismissal lifetime across a caller's quote-only retry without replacing inner show ownership. */
    internal suspend fun withShowLifetime(
        update: NotificationUpdateFfi,
        post: suspend (isNotDismissed: () -> Boolean) -> Boolean,
    ): Boolean {
        val key = LocalNotificationFormatter.notificationDismissalKey(update)
        return ConversationCardPostSynchronizer.withRegisteredShow(
            key.tag,
            key.id,
            ConversationCardScope(update.accountRef, update.groupIdHex),
        ) { token -> post { ConversationCardPostSynchronizer.isShowNotDismissed(token) } }
    }

    /**
     * Formats and publishes one notification under the caller's live eligibility gate.
     * Matching-message replacements also require newest-show ownership, and every
     * path rechecks both gates at the final serialized write boundary. A supplied
     * avatar bitmap is authoritative for this write; the matching URL is metadata
     * only and never causes a second fetch when its bitmap is present. The optional
     * write observer runs after the first successful platform notification write.
     * A quiet write settles its alert flags at that final write, against the live
     * same-key card, so it never ends a heads-up banner that card is still showing.
     * [identityContact] is the chat row's peer for a direct chat MDK reports as a
     * group (#3635). The card and its shortcut record them, and each write applies
     * their private picture as chosen at that moment, as for any direct chat.
     * [useDirectLayout] selects Android's single-peer presentation without changing alert routing.
     */
    @SuppressLint("MissingPermission")
    suspend fun show(
        update: NotificationUpdateFfi,
        conversationTitleOverride: String? = null,
        senderNameOverride: String? = null,
        previewTextOverride: String? = null,
        reactedToPreviewOverride: String? = null,
        mediaKind: ReplyMediaKind = ReplyMediaKind.None,
        recipientAccountSubtext: String? = null,
        redactContent: Boolean = false,
        directShareEligible: Boolean = false,
        conversationAvatarUrl: String? = null,
        conversationAvatarBitmap: Bitmap? = null,
        senderAvatarUrl: String? = null,
        senderAvatarBitmap: Bitmap? = null,
        identityContact: String? = null,
        useDirectLayout: Boolean = false,
        silentUpdate: Boolean = false,
        replaceCurrentMessage: Boolean = false,
        onNotificationWritten: (() -> Unit)? = null,
        isPostStillAllowed: () -> Boolean = { true },
        emojiLabel: (String) -> String = context.notificationEmojiLabelFormatter(),
        shortNpub: (String) -> String,
    ): Boolean {
        val channelWriteEpoch = NotificationChannelWriteGuard.captureEpoch()
        val profileAllowsPost = { isPostStillAllowed() && !profileNotificationOverrides.isMuted(update) }
        if (!profileAllowsPost()) return false
        val previewToken = NotificationPreviewPreferences.capture(context)
        val formattedContent =
            LocalNotificationFormatter.content(
                update = update,
                context = context,
                senderNameOverride = senderNameOverride,
                previewTextOverride = previewTextOverride,
                reactedToPreviewOverride = reactedToPreviewOverride,
                mediaKind = mediaKind,
                conversationTitleOverride = conversationTitleOverride,
                useDirectLayout = useDirectLayout,
                emojiLabel = emojiLabel,
                shortNpub = shortNpub,
            )
        val formatterReturnedContent = formattedContent != null
        val canPost = formatterReturnedContent && canPostNotifications()
        // Channels are created during AppState bootstrap / runtime start
        // (AppState.bootstrap() and ensureNotificationRuntimeStarted() both
        // call ensureChannels()); we deliberately don't recreate them on
        // every show() to avoid the per-notification Binder IPC into
        // NotificationManagerService.

        val category = NotificationChannelSpec.forUpdate(update)
        // Route each notification to its per-type channel so the user's OS-level
        // sound / vibration / importance / mute choices apply per type.
        val decision =
            decideNotificationPost(
                update = update,
                canPost = canPost,
                formatterReturnedContent = formatterReturnedContent,
                spec = category,
            ) ?: run {
                val reason = if (!formatterReturnedContent) "formatter" else "permission"
                notificationDebug { "skip key=${update.notificationKey.take(16)} reason=$reason" }
                return false
            }
        val rawNotificationContent = formattedContent ?: return false
        // A first post rings only if its catch-up cohort has not rung yet, no alert rang moments ago
        // (#1579) and, for a message that does not mention the reader, no other app is playing speech
        // (#1717). The ring is held from here, so a concurrent first post for another conversation stays
        // silent, and handed back below if this card is never written. Enrichment rewrites arrive with
        // silentUpdate already set and never touch the budget.
        val alertReservation =
            if (silentUpdate || decision.cannotAlert) {
                null
            } else {
                alertBudget.reserve(
                    nowMs = nowMillis(),
                    isMention = update.isMention,
                    accountRef = update.accountRef,
                    spokenAudioPlaying = {
                        update.trigger == NotificationTriggerFfi.NEW_MESSAGE && spokenAudioPlaying()
                    },
                )
            }
        val heldAlert = alertReservation?.takeIf { it.decision == NotificationAlertDecision.Alert }
        val silentPost = silentUpdate || decision.cannotAlert || alertReservation?.decision?.silent == true
        if (alertReservation != null && alertReservation.decision.silent) {
            notificationDebug {
                "silent first post key=${update.notificationKey.take(16)} reason=${alertReservation.decision}"
            }
        }
        val writeObserver: (() -> Unit)? =
            heldAlert?.let { alert ->
                {
                    alert.commit()
                    onNotificationWritten?.invoke()
                }
            } ?: onNotificationWritten
        val notificationContent =
            if (redactContent) {
                LocalNotificationFormatter.redactedContent(
                    rawNotificationContent,
                    appName = context.getString(R.string.app_name),
                    body = context.getString(R.string.notification_hidden_content),
                )
            } else if (!previewToken.messageText) {
                LocalNotificationFormatter.nameOnlyContent(update, rawNotificationContent, context)
            } else {
                rawNotificationContent
            }
        val accountRef = update.accountRef
        val tag = notificationContent.notificationTag
        val id = notificationContent.notificationId
        var written = false
        var rewriteLease: NotificationCardGeneration? = null
        var emojiArtifact: NotificationEmojiArtifact? = null
        var carriedArtworkLease: AutoCloseable? = null
        var emojiPreparationAttempted = false
        try {
            val scope = ConversationCardScope(update.accountRef, update.groupIdHex)
            written =
                ConversationCardPostSynchronizer.withRegisteredShow(tag, id, scope) { showToken ->
                    // Capture dismissal ownership before optional image I/O can suspend.
                    val richText = !redactContent && previewToken.messageText
                    if (richText && decision.style == NotificationStyleChoice.Messaging) {
                        emojiPreparationAttempted = true
                        emojiArtifact =
                            prepareNotificationEmojiArtwork(
                                emojiArtworkPreparer,
                                notificationContent.body,
                                update.previewText,
                                emojiArtworkTimeoutMs,
                            )
                    }
                    val showStillAllowed = {
                        profileAllowsPost() &&
                            if (replaceCurrentMessage) {
                                ConversationCardPostSynchronizer.isShowCurrent(showToken)
                            } else {
                                ConversationCardPostSynchronizer.isShowNotDismissed(showToken)
                            }
                    }
                    awaitShowBarrier(ConversationCardBarrier.AFTER_REGISTER, tag, id)
                    if (!showStillAllowed()) return@withRegisteredShow false
                    val liveCard =
                        if (silentUpdate || replaceCurrentMessage) {
                            captureLiveCardRewrite(update, tag, id, replaceCurrentMessage) { rewriteLease = it }
                        } else {
                            null
                        }
                    if (liveCard?.replacementHasChanged == true) return@withRegisteredShow false
                    val rewriteGeneration = liveCard?.generation
                    val existingCardChannel = liveCard?.existingChannel
                    // Re-read category policy at the final platform write as well as before channel selection.
                    // A custom person channel must not outlive category/group disablement while pacing waits.
                    val usesActorCategory =
                        update.trigger != NotificationTriggerFfi.NEW_MESSAGE &&
                            profileNotificationSoundAuthor(update) != null
                    val categoryAllowsPost = {
                        !usesActorCategory || isActorCategoryAllowed(update, category, conversationTitleOverride)
                    }
                    if (usesActorCategory && !withContext(Dispatchers.IO) { categoryAllowsPost() }) {
                        return@withRegisteredShow false
                    }
                    // Ordinary messages keep their required People/conversation child.
                    // Other event types inherit the stable global channel until this
                    // chat has an explicit or legacy custom override.
                    val channelShortcutId =
                        if (!redactContent) conversationShortcutId(update.accountRef, update.groupIdHex) else null
                    val messagingShortcutId =
                        channelShortcutId.takeIf { decision.style == NotificationStyleChoice.Messaging }
                    val hiddenShortcut: (() -> ShortcutInfoCompat)? =
                        messagingShortcutId?.let { sid ->
                            { prepareGenericNotificationShortcut(context, sid, update.accountRef, update.groupIdHex) }
                        }
                    val vibrationPattern =
                        if (
                            decision.channelId == NotificationChannelSpec.DIRECT_MESSAGES.id ||
                            decision.channelId == NotificationChannelSpec.GROUP_MESSAGES.id
                        ) {
                            conversationVibrationPreferences.pattern(update.accountRef, update.groupIdHex)
                        } else {
                            ConversationVibrationPattern.SYSTEM_DEFAULT
                        }
                    val channelWriteAllowed = {
                        showStillAllowed() &&
                            NotificationChannelWriteGuard.isCurrent(channelWriteEpoch, accountRef, channelShortcutId)
                    }
                    val resolvedChannel =
                        resolvePostChannel(
                            update = update,
                            existingCardChannel = existingCardChannel,
                            channelShortcutId = channelShortcutId,
                            conversationTitleOverride = conversationTitleOverride,
                            senderNameOverride = senderNameOverride,
                            redactContent = redactContent,
                            vibrationPattern = vibrationPattern,
                            isWriteAllowed = channelWriteAllowed,
                        ) ?: return@withRegisteredShow false
                    val channelId = resolvedChannel.channelId
                    val quietChannel = resolvedChannel.quiet
                    val silentChild = silentPost || quietChannel || decision.importance == ChannelImportance.LOW
                    // #1717 evidence: the OS channel, never the app, plays this alert. Debug builds only.
                    notificationDebug {
                        messageAlertDiagnostic(context, category, channelId, existingCardChannel, silentChild).line()
                    }
                    val builder =
                        NotificationCompat
                            .Builder(context, channelId)
                            .apply {
                                NotificationPreviewPreferences.stamp(this, previewToken, rewriteGeneration != null)
                                val generation = rewriteGeneration ?: showToken.notificationGeneration.id
                                UserEventNotificationGroup.decorateChild(
                                    context,
                                    this,
                                    NotificationGroupChild(tag, id, generation),
                                    silent = silentChild,
                                )
                            }.setSmallIcon(R.drawable.ic_stat_whitenoise)
                            .setContentIntent(interactions.conversationPendingIntent(update, tag))
                            .setCategory(decision.category)
                            .setPriority(decision.importance.toCompatPriority())
                            .setShowWhen(true)
                            .setAutoCancel(true)
                            // Quiet flags are settled at the final write, against the live same-key card.
                            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    // Name the recipient identity in the header when multi-account (#836).
                    if (!redactContent && !recipientAccountSubtext.isNullOrBlank()) {
                        builder.setSubText(emojiLabel(recipientAccountSubtext))
                    }
                    if (
                        decision.style == NotificationStyleChoice.Plain ||
                        decision.style == NotificationStyleChoice.Messaging
                    ) {
                        stampConversationCardMessageId(builder, update.messageIdHex)
                    }

                    builder.addExtras(contactPictureAccountExtras(update.accountRef))
                    var messagingPost: MessagingPostContext? = null
                    var messageActions: NotificationMessageActions? = null
                    var reactorIdentity: NotificationIdentityImage? = null
                    when (val style = decision.style) {
                        // Reactions get their own self-contained card (own tag/id on the
                        // reactions channel, see LocalNotificationFormatter) so they're muted
                        // independently of messages. Android can use the message template for that separate card.
                        NotificationStyleChoice.Plain -> {
                            builder.setContentTitle(notificationContent.title)
                            if (notificationContent.body.isNotBlank()) {
                                builder
                                    .setContentText(notificationContent.body)
                                    .setStyle(NotificationCompat.BigTextStyle().bigText(notificationContent.body))
                            } else {
                                // Expand the same sentence for long group names without repeating its title.
                                val expandedTitle = NotificationCompat.BigTextStyle().setBigContentTitle("")
                                builder.setStyle(expandedTitle.bigText(notificationContent.title))
                            }
                            // #3635: a reaction card shows who reacted. A missing picture arrives through the late
                            // identity refresh, and redacted or hidden-preview cards get none.
                            if (notificationContent.isReactionPreview && !redactContent && previewToken.allowed) {
                                val reactorAvatar = resolveAvatarBitmap(false, senderAvatarBitmap, senderAvatarUrl)
                                reactorIdentity = notificationContent.reactorImage(reactorAvatar)
                            }
                        }

                        // Messages stack into one per-conversation card; invites are
                        // one-off events, so keep them as a plain expandable notification.
                        NotificationStyleChoice.Messaging -> {
                            val resolvedConversationAvatarBitmap =
                                resolveAvatarBitmap(redactContent, conversationAvatarBitmap, conversationAvatarUrl)
                            val resolvedSenderAvatarBitmap =
                                resolveAvatarBitmap(redactContent, senderAvatarBitmap, senderAvatarUrl)
                            // #3635: a group row shows its member's picture, or their monogram until it arrives.
                            val sender =
                                notificationSenderPerson(
                                    notificationContent,
                                    resolvedSenderAvatarBitmap
                                        ?: if (redactContent) {
                                            null
                                        } else {
                                            notificationMonogramBitmap(
                                                notificationContent.senderName,
                                                notificationContent.senderKey,
                                            )
                                        },
                                    redacted = redactContent || !previewToken.allowed,
                                )
                            // #3311: every rich card records its conversation identity in the first payload,
                            // and a direct chat's card carries the picture too. A group card leaves its picture
                            // to the conversation shortcut published before this post (#4719).
                            // Redacted cards get none.
                            if (redactContent) {
                                builder.addExtras(Bundle().apply { putBoolean(EXTRA_CONTENT_REDACTED, true) })
                            } else {
                                builder.setConversationIdentityImage(
                                    notificationContent.identityImage(
                                        seed = messagingShortcutId ?: tag,
                                        titleOverride = null,
                                        conversationAvatar = resolvedConversationAvatarBitmap,
                                        senderAvatar = resolvedSenderAvatarBitmap,
                                        contact = identityContact,
                                    ),
                                )
                                if (messagingShortcutId != null) {
                                    builder
                                        .setShortcutId(messagingShortcutId)
                                        .setLocusId(LocusIdCompat(messagingShortcutId))
                                        .addPerson(sender)
                                }
                                val quickReactions =
                                    if (decision.actions.contains(NotificationActionKind.REPLY)) {
                                        withContext(Dispatchers.Default) {
                                            notificationQuickReactionChoices(quickReactionChoices())
                                        }
                                    } else {
                                        emptyList()
                                    }
                                val actionTarget = NotificationActions.targetFromUpdate(update, tag, id)
                                if (actionTarget != null) {
                                    messageActions =
                                        interactions.addMessageActions(
                                            builder,
                                            actionTarget,
                                            decision.actions,
                                            quickReactions,
                                        )
                                }
                            }
                            messagingPost =
                                MessagingPostContext(
                                    sender = sender,
                                    shortcutId = messagingShortcutId,
                                    conversationAvatarUrl = conversationAvatarUrl,
                                    conversationAvatarBitmap = resolvedConversationAvatarBitmap,
                                    senderAvatarUrl = senderAvatarUrl,
                                    senderAvatarBitmap = resolvedSenderAvatarBitmap,
                                    identityContact = identityContact,
                                )
                        }

                        is NotificationStyleChoice.InviteWithExtras -> {
                            builder
                                .setContentTitle(notificationContent.title)
                                .setContentText(notificationContent.body)
                                .setStyle(NotificationCompat.BigTextStyle().bigText(notificationContent.body))
                            // Stamp the invited-to account + group so accepting/declining or
                            // opening that conversation can find and dismiss this card (its
                            // tag is the opaque key).
                            builder.addExtras(
                                Bundle().apply {
                                    putString(LocalNotificationFormatter.EXTRA_DISMISS_ACCOUNT_REF, style.accountRef)
                                    putString(LocalNotificationFormatter.EXTRA_DISMISS_GROUP_ID, style.groupIdHex)
                                },
                            )
                        }
                    }
                    // #3311: Android classifies a card as a conversation only when its shortcut already exists, so the
                    // identity shortcut is published from the pictures already in hand, with no network wait, before
                    // the one first post. Redacted and hidden-preview posts keep only the generic shortcut.
                    val heldShortcutId =
                        messagingPost?.takeIf { !redactContent && previewToken.allowed }?.let { messaging ->
                            // The channel write's cleanup check covers this shortcut, so cleanup cannot be undone.
                            publishShortcutBeforePost(update, notificationContent, messaging, directShareEligible) {
                                channelWriteAllowed()
                            }
                        } ?: reactorIdentity?.let {
                            publishReactionShortcutBeforePost(update, notificationContent, channelWriteEpoch) {
                                showStillAllowed()
                            }?.also(builder::setShortcutId)
                        }
                    val reactionInlineArtwork =
                        reactorIdentity?.let { reactor ->
                            if (heldShortcutId != null) {
                                builder.recordIdentityImage(reactor)
                                false
                            } else {
                                builder.setConversationIdentityImage(reactor)
                                applyReactionNotificationArtwork(
                                    context,
                                    builder,
                                    notificationContent,
                                    reservesPicture = true,
                                )
                            }
                        } ?: false

                    val plan =
                        CardPublicationPlan(
                            messageIdHex = update.messageIdHex,
                            content = notificationContent,
                            decision = decision,
                            builder = builder,
                            showToken = showToken,
                            writeObserver = writeObserver,
                            hiddenShortcut = hiddenShortcut,
                            heldAlert = heldAlert,
                            silentPost = silentPost,
                            mustBeLive = rewriteGeneration != null,
                            redactContent = redactContent,
                            replaceCurrentMessage = replaceCurrentMessage,
                            showStillAllowed = showStillAllowed,
                            finalPostAllowed = {
                                categoryAllowsPost() && showStillAllowed() && rewriteLease?.dismissed?.get() != true
                            },
                            messaging = messagingPost,
                            messageActions = messageActions,
                            shortcutReactorIdentity = reactorIdentity?.takeIf { heldShortcutId != null },
                            reactionInlineArtwork = reactionInlineArtwork,
                            emojiArtworkUri = emojiArtifact?.uri,
                            onCarriedArtworkLease = { carriedArtworkLease = it },
                        )
                    // Reserve a write slot before the serialized write so a burst of updates for one busy
                    // conversation never exceeds the platform's per-app notification rate limit.
                    val posted =
                        try {
                            postPacer.awaitSlot()
                            withContext(Dispatchers.Default) { publishCardLocked(plan) }
                        } finally {
                            // The card is written, abandoned, cancelled or failed, so a Direct Share refresh may now
                            // judge it as a live card, or drop a shortcut no card names.
                            heldShortcutId?.let(InFlightConversationShortcuts::release)
                        }
                    if (!posted) return@withRegisteredShow false
                    messagingPost?.takeUnless { redactContent }?.let { messaging ->
                        dispatchMessagingEnrichment(
                            update = update,
                            content = notificationContent,
                            messaging = messaging,
                            showToken = rewriteLease?.let { showToken.copy(notificationGeneration = it) } ?: showToken,
                            directShareEligible = directShareEligible,
                            isPostStillAllowed = profileAllowsPost,
                        )
                    }
                    notificationDebug {
                        // Never log the title/body — they carry sender / group names (PII).
                        "posted tag=${tag.take(16)} trigger=${update.trigger} group=${update.groupIdHex.take(8)}"
                    }
                    true
                }
        } finally {
            carriedArtworkLease?.close()
            emojiArtifact?.close()
            // Plain-text cards create no exports; their normal write observer already reconciles the summary.
            if (emojiPreparationAttempted && runCatching { hasNotificationEmojiArtwork(context) }.getOrDefault(false)) {
                groupReconciliation()
            }
            rewriteLease?.let(NotificationCardGenerations::release)
            if (!written) heldAlert?.release()
        }
        return written
    }

    private suspend fun captureLiveCardRewrite(
        update: NotificationUpdateFfi,
        tag: String,
        id: Int,
        replaceCurrentMessage: Boolean,
        onLease: (NotificationCardGeneration) -> Unit,
    ): LiveCardRewriteTarget =
        withContext(Dispatchers.Default) {
            synchronized(UserEventNotificationGroup.mutationLock) {
                val active =
                    context.getSystemService(NotificationManager::class.java)?.let {
                        publisher.activeNotification(it, tag, id)
                    }
                liveCardRewriteTarget(update, active, replaceCurrentMessage).also { target ->
                    target.generation?.let(NotificationCardGenerations::register)?.let(onLease)
                }
            }
        }

    private fun isActorCategoryAllowed(
        update: NotificationUpdateFfi,
        category: NotificationChannelSpec,
        conversationTitleOverride: String?,
    ): Boolean {
        // settings() only reads existing routing; it never materializes a channel.
        val categorySettings =
            conversationShortcutId(update.accountRef, update.groupIdHex)
                ?.let { shortcutId ->
                    conversationNotificationRouting
                        .settings(
                            NotificationConversationDescriptor(
                                shortcutId,
                                update.isDm,
                                conversationTitleOverride,
                                ConversationVibrationPattern.SYSTEM_DEFAULT,
                            ),
                        ).filter { it.channel == category }
                }.orEmpty() +
                ConversationNotificationCategorySetting(
                    category,
                    ConversationNotificationScope.USE_GLOBAL_DEFAULT,
                    false,
                    AndroidNotificationSettingsTarget.Global(category),
                )
        return category !in androidBlockedConversationCategories(context, categorySettings)
    }

    private fun isQuietChannel(channelId: String): Boolean =
        runCatching {
            context
                .getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(channelId)
                ?.importance
        }.getOrNull()?.let { importance ->
            importance in NotificationManager.IMPORTANCE_NONE..NotificationManager.IMPORTANCE_LOW
        } == true

    private fun resolveAvatarBitmap(
        redact: Boolean,
        supplied: Bitmap?,
        url: String?,
    ): Bitmap? = if (redact) null else supplied ?: cachedAvatarBitmap(url)

    private fun awaitShowBarrier(
        barrier: ConversationCardBarrier,
        tag: String,
        id: Int,
    ) = ConversationCardPostSynchronizer.awaitTestBarrier(ConversationCardOp.SHOW_NOTIFY, barrier, tag, id)

    // Builds under the card lock, so the quiet flags see the card the platform will update.
    private fun buildSettled(
        plan: CardPublicationPlan,
        afterOwnCancel: Boolean = false,
    ): Notification =
        plan.builder
            .settledForWrite(
                plan.heldAlert,
                plan.silentPost,
                plan.replaceCurrentMessage,
                plan.tag,
                plan.id,
                liveCardIsBeingCancelled = afterOwnCancel,
            ).build()

    private fun stampBuilderPresentationTime(plan: CardPublicationPlan): Long {
        val presentationTimestampMs = nowMillis()
        stampPresentationTime(plan.builder, plan.decision.channelId, plan.decision.category, presentationTimestampMs)
        return presentationTimestampMs
    }

    private fun applyMessagingStyle(
        plan: CardPublicationPlan,
        sender: Person,
        presentationTimestampMs: Long,
        carriedHistory: List<NotificationCompat.MessagingStyle.Message>? = null,
        emojiArtwork: Uri? = null,
    ) {
        plan.builder.setStyle(
            cardContent.messagingStyle(
                plan.content,
                plan.decision.historyCap,
                carriedHistory = carriedHistory,
                sender = sender,
                newMessageTimestampMs = presentationTimestampMs,
                emojiArtwork = emojiArtwork,
                messageIdHex = plan.messageIdHex,
            ),
        )
    }

    private fun publishCardLocked(plan: CardPublicationPlan): Boolean {
        val notificationManager = NotificationManagerCompat.from(context)
        return ConversationCardPostSynchronizer.withLock(plan.tag, plan.id, ConversationCardOp.SHOW_NOTIFY) {
            if (!plan.showStillAllowed()) return@withLock false
            val messaging = plan.messaging
            if (messaging != null) {
                publishMessagingCardLocked(plan, messaging, notificationManager)
            } else {
                publishNonMessagingCardLocked(plan, notificationManager)
            }
        }
    }

    private fun publishMessagingCardLocked(
        plan: CardPublicationPlan,
        messaging: MessagingPostContext,
        notificationManager: NotificationManagerCompat,
    ): Boolean {
        val carried =
            if (plan.redactContent) {
                null
            } else {
                val replacingId = plan.messageIdHex?.takeIf(String::isNotBlank)?.takeIf { plan.replaceCurrentMessage }
                synchronized(UserEventNotificationGroup.mutationLock) {
                    publisher
                        .existingConversationMessages(plan.tag, plan.id, replacingMessageIdHex = replacingId)
                        ?.also { history ->
                            plan.onCarriedArtworkLease(retainNotificationEmojiHistoryArtwork(context, history))
                        }
                }
            }
        awaitShowBarrier(ConversationCardBarrier.AFTER_READ, plan.tag, plan.id)
        val presentationTimestampMs = stampBuilderPresentationTime(plan)
        // Keep the native conversation template for every message length. Switching
        // a long first message to expandable text moves the identity to a trailing
        // picture and loses Android's conversation presentation (#3505).
        applyMessagingStyle(plan, messaging.sender, presentationTimestampMs, carried, plan.emojiArtworkUri)
        awaitShowBarrier(ConversationCardBarrier.BEFORE_WRITE, plan.tag, plan.id)
        if (!plan.showStillAllowed()) return false
        val messageActions = plan.messageActions
        messageActions?.refreshInLock?.invoke()
        val hasCleanRetry =
            !carried.isNullOrEmpty() || plan.emojiArtworkUri != null || messageActions?.fallbackToTextChoices != null
        val buildRetry: (() -> Notification)? =
            {
                applyMessagingStyle(plan, messaging.sender, presentationTimestampMs)
                messageActions?.fallbackToTextChoices?.invoke()
                val cleanNotification = buildSettled(plan, afterOwnCancel = true)
                cleanNotification
            }.takeIf { hasCleanRetry }
        return postCardWithFallback(plan, notificationManager, buildSettled(plan), buildRetry)
    }

    private fun publishNonMessagingCardLocked(
        plan: CardPublicationPlan,
        notificationManager: NotificationManagerCompat,
    ): Boolean {
        val presentationTimestampMs = stampBuilderPresentationTime(plan)
        plan.shortcutReactorIdentity?.let { reactor ->
            plan.builder.setStyle(reactionStyle(plan.content, reactor, presentationTimestampMs))
        }
        val notification = buildSettled(plan)
        awaitShowBarrier(ConversationCardBarrier.BEFORE_WRITE, plan.tag, plan.id)
        if (!plan.showStillAllowed()) return false
        val buildRetry: (() -> Notification)? =
            {
                plan.builder
                    .setCustomContentView(null)
                    .setCustomBigContentView(null)
                    .setCustomHeadsUpContentView(null)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(plan.content.body))
                buildSettled(plan, afterOwnCancel = true)
            }.takeIf { plan.reactionInlineArtwork }
        return postCardWithFallback(plan, notificationManager, notification, buildRetry)
    }

    private fun postCardWithFallback(
        plan: CardPublicationPlan,
        notificationManager: NotificationManagerCompat,
        primaryNotification: Notification,
        buildRetry: (() -> Notification)?,
    ): Boolean {
        fun postAttempt(
            notification: Notification,
            mustBeLive: Boolean,
        ): NotificationCardWriteResult =
            publisher.postNotificationSafely(
                notificationManager,
                plan.tag,
                plan.id,
                notification,
                plan.writeObserver,
                mustBeLive = mustBeLive,
                hiddenShortcut = plan.hiddenShortcut,
                finalPostAllowed = plan.finalPostAllowed,
            )

        var result = postAttempt(primaryNotification, mustBeLive = plan.mustBeLive)
        if (result == NotificationCardWriteResult.FAILED) {
            publisher.cancelNotification(notificationManager, plan.tag, plan.id)
            if (buildRetry != null && plan.showStillAllowed()) {
                // This attempt owns the cancellation above, so a rewrite need not find its card live;
                // generation and dismissal gates still apply (#3712).
                result = postAttempt(buildRetry(), mustBeLive = false)
                if (result == NotificationCardWriteResult.FAILED) {
                    publisher.cancelNotification(notificationManager, plan.tag, plan.id)
                }
            }
        }
        if (result != NotificationCardWriteResult.WRITTEN) return false
        awaitShowBarrier(ConversationCardBarrier.AFTER_WRITE, plan.tag, plan.id)
        return publisher.retainPostedCardUnlessDismissed(plan.showToken, notificationManager, plan.tag, plan.id)
    }

    /**
     * #3311: gives a card first drawn without its conversation or sender picture the picture that became available
     * after the post, as one silent rewrite of the same live card. AppState calls this once the post-write avatar
     * prewarm has run. Only a still-live, rich, preview-allowed card for this message, and the app's latest write
     * for its key, is rewritten, through the same enrichment rewrite a late picture uses, so the card keeps its key,
     * text, history, timestamp and actions and alerts only once. The conversation shortcut is republished with the
     * picture on the same path, which reports its use once more, since the snapshot changed. The one-report rule
     * holds for a message whose pictures are unchanged. Dismissed, read, replaced, redacted and hidden-preview
     * cards are left alone, and [isRefreshCurrent] carries the caller's account, lock and post fences up to the
     * platform write. No picture is fetched or decrypted unless the card still qualifies. Returns whether the card
     * was rewritten.
     */
    internal suspend fun refreshLateIdentityImage(
        update: NotificationUpdateFfi,
        content: LocalNotificationContent,
        pictures: NotificationIdentityPictureSources,
        directShareEligible: Boolean,
        isRefreshCurrent: () -> Boolean,
    ): Boolean =
        withContext(Dispatchers.Default) {
            // Nothing is fetched or decrypted for a card that can no longer take it, and the card is checked again
            // once the pictures arrive, since it may have been dismissed, read or replaced meanwhile.
            val refreshable = { isRefreshCurrent() && refreshableIdentityCard(update, content) != null }
            val card = refreshableIdentityCard(update, content)?.notification?.takeIf { isRefreshCurrent() }
            val sources =
                if (content.isReactionPreview) {
                    pictures.copy(
                        conversationBitmap = null,
                        conversationUrl = null,
                        conversationLoader = null,
                        storedConversationLoader = null,
                        identityContact = null,
                    )
                } else {
                    pictures
                }
            val arrived =
                card?.let {
                    (arrivedPictures(sources) ?: unrecordedContactPictures(update, content, sources))
                        ?.takeIf { refreshable() }
                }
            if (arrived == null) {
                false
            } else {
                // A late picture is another platform write for the same card, so it takes a slot like the first,
                // but only once the card still qualifies. The lock section below checks it again.
                postPacer.awaitSlot()
                ConversationCardPostSynchronizer.withLock(
                    content.notificationTag,
                    content.notificationId,
                    ConversationCardOp.SHOW_ENRICH,
                ) {
                    val refresh =
                        LateIdentityRefresh(
                            update,
                            content,
                            arrived,
                            directShareEligible,
                            isRefreshCurrent,
                            sources.identityContact,
                        )
                    refreshableIdentityCard(update, content)
                        ?.takeIf { isRefreshCurrent() }
                        ?.let { live ->
                            if (content.isReactionPreview) {
                                rewriteWithLateReactorPicture(refresh, live, sources)
                            } else {
                                rewriteWithLatePictures(refresh, live)
                            }
                        } == true
                }
            }
        }

    /**
     * Applies the quiet flags at write time for a post that already decided to stay quiet, or whose ring a later
     * alert took while it waited for its pacer slot or card lock, and hands that claim back so the account may
     * ring later. The live same-key card is read here, under the card lock, so [quietWrite] sees the card the
     * platform is about to update. A retry that follows the presenter's own cancel of that card sets
     * [liveCardIsBeingCancelled], because the platform applies the cancel asynchronously and the card it still
     * lists is about to go, so the write is treated as a new post and keeps `setSilent`.
     */
    private fun NotificationCompat.Builder.settledForWrite(
        heldAlert: NotificationAlertReservation?,
        quiet: Boolean,
        replaceCurrentMessage: Boolean,
        notificationTag: String,
        notificationId: Int,
        liveCardIsBeingCancelled: Boolean = false,
    ): NotificationCompat.Builder {
        var superseded = false
        if (heldAlert != null && !heldAlert.stillHoldsTheRing()) {
            notificationDebug { "silent first post reason=Superseded" }
            heldAlert.release()
            superseded = true
        }
        if (!quiet && !superseded) return this
        val liveCard =
            if (liveCardIsBeingCancelled) {
                null
            } else {
                synchronized(UserEventNotificationGroup.mutationLock) {
                    publisher.activeConversationCard(notificationTag, notificationId)
                }
            }
        return quietWrite(replaceCurrentMessage, notificationId, liveCard)
    }

    internal fun isGroupInviteNotificationActive(update: NotificationUpdateFfi): Boolean =
        retirement.isGroupInviteNotificationActive(
            update = update,
        )

    internal fun isNotificationUpdateCurrentForEnrichment(update: NotificationUpdateFfi): Boolean =
        retirement.isNotificationUpdateCurrentForEnrichment(
            update = update,
        )

    private fun ChannelImportance.toCompatPriority(): Int =
        when (this) {
            ChannelImportance.HIGH -> NotificationCompat.PRIORITY_HIGH
            ChannelImportance.DEFAULT -> NotificationCompat.PRIORITY_DEFAULT
            ChannelImportance.LOW -> NotificationCompat.PRIORITY_LOW
        }

    fun cancel(
        notificationTag: String,
        notificationId: Int,
    ) = retirement.cancel(notificationTag, notificationId)

    /** Reads only the acted card's platform identity before dismissal is allowed to inspect siblings. */
    internal fun conversationCardMessageIdHex(
        notificationTag: String,
        notificationId: Int,
    ): String? = publisher.conversationCardMessageIdHex(notificationTag, notificationId)

    internal fun cancelRepliedConversationCardIfSameGeneration(
        notificationTag: String,
        notificationId: Int,
        repliedMessageIdHex: String?,
    ) = retirement.cancelRepliedConversationCardIfSameGeneration(notificationTag, notificationId, repliedMessageIdHex)

    internal fun cancelConversationCardIfSameGeneration(
        notificationTag: String,
        notificationId: Int,
        actedMessageIdHex: String?,
    ) = retirement.cancelConversationCardIfSameGeneration(notificationTag, notificationId, actedMessageIdHex)

    /**
     * Re-posts the (tag, id) notification carrying a RemoteInput history entry to clear
     * FLAG_LIFETIME_EXTENDED_BY_DIRECT_REPLY before cancelling. Rebuilt from the live card so a
     * surviving card stays functional. Skipped when [repliedMessageIdHex] no longer matches.
     */
    @SuppressLint("MissingPermission")
    fun markDirectReplyHandled(
        notificationTag: String,
        notificationId: Int,
        replyText: String,
        repliedMessageIdHex: String? = null,
    ): Boolean = replyCompletion.markDirectReplyHandled(notificationTag, notificationId, replyText, repliedMessageIdHex)

    /**
     * Clear a reaction chip's direct-reply lifetime extension only while the
     * live card still represents the message that offered the chip. A newer
     * message reuses the same notification key and must not inherit the old
     * reaction as RemoteInput history.
     */
    internal fun markReactionHandledIfSameGeneration(
        notificationTag: String,
        notificationId: Int,
        reactedMessageIdHex: String?,
        reaction: String,
    ): Boolean =
        replyCompletion.markReactionHandledIfSameGeneration(
            notificationTag,
            notificationId,
            reactedMessageIdHex,
            reaction,
        )

    /**
     * Re-post the (tag, id) conversation card after a direct reply failed
     * terminally, clearing the direct-reply lifetime extension the same way
     * [markDirectReplyHandled] does — but stamping [failureNotice] into the
     * RemoteInput history instead of the reply text, so the card reads as
     * not-sent while keeping its original actions (the user can tap Reply and
     * retype). Skipped when the live card is a newer generation than the
     * replied message: that newer post already cleared the extension, and a
     * failure line rendered over newer messages would mislabel them.
     */
    @SuppressLint("MissingPermission")
    fun markDirectReplyFailed(
        notificationTag: String,
        notificationId: Int,
        repliedMessageIdHex: String?,
        failureNotice: String,
    ): Boolean =
        replyCompletion.markDirectReplyFailed(
            notificationTag,
            notificationId,
            repliedMessageIdHex,
            failureNotice,
        )
}

private data class CardPublicationPlan(
    val messageIdHex: String?,
    val content: LocalNotificationContent,
    val decision: NotificationPostDecision,
    val builder: NotificationCompat.Builder,
    val showToken: ConversationCardShowToken,
    val writeObserver: (() -> Unit)?,
    val hiddenShortcut: (() -> ShortcutInfoCompat)?,
    val heldAlert: NotificationAlertReservation?,
    val silentPost: Boolean,
    val mustBeLive: Boolean,
    val redactContent: Boolean,
    val replaceCurrentMessage: Boolean,
    val showStillAllowed: () -> Boolean,
    val finalPostAllowed: () -> Boolean,
    val messaging: MessagingPostContext?,
    val messageActions: NotificationMessageActions?,
    val shortcutReactorIdentity: NotificationIdentityImage?,
    val reactionInlineArtwork: Boolean,
    val emojiArtworkUri: Uri?,
    val onCarriedArtworkLease: (AutoCloseable) -> Unit,
) {
    val tag: String get() = content.notificationTag
    val id: Int get() = content.notificationId
}

internal data class MessagingPostContext(
    val sender: Person,
    val shortcutId: String?,
    val conversationAvatarUrl: String?,
    val conversationAvatarBitmap: Bitmap?,
    val senderAvatarUrl: String?,
    val senderAvatarBitmap: Bitmap?,
    val identityContact: String?,
) {
    val requiresRemoteAvatarResolution: Boolean
        get() =
            (!conversationAvatarUrl.isNullOrBlank() && conversationAvatarBitmap == null) ||
                (!senderAvatarUrl.isNullOrBlank() && senderAvatarBitmap == null)
}

/**
 * One late identity-picture rewrite (#3311): the message, its posted content and the card's final pictures, and the
 * peer whose private picture the chat row shows, which the rewrite records when the card does not yet (#3635).
 */
internal data class LateIdentityRefresh(
    val update: NotificationUpdateFfi,
    val content: LocalNotificationContent,
    val pictures: Pair<Bitmap?, Bitmap?>,
    val directShareEligible: Boolean,
    val isCurrent: () -> Boolean,
    val identityContact: String?,
)

private const val AVATAR_NOTIFICATION_FETCH_TIMEOUT_MS = 2_500L

/** Bound for a late-refresh picture loader; it delays no other card, only this silent rewrite. */
internal const val GROUP_IDENTITY_LOAD_TIMEOUT_MS = 15_000L
internal const val EXTRA_CONTENT_REDACTED = "dev.ipf.whitenoise.android.notify.content_redacted"

private val notificationEnrichmentScope =
    CoroutineScope(
        SupervisorJob() +
            Dispatchers.Default +
            CoroutineName("notification-card-enrichment"),
    )

/**
 * The worker domain of a notification's conversation picture URL: a direct chat shows its sender's published
 * picture. A group's URL picture has bytes its host chooses, never a member, so it decodes single-use; a group's
 * encrypted image has no URL and comes from the conversation loader, in its conversation.
 */
internal fun notificationConversationDomain(update: NotificationUpdateFfi): MediaTrustDomain =
    if (update.isDm) {
        notificationSenderDomain(update)
    } else {
        MediaTrustDomain.Unique
    }

/** The worker domain of a notification's sender picture: a published kind-0 picture of the receiving account. */
internal fun notificationSenderDomain(update: NotificationUpdateFfi): MediaTrustDomain {
    val receiver = update.accountRef
    return MediaTrustDomain.publicProfiles(receiver)
}

/**
 * Resolves a picture URL to notification pixels, bounding the optional rich-card fetch. It decodes in the domain the
 * caller's scope declares for this slot, single-use when none is declared.
 */
private suspend fun resolveNotificationAvatarBitmap(url: String?): Bitmap? {
    val normalizedUrl = url?.takeUnless(String::isBlank)
    return normalizedUrl?.let { avatarUrl ->
        AvatarImageLoader.peekBitmap(avatarUrl)
            ?: withTimeoutOrNull(AVATAR_NOTIFICATION_FETCH_TIMEOUT_MS) {
                // Enrichment is detached from the first alert. This bound now
                // limits only the optional rich-card update.
                AvatarImageLoader.loadBitmap(avatarUrl, MediaTrustScope.declared() ?: MediaTrustDomain.Unique)
            }
    }
}
