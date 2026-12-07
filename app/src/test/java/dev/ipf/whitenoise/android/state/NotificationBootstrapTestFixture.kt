package dev.ipf.whitenoise.android.state

import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import dev.ipf.marmotkit.AccountAttentionSnapshotFfi
import dev.ipf.marmotkit.AccountAttentionSubscription
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberIdsFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentPageFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.AuditLogSettingsFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.marmotkit.CachedIdentityProjectionFfi
import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListPageDirectionFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.marmotkit.ChatListWindowSubscription
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.ChatsSubscription
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.DiagnosticsExporterStatusFfi
import dev.ipf.marmotkit.EventsSubscription
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.Nip46ErrorFfi
import dev.ipf.marmotkit.Nip46SessionFfi
import dev.ipf.marmotkit.Nip46StateFfi
import dev.ipf.marmotkit.Nip46StatusFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentationVersionFfi
import dev.ipf.marmotkit.PresentedChatListSnapshotFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.PushPlatformFfi
import dev.ipf.marmotkit.PushRegistrationFfi
import dev.ipf.marmotkit.PushRegistrationShareOutcomeFfi
import dev.ipf.marmotkit.PushRegistrationShareStatusFfi
import dev.ipf.marmotkit.PushRegistrationSyncResultFfi
import dev.ipf.marmotkit.RelayTelemetrySettingsFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.marmotkit.UsageDiagnosticsSettingsFfi
import dev.ipf.marmotkit.UsageDiagnosticsStatusFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationPostPacer
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

/** Marks a fixture call whose owning test coroutine is already advancing the paused main looper. */
private object MainLooperPumpingContext : CoroutineContext.Element {
    object Key : CoroutineContext.Key<MainLooperPumpingContext>

    override val key: CoroutineContext.Key<*> = Key
}

/** Typed-update fixture that preserves AppState startup, local MDK, and platform posting paths. */
@Suppress("LargeClass") // Bootstrap scenarios share one process-wide Marmot and notification fixture.
internal class NotificationBootstrapTestFixture(
    context: Context,
    initiallyFailSubscriptions: Boolean = false,
    initiallyBlockSubscriptions: Boolean = false,
    initiallyBlockSubscriptionsSynchronously: Boolean = false,
    initiallyBlockRuntimeStartSynchronously: Boolean = false,
    delayFirstNotificationDispatchAfterRuntimeStart: Boolean = false,
    receiverTimeoutMillis: Long = 100L,
    pushWakeNowMs: () -> Long = System::currentTimeMillis,
    bootstrapActionableTimeoutMillis: Long = 15_000L,
    notificationUsersHaveDisplayNames: Boolean = true,
    notificationReceiverHasDisplayName: Boolean = notificationUsersHaveDisplayNames,
    private val localDisplayName: String? = "Alice",
    previewText: String = "Delivered while bootstrap is still running",
    messageIdHex: String = "message-a",
    senderPictureUrl: String? = null,
    isDm: Boolean = false,
    private val accounts: List<AccountSummaryFfi> = emptyList(),
    initialActiveAccountRef: String? = accounts.firstOrNull()?.label.orEmpty(),
    private val groupMemberAccountRefs: Set<String> = emptySet(),
    private val chatListRows: List<ChatListRowFfi> = emptyList(),
    private val chatGroups: List<AppGroupRecordFfi> = emptyList(),
    private val markReadRow: ChatListRowFfi? = null,
    private val signInFailure: Throwable? = null,
    private val onSignInAccount: ((String) -> Unit)? = null,
    initialNotificationSettings: NotificationSettingsFfi? = null,
    private val onNip46Resume: ((String) -> Boolean)? = null,
    // Optional behavior hooks so worker/reconciliation tests can steer the FFI
    // boundary per call; every default preserves the fixture's original shape.
    private val onOnboardingSnapshot: (() -> OnboardingSnapshotFfi?)? = null,
    private val onAuditLogSettings: (() -> Unit)? = null,
    private val onPrivacyRuntimeConfig: (() -> Unit)? = null,
    private val onUsageDiagnosticsRead: (() -> Unit)? = null,
    private val onCreateIdentity: (() -> AccountSummaryFfi)? = null,
    private val onRuntimeStart: (() -> Unit)? = null,
    private val onListAccountsAfterStart: (() -> Unit)? = null,
    private val onUserProfile: ((accountIdHex: String) -> UserProfileMetadataFfi?)? = null,
    private val onChatList: ((accountRef: String) -> List<ChatListRowFfi>)? = null,
    // Separate activation's presented-row boundary from concurrent raw unread folds.
    private val onPresentedChatList: ((accountRef: String) -> List<ChatListRowFfi>)? = null,
    // Whole presented rows (with stored avatar assets) and their stored bytes, for first-frame avatar tests.
    private val onPresentedRows: ((accountRef: String) -> List<PresentedChatRowFfi>?)? = null,
    private val onReadAvatarAssets: ((accountRef: String, references: List<String>) -> List<AvatarBytesFfi>)? = null,
    private val onGroupMemberIdsPage: ((groupIds: List<String>) -> List<AppGroupMemberIdsFfi>)? = null,
    private val onMarkTimelineMessageRead: (() -> ChatListRowFfi?)? = null,
    private val onSetChatManuallyUnread: ((Boolean) -> ChatListRowFfi?)? = null,
    private val onSendText: ((accountRef: String, groupIdHex: String, text: String) -> SendSummaryFfi)? = null,
    private val onReactToMessage: (() -> SendSummaryFfi)? = null,
    private val onCatchUpAccounts: (() -> Unit)? = null,
    private val emitStartupNotification: Boolean = true,
    private val onSetNativePushEnabled: ((accountRef: String, enabled: Boolean) -> NotificationSettingsFfi)? = null,
    private val onClearPushRegistration: ((accountRef: String) -> PushRegistrationShareOutcomeFfi)? = null,
    private val onUpsertPushRegistration: ((accountRef: String) -> Unit)? = null,
    private val onNotificationSettings: ((accountRef: String) -> NotificationSettingsFfi?)? = null,
    private val onChatNotificationSettings: ((String, String) -> ChatNotificationSettingsFfi)? = null,
    private val onSetChatMuted: ((String, String, Long?) -> ChatNotificationSettingsFfi)? = null,
    nativePushFallbackPlatform: NativePushFallbackPlatform = AndroidNativePushFallbackPlatform(context),
    pushServerConfigProvider: () -> PushServerConfig? = PushServerConfig::current,
    fcmTokenReader: suspend () -> String? = { null },
    nativePushCapabilityResolver: (PushServerConfig?) -> NativePushCapability = {
        NativePushCapability.MissingPushServerConfiguration
    },
    private val onDisplayName: ((call: Int, accountIdHex: String) -> String?)? = null,
    private val accountIdHexResolver: suspend (String) -> String? = { null },
    private val markdownDocumentFactory: ((String?) -> MarkdownDocumentFfi)? = null,
    private val profileRefreshRequest: (suspend (String) -> Unit)? = null,
    private val timelinePage: TimelinePageFfi? = null,
    // Per-call timeline and read-state hooks for deletion and read-gate scenarios (#3323, #2065).
    private val onTimelineMessages: ((accountRef: String, groupIdHex: String) -> TimelinePageFfi?)? = null,
    // The whole query, for scenarios whose answer depends on the requested window, such as its limit.
    private val onTimelineQuery: ((accountRef: String, query: TimelineMessageQueryFfi) -> TimelinePageFfi?)? = null,
    private val onChatListRow: ((accountRef: String, groupIdHex: String) -> ChatListRowFfi?)? = null,
    private val onGroupDetails: ((accountRef: String, groupIdHex: String) -> GroupDetailsFfi?)? = null,
    private val messageRecords: List<AppMessageRecordFfi> = emptyList(),
    // Newest-first attachment history the receipt scheduler pages through (#3308).
    private val attachmentHistory: List<AttachmentEntryFfi> = emptyList(),
    // Continuation reads answered as RestartRequired first, as when history changes under the cursor.
    attachmentHistoryRestarts: Int = 0,
    private val profileImageDownload: ((url: String, maxBytes: ULong) -> ByteArray)? = null,
    notificationFirstPostTimingObserver: ((NotificationFirstPostTimingEvent) -> Unit)? = null,
    notificationDispatcher: CoroutineDispatcher = Dispatchers.IO,
    marmotIoDispatcher: CoroutineDispatcher = Dispatchers.IO,
    pushWakeStorageDispatcher: CoroutineDispatcher = Dispatchers.IO,
    schedulePushWakeRecovery: () -> Boolean = { true },
    groupIdHex: String = "group-a",
) {
    init {
        // The app state posts through the process-wide write pacer. Its real-time pacing is not what these scenarios
        // check, so it lets their writes through at once until close.
        runBlocking { NotificationPostPacer.shared.setUnpacedForTests(true) }
    }

    private val appContext = context.applicationContext
    private val updates = Channel<NotificationUpdateFfi>(Channel.UNLIMITED)
    private val subscriptionGate =
        CompletableDeferred<Unit>().also { gate ->
            if (!initiallyBlockSubscriptions) gate.complete(Unit)
        }
    private val synchronousSubscriptionGate =
        CountDownLatch(if (initiallyBlockSubscriptionsSynchronously) 1 else 0)
    private val runtimeStartGate =
        CountDownLatch(if (initiallyBlockRuntimeStartSynchronously) 1 else 0)
    private val subscriberAttached = AtomicBoolean(false)
    private val emittedPostStartUpdate = AtomicBoolean(false)
    private val runtimeStarted = AtomicBoolean(false)
    private val notificationDispatchGate =
        PostStartNotificationDispatchGate(runtimeStarted, delegate = notificationDispatcher).takeIf {
            delayFirstNotificationDispatchAfterRuntimeStart
        }
    private val subscriptionFailures = AtomicBoolean(initiallyFailSubscriptions)
    private val consumedUpdates = AtomicInteger(0)
    private val receiverTimeoutMillisState = AtomicLong(receiverTimeoutMillis)
    private val notificationSettingsState =
        ConcurrentHashMap<String, NotificationSettingsFfi>().apply {
            accounts.forEach { account -> put(account.label, defaultNotificationSettings(account.label)) }
            initialNotificationSettings?.let { settings -> put(settings.accountRef, settings) }
        }

    val runtimeStartCalls = AtomicInteger(0)
    val identityProjectionPages = CopyOnWriteArrayList<List<String>>()
    val subscriptionCalls = AtomicInteger(0)
    val localSnapshotSubscriptionCalls = AtomicInteger(0)
    val localSnapshotGroupSubscriptionCalls = AtomicInteger(0)
    val localSnapshotReadCalls = AtomicInteger(0)
    val directChatListCalls = AtomicInteger(0)
    val memberProjectionCalls = AtomicInteger(0)
    val signerRegistrationCalls = AtomicInteger(0)
    val signInRequests = CopyOnWriteArrayList<String>()
    val markReadRequests = CopyOnWriteArrayList<Triple<String, String, String>>()
    val markReadCalls = AtomicInteger(0)
    val manualUnreadWrites = CopyOnWriteArrayList<Triple<String, String, Boolean>>()
    val sendTextCalls = AtomicInteger(0)
    val reactToMessageCalls = AtomicInteger(0)
    val npubCalls = AtomicInteger(0)
    val senderDisplayNameCalls = AtomicInteger(0)
    val nativePushSettingWrites = CopyOnWriteArrayList<Pair<String, Boolean>>()
    val clearedPushRegistrations = CopyOnWriteArrayList<String>()
    val upsertedPushRegistrations = CopyOnWriteArrayList<String>()
    val upsertedPushTokens = CopyOnWriteArrayList<String>()
    val markdownParseCalls = AtomicInteger(0)
    val notificationTimelineCalls = AtomicInteger(0)
    val notificationMessageHistoryCalls = AtomicInteger(0)
    val notificationGroupDetailsCalls = AtomicInteger(0)
    val attachmentHistoryPageCalls = AtomicInteger(0)
    private val attachmentHistoryRestartsLeft = AtomicInteger(attachmentHistoryRestarts)
    val listMediaCalls = AtomicInteger(0)

    /** How many times the app read the native unread summary, which this fixture never scripts. */
    val accountUnreadSummaryCalls = AtomicInteger(0)

    private val runtimeEventLock = Any()
    private val runtimeEventSubscribers = mutableSetOf<Channel<MarmotEventFfi>>()
    private var runtimeEventSourceClosed = false

    /** How many runtime event subscriptions the app opened. */
    val eventsSubscriptions =
        java.util.concurrent.atomic
            .AtomicInteger()

    /** Opened runtime event subscriptions whose explicit disposal has completed. */
    val destroyedEventSubscriptions = AtomicInteger(0)

    /** Successful runtime event subscriptions opened before the runtime starts. */
    val eventsSubscriptionsBeforeStart = AtomicInteger(0)

    /** One-based runtime event subscription attempt to fail, or zero. */
    val failEventSubscriptionNumber = AtomicInteger(0)

    /** Emits one runtime event on the firehose, as MDK does for every delivered message. */
    fun emitRuntimeEvent(event: MarmotEventFfi) {
        synchronized(runtimeEventLock) {
            runtimeEventSubscribers.forEach { check(it.trySend(event).isSuccess) }
        }
    }

    /** Ends each current subscription after its queued events. New receivers get a fresh stream. */
    fun endRuntimeEventStreams() {
        synchronized(runtimeEventLock) {
            val subscribers = runtimeEventSubscribers.toList()
            runtimeEventSubscribers.clear()
            subscribers.forEach { it.close() }
        }
    }

    /** How many chat-list row reads the app made, such as the notification read-state check. */
    val chatListRowCalls = AtomicInteger(0)

    @Volatile
    var receiverWasAttachedAtPostStartEmission = false
        private set

    @Volatile
    var channelsWereReadyAtPostStartEmission = false
        private set

    val update =
        NotificationUpdateFfi(
            notificationKey = "startup:account-a:$messageIdHex",
            conversationKey = "conversation:account-a:$groupIdHex",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            trafficClass = NotificationTrafficClassFfi.STANDARD,
            accountRef = "account-a",
            accountIdHex = "account-a",
            groupIdHex = groupIdHex,
            groupName = "General".takeUnless { isDm },
            isDm = isDm,
            isMention = false,
            messageIdHex = messageIdHex,
            sender =
                NotificationUserFfi(
                    accountIdHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                    displayName = "Alice".takeIf { notificationUsersHaveDisplayNames },
                    pictureUrl = senderPictureUrl,
                ),
            receiver =
                NotificationUserFfi(
                    accountIdHex = "self",
                    displayName = "Me".takeIf { notificationReceiverHasDisplayName },
                    pictureUrl = null,
                ),
            previewText = previewText,
            reactionEmoji = null,
            reactedToPreview = null,
            timestampMs = 1_982L,
            isFromSelf = false,
            sticker = null,
        )

    /** Identifies only this fixture's platform card, including scenarios that isolate their conversation. */
    val notificationCardKey
        get() = LocalNotificationFormatter.conversationDismissalKey(update.accountRef, update.groupIdHex)

    private val marmot =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            // Kotlin value-class parameters mangle JVM method names (for example,
            // `messages-HqaIMu8` and `downloadProfileImage-z13BHRw`). Tests route
            // on the source-level Marmot method so these real bridge calls reach
            // their intended fakes.
            when (method.name.substringBefore('-')) {
                "onboardingRecoveryRequired" -> false
                "onboardingSnapshot" -> onOnboardingSnapshot?.invoke()
                "start" -> {
                    runtimeStartCalls.incrementAndGet()
                    runtimeStartGate.await()
                    onRuntimeStart?.invoke()
                    runtimeStarted.set(true)
                    Unit
                }
                "catchUpAccounts" -> {
                    val hook =
                        onCatchUpAccounts
                            ?: throw UnsupportedOperationException("Unexpected Marmot call: catchUpAccounts")
                    hook()
                }
                "telemetryInstallId" -> "test-install"
                "setRelayTelemetryRuntimeConfig" -> {
                    onPrivacyRuntimeConfig?.invoke()
                    Unit
                }
                "setProductAnalyticsRuntimeConfig" -> Unit
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "setAuditLogSource", "setAuditOtlpConfigV5" -> arguments?.first()
                "usageDiagnosticsSettings" -> {
                    onUsageDiagnosticsRead?.invoke()
                    emitAtFirstPostStartFfiBoundary()
                    UsageDiagnosticsSettingsFfi(
                        decision = UsageDiagnosticsDecisionFfi.DECLINED,
                        policyRevision = "test-policy",
                        registryRevision = "test-registry",
                        updatedAtMs = 0L,
                        previouslyEnabled = false,
                    )
                }
                "usageDiagnosticsStatus" ->
                    UsageDiagnosticsStatusFfi(
                        consent = UsageDiagnosticsDecisionFfi.DECLINED,
                        telemetry = DiagnosticsExporterStatusFfi.DISABLED,
                        productAnalytics = DiagnosticsExporterStatusFfi.UNSUPPORTED_BUILD,
                        queuedEvents = 0uL,
                        droppedEvents = 0uL,
                        acceptedBatches = 0uL,
                        failedBatches = 0uL,
                    )
                "relayTelemetrySettings" -> {
                    emitAtFirstPostStartFfiBoundary()
                    RelayTelemetrySettingsFfi(exportEnabled = false, exportIntervalSeconds = 60uL)
                }
                "auditLogSettings" -> {
                    onAuditLogSettings?.invoke()
                    AuditLogSettingsFfi(enabled = false)
                }
                "setAuditLogSettings" -> arguments?.first()
                "subscribeEvents" -> openRuntimeEventSubscription()
                "chatNotificationSettings" -> {
                    val accountRef = arguments?.get(0) as String
                    val groupIdHex = arguments[1] as String
                    onChatNotificationSettings?.invoke(accountRef, groupIdHex)
                        ?: ChatNotificationSettingsFfi(
                            accountRef = accountRef,
                            accountIdHex = "account-a",
                            groupIdHex = groupIdHex,
                            muted = false,
                            mutedUntilMs = null,
                            updatedAtMs = 0L,
                        )
                }
                "setChatMuted" ->
                    onSetChatMuted?.invoke(
                        arguments?.get(0) as String,
                        arguments[1] as String,
                        arguments[2] as Long?,
                    ) ?: throw UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                "groupRecoveryStatus" ->
                    GroupRecoveryStatusFfi(
                        groupIdHex = arguments?.get(1) as String,
                        automaticRecoveryFailed = false,
                        pendingReinvites = 0u,
                        failedReinvites = 0u,
                        rejoinInvitations = emptyList(),
                    )
                "notificationSettings" -> {
                    val accountRef = arguments?.get(0) as String
                    onNotificationSettings?.invoke(accountRef)
                        ?: notificationSettingsState.computeIfAbsent(accountRef, ::defaultNotificationSettings)
                }
                "setLocalNotificationsEnabled" -> {
                    val accountRef = arguments?.get(0) as String
                    val enabled = arguments[1] as Boolean
                    val current = notificationSettingsState.computeIfAbsent(accountRef, ::defaultNotificationSettings)
                    NotificationSettingsFfi(
                        accountRef = accountRef,
                        accountIdHex = current.accountIdHex,
                        localNotificationsEnabled = enabled,
                        nativePushEnabled = current.nativePushEnabled,
                    ).also { notificationSettingsState[accountRef] = it }
                }
                "setNativePushEnabled" -> {
                    val accountRef = arguments?.get(0) as String
                    val enabled = arguments[1] as Boolean
                    nativePushSettingWrites += accountRef to enabled
                    val current = notificationSettingsState.computeIfAbsent(accountRef, ::defaultNotificationSettings)
                    val updated =
                        onSetNativePushEnabled?.invoke(accountRef, enabled)
                            ?: NotificationSettingsFfi(
                                accountRef = accountRef,
                                accountIdHex = current.accountIdHex,
                                localNotificationsEnabled = current.localNotificationsEnabled,
                                nativePushEnabled = enabled,
                            )
                    notificationSettingsState[accountRef] = updated
                    updated
                }
                "clearPushRegistration" -> {
                    val accountRef = arguments?.get(0) as String
                    clearedPushRegistrations += accountRef
                    onClearPushRegistration?.invoke(accountRef) ?: completePushRegistrationClear()
                }
                "upsertPushRegistration" -> {
                    val accountRef = arguments?.get(0) as String
                    upsertedPushRegistrations += accountRef
                    upsertedPushTokens += arguments[2] as String
                    // A failing hook resumes the call with its error, as the binding does, so callers see its type.
                    runCatching { onUpsertPushRegistration?.invoke(accountRef) }
                        .exceptionOrNull()
                        ?.let { return@newProxyInstance failSuspendedNativeCall(arguments, it) }
                    PushRegistrationSyncResultFfi(
                        registration =
                            PushRegistrationFfi(
                                accountRef,
                                notificationSettings(accountRef).accountIdHex,
                                PushPlatformFfi.FCM,
                                arguments[2] as String,
                                arguments[3] as String,
                                arguments[4] as String?,
                                0L,
                                0L,
                                null,
                            ),
                        share = completePushRegistrationClear(),
                    )
                }
                "setChatManuallyUnread" -> {
                    val account = arguments?.get(0) as String
                    val group = arguments[1] as String
                    val marked = arguments[2] as Boolean
                    manualUnreadWrites += Triple(account, group, marked)
                    val hook =
                        onSetChatManuallyUnread
                            ?: throw UnsupportedOperationException("Unexpected Marmot call: setChatManuallyUnread")
                    hook(marked)
                }
                "markTimelineMessageRead" -> {
                    markReadCalls.incrementAndGet()
                    markReadRequests +=
                        Triple(arguments!![0] as String, arguments[1] as String, arguments[2] as String)
                    if (onMarkTimelineMessageRead != null) onMarkTimelineMessageRead.invoke() else markReadRow
                }
                "sendText" -> {
                    sendTextCalls.incrementAndGet()
                    val hook = onSendText ?: throw UnsupportedOperationException("Unexpected Marmot call: sendText")
                    hook(arguments?.get(0) as String, arguments[1] as String, arguments[2] as String)
                }
                "reactToMessage" -> {
                    reactToMessageCalls.incrementAndGet()
                    val hook =
                        onReactToMessage
                            ?: throw UnsupportedOperationException("Unexpected Marmot call: reactToMessage")
                    hook()
                }
                "groupMembers" -> {
                    val accountRef = arguments?.get(0) as String
                    // A loaded roster missing the querying account suppresses that
                    // row's unread count, so answer with the account itself.
                    accounts
                        .filter { it.label == accountRef || it.label in groupMemberAccountRefs }
                        .map { member ->
                            AppGroupMemberRecordFfi(
                                memberIdHex = member.accountIdHex,
                                account = member.label,
                                local = true,
                            )
                        }
                }
                "npub" -> {
                    npubCalls.incrementAndGet()
                    "npub1coldidentityfallback"
                }
                "createIdentity" -> checkNotNull(onCreateIdentity) { "Unexpected identity creation" }.invoke()
                "listAccounts" -> {
                    if (runtimeStarted.get()) onListAccountsAfterStart?.invoke()
                    accounts.toList()
                }
                "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(false, 2_000uL, 300uL, 40uL)
                "setAttachmentDownloadPolicy" -> Unit
                "beginAttachmentPermissionUpdate" -> "fixture-permission-generation"
                "setAttachmentAutomaticPermission" -> true
                "attachmentHistoryVersion" -> allocateWithoutConstructor(FixtureHistoryVersion::class.java)
                "attachmentHistoryPage" -> {
                    attachmentHistoryPageCalls.incrementAndGet()
                    val limit = (arguments!![2] as Number).toInt()
                    val start = (arguments[3] as? FixtureHistoryCursor)?.offset ?: 0
                    val end = minOf(attachmentHistory.size, start + limit)
                    val more = end < attachmentHistory.size
                    val restart = start > 0 && attachmentHistoryRestartsLeft.getAndUpdate { maxOf(0, it - 1) } > 0
                    if (restart) {
                        AttachmentPageReadFfi.RestartRequired
                    } else {
                        AttachmentPageReadFfi.Page(
                            AttachmentPageFfi(
                                entries = attachmentHistory.subList(start, end),
                                version = allocateWithoutConstructor(FixtureHistoryVersion::class.java),
                                nextCursor = if (more) historyCursor(end) else null,
                                hasMore = more,
                            ),
                        )
                    }
                }
                "listMedia" -> {
                    listMediaCalls.incrementAndGet()
                    emptyList<Any>()
                }
                "openChatListWindow" -> {
                    val view = arguments?.get(1) as ChatListViewFfi
                    if (view == ChatListViewFfi.CHATS) localSnapshotSubscriptionCalls.incrementAndGet()
                    emptyChatListWindow(view)
                }
                "subscribeAccountAttention" -> emptyAccountAttentionSubscription()
                "accountUnreadSummary" -> {
                    // Counted, then refused like any unscripted call, so existing scenarios keep their behavior.
                    accountUnreadSummaryCalls.incrementAndGet()
                    throw UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                }
                "subscribeChats" -> {
                    localSnapshotGroupSubscriptionCalls.incrementAndGet()
                    emptyChatsSubscription()
                }
                "chatList" -> {
                    directChatListCalls.incrementAndGet()
                    onChatList?.invoke(arguments?.get(0) as String) ?: chatListRows
                }
                "presentedChatList" -> {
                    directChatListCalls.incrementAndGet()
                    val accountRef = arguments?.get(0) as String
                    onPresentedRows?.invoke(accountRef)?.let { rows ->
                        presentedChatListSnapshot(emptyList()).copy(rows = rows)
                    } ?: presentedChatListSnapshot(
                        onPresentedChatList?.invoke(accountRef) ?: onChatList?.invoke(accountRef) ?: chatListRows,
                    )
                }
                "presentedChatListRow" -> {
                    val accountRef = arguments?.get(0) as String
                    val groupId = arguments[1] as String
                    val rows = onPresentedRows?.invoke(accountRef) ?: presentedChatListSnapshot(chatListRows).rows
                    rows.firstOrNull { it.row.groupIdHex == groupId }
                }
                "readAvatarAssets" -> {
                    @Suppress("UNCHECKED_CAST")
                    val references = arguments?.get(1) as List<String>
                    onReadAvatarAssets?.invoke(arguments[0] as String, references) ?: emptyList<AvatarBytesFfi>()
                }
                "requestAvatarAssets" -> emptyList<AvatarAssetFfi>()
                "timelineMessages" -> {
                    notificationTimelineCalls.incrementAndGet()
                    val query = arguments?.get(1) as TimelineMessageQueryFfi
                    onTimelineQuery?.invoke(arguments[0] as String, query)
                        ?: onTimelineMessages?.invoke(arguments[0] as String, query.groupIdHex.orEmpty())
                        ?: timelinePage
                        // An exhausted, empty page: recovery probes conclude
                        // NotCommitted deterministically instead of erroring.
                        ?: TimelinePageFfi(messages = emptyList(), hasMoreBefore = false, hasMoreAfter = false)
                }
                "messages" -> {
                    notificationMessageHistoryCalls.incrementAndGet()
                    messageRecords
                }
                "parseMarkdown" -> {
                    markdownParseCalls.incrementAndGet()
                    val raw = arguments?.firstOrNull() as? String
                    markdownDocumentFactory?.invoke(raw) ?: markdownDocument(raw)
                }
                "groupMemberIdsPage" -> {
                    memberProjectionCalls.incrementAndGet()
                    @Suppress("UNCHECKED_CAST")
                    val groupIds = arguments?.get(1) as List<String>
                    onGroupMemberIdsPage?.invoke(groupIds) ?: emptyList<AppGroupMemberIdsFfi>()
                }
                "userProfile" -> onUserProfile?.invoke(arguments?.first() as String)
                "cachedIdentityProjections" -> {
                    @Suppress("UNCHECKED_CAST")
                    val ids = arguments?.first() as List<String>
                    identityProjectionPages += ids.toList()
                    ids.map { id ->
                        CachedIdentityProjectionFfi(
                            requestedId = id,
                            accountIdHex = id.lowercase(),
                            localLabel = null,
                            profile = onUserProfile?.invoke(id),
                            resolvedName = onDisplayName?.invoke(0, id) ?: localDisplayName,
                        )
                    }
                }
                "downloadProfileImage" -> {
                    val download = profileImageDownload ?: error("Unexpected Marmot call: downloadProfileImage")
                    download(arguments?.get(0) as String, (arguments[1] as Long).toULong())
                }
                "groupDetails" -> {
                    notificationGroupDetailsCalls.incrementAndGet()
                    onGroupDetails?.invoke(arguments?.get(0) as String, arguments[1] as String)
                        ?: throw UnsupportedOperationException(
                            "Notification avatar group details are unavailable in this fixture",
                        )
                }
                "displayName" -> {
                    val accountIdHex = arguments?.firstOrNull() as String
                    val call =
                        if (accountIdHex == update.sender.accountIdHex) {
                            senderDisplayNameCalls.incrementAndGet()
                        } else {
                            0
                        }
                    onDisplayName?.invoke(call, accountIdHex) ?: localDisplayName
                }
                "nip46Resume" -> {
                    val accountRef = arguments?.first() as String
                    try {
                        if (onNip46Resume?.invoke(accountRef) == true) {
                            allocateWithoutConstructor(FixtureRemoteSignerSession::class.java)
                        } else {
                            failSuspendedNativeCall(arguments, MarmotKitException.Nip46(Nip46ErrorFfi.Unavailable()))
                        }
                    } catch (error: MarmotKitException.Nip46) {
                        failSuspendedNativeCall(arguments, error)
                    }
                }
                "registerExternalSigner" -> {
                    signerRegistrationCalls.incrementAndGet()
                    Unit
                }
                "signInAccount" -> {
                    val accountRef = arguments?.first() as String
                    signInRequests += accountRef
                    signInFailure?.let { throw it }
                    onSignInAccount?.invoke(accountRef)
                    accounts.first { it.label == accountRef }
                }
                "chatListRow" -> {
                    chatListRowCalls.incrementAndGet()
                    onChatListRow?.invoke(arguments?.get(0) as String, arguments[1] as String)
                }
                "toString" -> "NotificationBootstrapMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
            }
        } as MarmotInterface

    val appState =
        WhiteNoiseAppState(
            context = appContext,
            draftStore = DraftStore(EmptyDraftPersistence),
            accountIdHexResolver = accountIdHexResolver,
            accounts = emptyList(),
            activeAccountRef = initialActiveAccountRef,
            profileReader = if (profileRefreshRequest != null) { _ -> null } else null,
            profileRefreshRequest = profileRefreshRequest,
            marmotRuntimeFactory = { AppMarmotRuntime(rootPath = "test", marmot = marmot) },
            notificationSubscriber = { subscribe() },
            notificationDispatcher = notificationDispatchGate ?: notificationDispatcher,
            marmotIoDispatcher = marmotIoDispatcher,
            notificationReceiverTimeoutMillis = receiverTimeoutMillisState::get,
            pushWakeNowMs = pushWakeNowMs,
            pushWakeStorageDispatcher = pushWakeStorageDispatcher,
            schedulePushWakeRecovery = schedulePushWakeRecovery,
            bootstrapActionableTimeoutMillis = { bootstrapActionableTimeoutMillis },
            nativePushFallbackPlatform = nativePushFallbackPlatform,
            pushServerConfigProvider = pushServerConfigProvider,
            fcmTokenReader = fcmTokenReader,
            nativePushCapabilityResolver = nativePushCapabilityResolver,
            notificationFirstPostTimingObserver = notificationFirstPostTimingObserver,
        )

    /** Creates the inert chat-list window used by bootstrap tests; only the active view carries rows. */
    private fun emptyChatListWindow(view: ChatListViewFfi): ChatListWindowSubscription =
        allocateWithoutConstructor(EmptyChatListWindow::class.java).apply {
            onSnapshot = localSnapshotReadCalls::incrementAndGet
            this.view = view
            rows = if (view == ChatListViewFfi.CHATS) chatListRows else emptyList()
        }

    /** Creates an inert attention summary that reports nothing and ends immediately. */
    private fun emptyAccountAttentionSubscription(): AccountAttentionSubscription {
        val subscription = allocateWithoutConstructor(EmptyAccountAttentionSubscription::class.java)
        return subscription
    }

    /** Supplies an inert local group snapshot without a native pointer. */
    private fun emptyChatsSubscription(): ChatsSubscription =
        allocateWithoutConstructor(EmptyChatsSubscription::class.java).apply {
            onSnapshot = localSnapshotReadCalls::incrementAndGet
            groups = chatGroups
        }

    /** Keeps existing bootstrap tests on locally enabled notifications with native push off. */
    private fun defaultNotificationSettings(accountRef: String) =
        NotificationSettingsFfi(
            accountRef = accountRef,
            accountIdHex = "account-a",
            localNotificationsEnabled = true,
            nativePushEnabled = false,
        )

    /** Returns the fixture's authoritative per-account notification state. */
    fun notificationSettings(accountRef: String): NotificationSettingsFfi =
        notificationSettingsState
            .computeIfAbsent(accountRef, ::defaultNotificationSettings)

    /** Replaces one account's authoritative settings without affecting another fixture account. */
    fun replaceNotificationSettings(settings: NotificationSettingsFfi) {
        notificationSettingsState[settings.accountRef] = settings
    }

    /** Builds the successful empty sharing result used by uncustomized registration clears. */
    private fun completePushRegistrationClear() =
        PushRegistrationShareOutcomeFfi(
            status = PushRegistrationShareStatusFfi.COMPLETE,
            attemptedGroups = 0u,
            succeededGroups = 0u,
            failedGroups = 0u,
            pendingGroups = 0u,
        )

    /** UniFFI's no-pointer constructor registers Android's cleaner, which the
     * Robolectric JVM module boundary cannot access. These inert subclasses
     * override every exercised method, so bypassing that native-only setup is
     * the faithful local-projection fake and never allocates a native handle. */
    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> allocateWithoutConstructor(type: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
    }

    private class FixtureRemoteSignerSession : Nip46SessionFfi(NoPointer) {
        override fun status() = Nip46StatusFfi(Nip46StateFfi.UNAVAILABLE, null, null, null, 0u)

        override fun close() = Unit
    }

    /** One immutable attachment history generation that owns no native handle. */
    private class FixtureHistoryVersion : AttachmentHistoryVersion(NoPointer) {
        /** Every page of this fixture reads the same generation. */
        override fun changeSince(previous: AttachmentHistoryVersion) = AttachmentHistoryChangeFfi.UNCHANGED

        /** The fixture version owns no native handle. */
        override fun close() = Unit
    }

    /** Allocates a page boundary at [offset] without a native handle. */
    private fun historyCursor(offset: Int): AttachmentHistoryCursor {
        val cursor = allocateWithoutConstructor(FixtureHistoryCursor::class.java)
        cursor.offset = offset
        return cursor
    }

    /** A page boundary into [attachmentHistory], allocated without a native handle. */
    private class FixtureHistoryCursor : AttachmentHistoryCursor(NoPointer) {
        var offset = 0

        /** The fixture cursor owns no native handle. */
        override fun close() = Unit
    }

    private class EmptyChatListWindow : ChatListWindowSubscription(NoPointer) {
        lateinit var onSnapshot: () -> Unit
        lateinit var view: ChatListViewFfi
        lateinit var rows: List<ChatListRowFfi>

        /** Returns the fixture's complete initial window replacement. */
        override fun snapshot(): ChatListWindowSnapshotFfi {
            onSnapshot()
            return ChatListWindowSnapshotFfi(
                subscriptionGeneration = "notification-bootstrap",
                sequence = 0u,
                view = view,
                rows = presentedChatListSnapshot(rows).rows,
                hasMoreBefore = false,
                hasMoreAfter = false,
                anchor = ChatListAnchorOutcomeFfi.Top,
            )
        }

        /** Ends immediately because bootstrap cases do not require live list updates. */
        override suspend fun next(): ChatListWindowSnapshotFfi? = null

        /** Commands echo the initial replacement. */
        override suspend fun page(
            sequence: ULong,
            direction: ChatListPageDirectionFfi,
            count: UInt,
        ): ChatListWindowSnapshotFfi = snapshot()

        /** Anchor reports echo the initial replacement. */
        override suspend fun setVisibleAnchor(
            sequence: ULong,
            groupIdHex: String,
        ): ChatListWindowSnapshotFfi = snapshot()

        /** Return-to-top echoes the initial replacement. */
        override suspend fun returnToTop(sequence: ULong): ChatListWindowSnapshotFfi = snapshot()

        override fun close() = Unit
    }

    private class EmptyAccountAttentionSubscription : AccountAttentionSubscription(NoPointer) {
        /** No account has a summary in bootstrap fixtures. */
        override fun snapshot(): AccountAttentionSnapshotFfi? = null

        /** Ends immediately so the mirror does not hold the fixture open. */
        override suspend fun next(): AccountAttentionSnapshotFfi? = null

        override fun close() = Unit
    }

    private fun openRuntimeEventSubscription(): EventsSubscription =
        synchronized(runtimeEventLock) {
            if (runtimeEventSourceClosed) throw CancellationException("test complete")
            val attempt = eventsSubscriptions.incrementAndGet()
            if (failEventSubscriptionNumber.compareAndSet(attempt, 0)) error("fixture event stream unavailable")
            val channel = Channel<MarmotEventFfi>(Channel.UNLIMITED)
            runtimeEventSubscribers.add(channel)
            if (!runtimeStarted.get()) eventsSubscriptionsBeforeStart.incrementAndGet()
            allocateWithoutConstructor(FixtureEventsSubscription::class.java).apply {
                events = channel
                onDestroy = {
                    synchronized(runtimeEventLock) { runtimeEventSubscribers.remove(channel) }
                    channel.cancel()
                    destroyedEventSubscriptions.incrementAndGet()
                }
            }
        }

    /** A receiver has its own queue, like MDK's broadcast subscription. */
    private class FixtureEventsSubscription : EventsSubscription(NoPointer) {
        lateinit var events: Channel<MarmotEventFfi>
        lateinit var onDestroy: () -> Unit

        /** Waits for the next emitted runtime event. */
        override suspend fun next(): MarmotEventFfi? {
            val result = events.receiveCatching()
            result.exceptionOrNull()?.let { throw it }
            return result.getOrNull()
        }

        /** Records explicit disposal without holding a native handle. */
        override fun destroy() = onDestroy()

        /** Holds no native handle. */
        override fun close() = Unit
    }

    private class EmptyChatsSubscription : ChatsSubscription(NoPointer) {
        lateinit var onSnapshot: () -> Unit
        lateinit var groups: List<AppGroupRecordFfi>

        override fun snapshot(): List<AppGroupRecordFfi> {
            onSnapshot()
            return groups
        }

        override fun close() = Unit
    }

    /** Releases both asynchronous and synchronous subscription failure gates. */
    fun allowSubscriptions(recoveryTimeoutMillis: Long? = null) {
        recoveryTimeoutMillis?.let(receiverTimeoutMillisState::set)
        subscriptionFailures.set(false)
        synchronousSubscriptionGate.countDown()
        subscriptionGate.complete(Unit)
    }

    /** Releases a synchronously blocked Marmot runtime start. */
    fun allowRuntimeStart() {
        runtimeStartGate.countDown()
    }

    /** Runs the production bootstrap while pumping Robolectric's paused main looper. */
    suspend fun bootstrap() {
        runWithMainLooperPumping { appState.bootstrap() }
    }

    /** Runs the production explicit-retry path with main-looper pumping. */
    suspend fun retryBootstrap() {
        runWithMainLooperPumping { appState.retryBootstrap() }
    }

    /** Starts notification runtime ownership while pumping its main-thread receiver work. */
    suspend fun ensureNotificationRuntimeStarted() {
        runWithMainLooperPumping { appState.ensureNotificationRuntimeStarted() }
    }

    /** Exercises the service entry point while advancing Robolectric’s main looper. */
    suspend fun awaitPushDrain(timeoutMillis: Long): Boolean =
        runWithMainLooperPumping { appState.ensureNotificationRuntimeStartedAndAwaitPushDrain(timeoutMillis) }

    /** Advances the private network identity through the same generation owner used by production fences. */
    fun advanceNetworkIdentity() {
        appState.network.connectivitySignalOwner.noteNetworkIdentityChange()
    }

    /** Replaces only durable push bookkeeping for storage-race tests. */
    fun replacePushTokenStore(store: PushTokenStore) {
        listOf(appState, appState.notificationDelivery, appState.pushWakeRecovery).forEach { owner ->
            val field = owner.javaClass.getDeclaredField("pushTokenStore")
            field.isAccessible = true
            field.set(owner, store)
        }
    }

    /** Reads the startup milestone so settlement tests can reject premature readiness publication. */
    fun startupRelayCatchUpRecorded(): Boolean = appState.performanceTrace.startupRelayCatchUpRecorded

    /** Delivers an engine update through the real process-owned notification listener. */
    fun emitNotification(notification: NotificationUpdateFfi = update) {
        check(updates.trySend(notification).isSuccess)
    }

    /** Delivers one service acknowledgement and waits for its sync or activation-owned mode transition. */
    suspend fun acknowledgeNativePushFallbackRuntime(generation: Long) {
        val acknowledge =
            suspend {
                withContext(Dispatchers.Main.immediate) {
                    appState.onNativePushFallbackRuntimeStarted(generation)
                }?.join()
                withTimeout(5_000L) {
                    while (appState.notificationDeliveryModeBusy) yield()
                }
            }
        if (currentCoroutineContext()[MainLooperPumpingContext.Key] != null) {
            acknowledge()
        } else {
            runWithMainLooperPumping { acknowledge() }
        }
    }

    /** Starts one acknowledged fallback sync without waiting, for held-FFI lifecycle tests. */
    suspend fun beginNativePushFallbackRuntimeAcknowledgement(generation: Long) =
        runWithMainLooperPumping {
            withContext(Dispatchers.Main.immediate) {
                appState.onNativePushFallbackRuntimeStarted(generation)
            }
        }

    /** Delivers one service-unavailable callback on the same Main-owned boundary as production. */
    suspend fun rejectNativePushFallbackRuntime(generation: Long) {
        runWithMainLooperPumping {
            withContext(Dispatchers.Main.immediate) {
                appState.onNativePushFallbackRuntimeUnavailable(generation)
            }
        }
    }

    /** How many engine notification updates the notification subscription has consumed so far. */
    fun consumedUpdateCount(): Int = consumedUpdates.get()

    /** Waits for the fake engine update to cross the subscription boundary, before Android posting is required. */
    suspend fun awaitUpdateConsumed() {
        withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
            while (consumedUpdates.get() == 0) delay(10L)
        }
    }

    /**
     * How long a fixture wait may take before it is called a failure.
     *
     * These waits spin Robolectric's looper until a condition holds, so this is a deadline for
     * giving up and not a claim about how long posting a notification should take. Five seconds of
     * wall clock was enough on a developer machine and not on a loaded CI runner, where the same
     * waits timed out on master with nothing wrong with the code under test.
     */
    private companion object {
        const val FIXTURE_AWAIT_TIMEOUT_MS = 60_000L
    }

    /**
     * Waits for the stable card, advancing Robolectric's clock only after the
     * scenario allows it. Body fixtures freeze the content budget, then release
     * delayed platform work once content completes. This is not latency evidence.
     */
    suspend fun awaitNotificationPosted(advanceMainClock: () -> Boolean = { true }) {
        val manager = appContext.getSystemService(NotificationManager::class.java)
        withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
            while (
                manager.activeNotifications.none {
                    it.tag == notificationCardKey.tag && it.id == notificationCardKey.id
                }
            ) {
                val mainLooper = shadowOf(Looper.getMainLooper())
                if (advanceMainClock()) {
                    mainLooper.idleFor(Duration.ofMillis(1L))
                } else {
                    mainLooper.idle()
                }
                delay(1L)
            }
        }
    }

    /** Waits until the active fixture card carries the expected user-visible body. */
    suspend fun awaitNotificationBody(expected: String) {
        val manager = appContext.getSystemService(NotificationManager::class.java)
        withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
            while (
                manager.activeNotifications
                    .firstOrNull { it.tag == notificationCardKey.tag && it.id == notificationCardKey.id }
                    ?.notification
                    ?.extras
                    ?.getCharSequence(android.app.Notification.EXTRA_TEXT)
                    ?.toString() != expected
            ) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                delay(1L)
            }
        }
    }

    /** Waits until the post-first-write avatar group lookup has begun. */
    suspend fun awaitNotificationEnrichmentAttempt() {
        withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
            while (notificationGroupDetailsCalls.get() == 0) delay(1L)
        }
    }

    /** Waits for a precise minimum of local sender identity reads. */
    suspend fun awaitSenderDisplayNameCalls(expected: Int) {
        withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
            while (senderDisplayNameCalls.get() < expected) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                delay(1L)
            }
        }
    }

    /** Runs only the receipt loop so lifecycle tests can cancel its actual owning job directly. */
    suspend fun runReceiptLoop() = appState.runMutedChatReceiptLoop(marmot)

    /** Runs the receipt loop with a startup subscription already open, as the startup listener hands one over. */
    suspend fun runReceiptLoopWithStartupSubscription() {
        appState.runMutedChatReceiptLoop(marmot, initial = marmot.subscribeEvents())
    }

    /** Waits for the receipt and sync receivers, or just the receipt receiver when run by itself. */
    suspend fun awaitRuntimeEventSubscription(expected: Int = 2) {
        withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
            while (synchronized(runtimeEventLock) { runtimeEventSubscribers.size } < expected) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                delay(1L)
            }
        }
    }

    /** Queues an additional typed update on the live production subscription. */
    fun emitUpdate(update: NotificationUpdateFfi) {
        check(updates.trySend(update).isSuccess) { "Notification fixture channel is closed" }
    }

    /** Seeds then resets npub call accounting for a cache-only assertion. */
    fun warmNpubCache() {
        appState.shortNpub(update.sender.accountIdHex)
        npubCalls.set(0)
    }

    /** Releases the optional post-subscription dispatch gate. */
    fun releaseNotificationDispatch() {
        notificationDispatchGate?.release()
    }

    /** Releases all gates and closes the update stream without touching app data. */
    fun close() {
        runtimeStartGate.countDown()
        notificationDispatchGate?.release()
        synchronousSubscriptionGate.countDown()
        subscriptionGate.complete(Unit)
        val closed = CancellationException("test complete")
        updates.close(closed)
        synchronized(runtimeEventLock) {
            runtimeEventSourceClosed = true
            val subscribers = runtimeEventSubscribers.toList()
            runtimeEventSubscribers.clear()
            subscribers.forEach { it.cancel(closed) }
        }
        runBlocking { NotificationPostPacer.shared.setUnpacedForTests(false) }
    }

    /**
     * WhiteNoiseAppState owns bootstrap on Dispatchers.Main so it survives a
     * caller timeout. Robolectric's paused main looper does not advance while a
     * runBlocking test awaits that process-owned job, so pump it explicitly
     * while the real production call runs from a background caller.
     * Use the same boundary when joining Main-owned service acknowledgement jobs.
     */
    suspend fun <T> runWithMainLooperPumping(block: suspend () -> T): T =
        coroutineScope {
            val call = async(Dispatchers.Default + MainLooperPumpingContext) { block() }
            try {
                while (!call.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                    delay(1L)
                }
                shadowOf(Looper.getMainLooper()).idle()
                call.await()
            } finally {
                call.cancel()
            }
        }

    /** Runs a main-owned production call while the test coroutine advances Robolectric's paused main looper. */
    suspend fun <T> runOnMainLooperPumping(block: suspend () -> T): T =
        coroutineScope {
            val call = async(Dispatchers.Main.immediate) { block() }
            try {
                while (!call.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                    delay(1L)
                }
                shadowOf(Looper.getMainLooper()).idle()
                call.await()
            } finally {
                call.cancel()
            }
        }

    /** Implements the fixture's restartable notification subscription boundary. */
    private suspend fun subscribe(): AppNotificationSubscription {
        subscriptionCalls.incrementAndGet()
        synchronousSubscriptionGate.await()
        if (subscriptionFailures.get()) throw IllegalStateException("subscription unavailable")
        subscriptionGate.await()
        subscriberAttached.set(true)
        return object : AppNotificationSubscription {
            override suspend fun next(): NotificationUpdateFfi? = nextUpdate()

            override fun close() {
                subscriberAttached.set(false)
            }
        }
    }

    /** Counts only updates actually consumed by the process-owned notification subscription. */
    private suspend fun nextUpdate() = updates.receive().also { consumedUpdates.incrementAndGet() }

    /** Emits startup traffic only when the scenario opts into the original bootstrap-race probe. */
    private fun emitAtFirstPostStartFfiBoundary() {
        if (!emitStartupNotification) return
        if (!runtimeStarted.get() || !emittedPostStartUpdate.compareAndSet(false, true)) return
        receiverWasAttachedAtPostStartEmission = subscriberAttached.get()
        channelsWereReadyAtPostStartEmission =
            appContext
                .getSystemService(NotificationManager::class.java)
                .getNotificationChannel(NotificationChannelSpec.GROUP_MESSAGES.id) != null
        if (subscriberAttached.get()) updates.trySend(update)
    }

    /** Builds the minimal production-shaped Markdown tree for fixture text. */
    private fun markdownDocument(raw: String?): MarkdownDocumentFfi {
        val source = raw.orEmpty()
        val inline =
            if (source.length >= 4 && source.startsWith("**") && source.endsWith("**")) {
                MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text(source.substring(2, source.length - 2))))
            } else {
                MarkdownInlineFfi.Text(source)
            }
        return MarkdownDocumentFfi(
            truncated = false,
            blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(inline))),
            blankLinesBefore = ByteArray(0),
        )
    }

    private object EmptyDraftPersistence : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    /** Holds the first post-start dispatch until release, then permanently passes every dispatch through. */
    internal class PostStartNotificationDispatchGate(
        private val runtimeStarted: AtomicBoolean,
        private val delegate: CoroutineDispatcher = Dispatchers.IO,
        private val beforePendingPublication: (() -> Unit)? = null,
    ) : CoroutineDispatcher() {
        private data class PendingDispatch(
            val context: CoroutineContext,
            val block: Runnable,
        )

        private val stateLock = Any()
        private var intercepted = false
        private var released = false
        private var pending: PendingDispatch? = null

        /** Holds only the first qualifying dispatch while preserving release as a permanent state transition. */
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            val dispatchNow =
                synchronized(stateLock) {
                    if (released || !runtimeStarted.get() || intercepted) {
                        true
                    } else {
                        intercepted = true
                        beforePendingPublication?.invoke()
                        pending = PendingDispatch(context, block)
                        false
                    }
                }
            if (dispatchNow) {
                delegate.dispatch(context, block)
            }
        }

        /** Opens the gate permanently and dispatches an already intercepted continuation at most once. */
        fun release() {
            val ready =
                synchronized(stateLock) {
                    released = true
                    pending.also { pending = null }
                }
            ready?.let { dispatch ->
                delegate.dispatch(dispatch.context, dispatch.block)
            }
        }
    }
}

/** Builds the same selected-presentation shape for one-shot and subscribed fixture reads. */
private fun presentedChatListSnapshot(rows: List<ChatListRowFfi>) =
    PresentedChatListSnapshotFfi(
        rows =
            rows.map { row ->
                PresentedChatRowFfi(
                    draftVersion = null,
                    preview = emptyChatRowPreview(),
                    actions = noChatRowActions(),
                    row = row,
                    avatarAsset = null,
                    presentation =
                        ConversationPresentationFfi(
                            title = PresentationTextFfi.Literal(row.title.ifBlank { "Chat" }),
                            avatar =
                                SelectedAvatarFfi.Placeholder(
                                    row.groupIdHex,
                                    PresentationSourceFfi.GROUP_FALLBACK,
                                ),
                            titleSource = PresentationSourceFfi.GROUP_FALLBACK,
                            avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                            peerId = null,
                            resolution = PresentationResolutionFfi.FALLBACK,
                        ),
                )
            },
        presentationVersion = PresentationVersionFfi(byteArrayOf(1), 0u),
    )
