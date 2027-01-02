package dev.ipf.whitenoise.android.state

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.os.SystemClock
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
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.ChatsSubscription
import dev.ipf.marmotkit.DiagnosticsExporterStatusFfi
import dev.ipf.marmotkit.EventsSubscription
import dev.ipf.marmotkit.ExternalAccountSignerFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.IdentityCreationResultFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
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
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingSubscription
import dev.ipf.marmotkit.PresentationVersionFfi
import dev.ipf.marmotkit.PresentedChatListSnapshotFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.PushPlatformFfi
import dev.ipf.marmotkit.PushRegistrationFfi
import dev.ipf.marmotkit.PushRegistrationShareOutcomeFfi
import dev.ipf.marmotkit.PushRegistrationSyncResultFfi
import dev.ipf.marmotkit.RelayTelemetrySettingsFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.SignOutOutcomeFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.marmotkit.UsageDiagnosticsSettingsFfi
import dev.ipf.marmotkit.UsageDiagnosticsStatusFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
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

/** Fixture-wait deadline for giving up, sized for a loaded CI runner, not a latency claim. */
internal const val FIXTURE_AWAIT_TIMEOUT_MS = 60_000L

private const val DEFAULT_SENDER_ID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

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
    var bootstrapActionableTimeoutMillis: Long = 15_000L,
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
    private val onOnboardingSnapshot: ((String) -> OnboardingSnapshotFfi?)? = null,
    private val onOnboardingRecoveryRequired: (String) -> Boolean = { false },
    private val onRecoverOnboarding: ((String) -> String)? = null,
    private val onAuditLogSettings: (() -> Unit)? = null,
    private val onPrivacyRuntimeConfig: (() -> Unit)? = null,
    private val onUsageDiagnosticsRead: (() -> Unit)? = null,
    private val onCreateIdentity: (() -> AccountSummaryFfi)? = null,
    private val onRuntimeStart: (() -> Unit)? = null,
    private val onListAccountsAfterStart: (() -> Unit)? = null,
    private val onListAccounts: (() -> Unit)? = null,
    private val onUserProfile: ((accountIdHex: String) -> UserProfileMetadataFfi?)? = null,
    private val onChatList: ((accountRef: String) -> List<ChatListRowFfi>)? = null,
    private val onPresentedChatList: ((accountRef: String) -> List<ChatListRowFfi>)? = null,
    private val onIdentityPage: ((List<String>) -> Unit)? = null,
    private val onPresentedRows: ((accountRef: String) -> List<PresentedChatRowFfi>?)? = null,
    private val onReadAvatarAssets: ((accountRef: String, references: List<String>) -> List<AvatarBytesFfi>)? = null,
    private val onGroupMemberIdsPage: ((groupIds: List<String>) -> List<AppGroupMemberIdsFfi>)? = null,
    private val onMarkTimelineMessageRead: (() -> ChatListRowFfi?)? = null,
    private val onSetChatManuallyUnread: ((Boolean) -> ChatListRowFfi?)? = null,
    private val onSendText: ((accountRef: String, groupIdHex: String, text: String) -> SendSummaryFfi)? = null,
    private val onSendTextWithClientToken: (
        (accountRef: String, groupIdHex: String, text: String, clientToken: String) -> LocalSendAcceptanceFfi
    )? = null,
    private val onLocalSendStatus: (
        (accountRef: String, groupIdHex: String, clientToken: String) -> LocalSendStatusFfi?
    )? = null,
    private val onReactToMessage: (() -> SendSummaryFfi)? = null,
    private val onCatchUpAccounts: (() -> Unit)? = null,
    private val emitStartupNotification: Boolean = true,
    private val onSetNativePushEnabled: ((accountRef: String, enabled: Boolean) -> NotificationSettingsFfi)? = null,
    private val onClearPushRegistration: ((accountRef: String) -> PushRegistrationShareOutcomeFfi)? = null,
    private val onUpsertPushRegistration: ((accountRef: String) -> Unit)? = null,
    private val onNotificationSettings: ((accountRef: String) -> NotificationSettingsFfi?)? = null,
    private val onChatNotificationSettings: ((String, String) -> ChatNotificationSettingsFfi)? = null,
    private val onSetChatMuted: ((String, String, Long?) -> ChatNotificationSettingsFfi)? = null,
    private val onSignOutAndWipe: ((accountRef: String) -> WipeOutcomeFfi)? = null,
    private val onBeginOnboarding: ((nsec: String) -> OnboardingSnapshotFfi)? = null,
    private val onLegacyIdentityLogin: (() -> AccountSummaryFfi)? = null,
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
    private val onTimelineMessages: ((accountRef: String, groupIdHex: String) -> TimelinePageFfi?)? = null,
    private val onTimelineQuery: ((accountRef: String, query: TimelineMessageQueryFfi) -> TimelinePageFfi?)? = null,
    private val onChatListRow: ((accountRef: String, groupIdHex: String) -> ChatListRowFfi?)? = null,
    private val onGroupDetails: ((accountRef: String, groupIdHex: String) -> GroupDetailsFfi?)? = null,
    private val onSignOutAccount: ((accountRef: String) -> Unit)? = null,
    private val onIsUserBlocked: ((accountRef: String, userAccountIdHex: String) -> Boolean)? = null,
    private val messageRecords: List<AppMessageRecordFfi> = emptyList(),
    private val attachmentHistory: List<AttachmentEntryFfi> = emptyList(),
    attachmentHistoryRestarts: Int = 0,
    private val profileImageDownload: ((url: String, maxBytes: ULong) -> ByteArray)? = null,
    notificationFirstPostTimingObserver: ((NotificationFirstPostTimingEvent) -> Unit)? = null,
    keepFirstPostContentDeadline: Boolean = false,
    notificationDispatcher: CoroutineDispatcher = Dispatchers.IO,
    marmotIoDispatcher: CoroutineDispatcher = Dispatchers.IO,
    marmotTransferDispatcher: CoroutineDispatcher = marmotIoDispatcher,
    pushWakeStorageDispatcher: CoroutineDispatcher = Dispatchers.IO,
    schedulePushWakeRecovery: () -> Boolean = { true },
    groupIdHex: String = "group-a",
    hostPreferences: SharedPreferences? = null,
    messageDraftRepository: MessageDraftRepository? = null,
) : AutoCloseable {
    init {
        // Lets writes through the process-wide pacer at once until close; pacing is not under test.
        runBlocking { NotificationPostPacer.shared.setUnpacedForTests(true) }
    }

    private val appContext = context.applicationContext
    private val updates = Channel<NotificationUpdateFfi>(Channel.UNLIMITED)
    private val subscriptionGate =
        CompletableDeferred<Unit>().also { if (!initiallyBlockSubscriptions) it.complete(Unit) }
    private val synchronousSubscriptionGate = CountDownLatch(if (initiallyBlockSubscriptionsSynchronously) 1 else 0)
    private val runtimeStartGate = CountDownLatch(if (initiallyBlockRuntimeStartSynchronously) 1 else 0)
    private val subscriberAttached = AtomicBoolean(false)
    private val emittedPostStartUpdate = AtomicBoolean(false)
    private val runtimeStarted = AtomicBoolean(false)
    private val notificationDispatchGate =
        PostStartNotificationDispatchGate(runtimeStarted, delegate = notificationDispatcher)
            .takeIf { delayFirstNotificationDispatchAfterRuntimeStart }
    private val subscriptionFailures = AtomicBoolean(initiallyFailSubscriptions)
    private val consumedUpdates = AtomicInteger(0)
    private val receiverTimeoutMillisState = AtomicLong(receiverTimeoutMillis)
    private val notificationSettingsState =
        ConcurrentHashMap<String, NotificationSettingsFfi>().apply {
            accounts.forEach { put(it.label, defaultNotificationSettings(it.label)) }
            initialNotificationSettings?.let { put(it.accountRef, it) }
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

    /** What MDK does with a new signer: it asks for the key first. */
    var onSignerRegistration: (ExternalAccountSignerFfi) -> Unit = { it.publicKey() }

    /** Read after native start, and only when logs from an earlier answer still need deleting. */
    var onAuditLogFiles: () -> List<Any> = { unsupportedMarmot("auditLogFiles") }
    val registeredExternalSigners = ConcurrentHashMap<String, ExternalAccountSignerFfi>()
    val signInRequests = CopyOnWriteArrayList<String>()
    val markReadRequests = CopyOnWriteArrayList<Triple<String, String, String>>()
    val markReadCalls = AtomicInteger(0)
    val manualUnreadWrites = CopyOnWriteArrayList<Triple<String, String, Boolean>>()
    val sendTextCalls = AtomicInteger(0)
    val localSendStatusCalls = AtomicInteger(0)
    val sentClientTokens = CopyOnWriteArrayList<String>()
    private val localSendStatuses = ConcurrentHashMap<Triple<String, String, String>, LocalSendStatusFfi>()
    val reactToMessageCalls = AtomicInteger(0)
    val npubCalls = AtomicInteger(0)
    val senderDisplayNameCalls = AtomicInteger(0)
    val nativePushSettingWrites = CopyOnWriteArrayList<Pair<String, Boolean>>()
    val clearedPushRegistrations = CopyOnWriteArrayList<String>()
    val upsertedPushRegistrations = CopyOnWriteArrayList<String>()
    val upsertedPushTokens = CopyOnWriteArrayList<String>()
    val upsertedPushKemPublicKeys = CopyOnWriteArrayList<ByteArray?>()
    val markdownParseCalls = AtomicInteger(0)
    val notificationTimelineCalls = AtomicInteger(0)
    val notificationMessageHistoryCalls = AtomicInteger(0)
    val notificationGroupDetailsCalls = AtomicInteger(0)
    val attachmentHistoryPageCalls = AtomicInteger(0)
    private val attachmentHistoryRestartsLeft = AtomicInteger(attachmentHistoryRestarts)
    val listMediaCalls = AtomicInteger(0)
    val accountUnreadSummaryCalls = AtomicInteger(0)
    var beforeAccountUnreadSummary: () -> Unit = {}
    var createNamedIdentity: (UserProfileMetadataFfi) -> AccountSummaryFfi = {
        error("Unexpected named identity creation")
    }
    var readAttachmentPolicy: (String) -> Unit = {}

    private val runtimeEventLock = Any()
    private val runtimeEventSubscribers = mutableSetOf<Channel<MarmotEventFfi>>()
    private var runtimeEventSourceClosed = false

    val eventsSubscriptions = AtomicInteger()
    val destroyedEventSubscriptions = AtomicInteger(0)
    val eventsSubscriptionsBeforeStart = AtomicInteger(0)
    val failEventSubscriptionNumber = AtomicInteger(0)

    fun emitRuntimeEvent(event: MarmotEventFfi) {
        synchronized(runtimeEventLock) { runtimeEventSubscribers.forEach { check(it.trySend(event).isSuccess) } }
    }

    fun endRuntimeEventStreams() =
        synchronized(runtimeEventLock) {
            val subscribers = runtimeEventSubscribers.toList()
            runtimeEventSubscribers.clear()
            subscribers.forEach { it.close() }
        }

    val chatListRowCalls = AtomicInteger(0)

    @Volatile
    var receiverWasAttachedAtPostStartEmission = false
        private set

    @Volatile
    var channelsWereReadyAtPostStartEmission = false
        private set

    val update =
        bootstrapNotificationUpdate(groupIdHex, messageIdHex, previewText).copy(
            groupName = "General".takeUnless { isDm },
            isDm = isDm,
            sender =
                NotificationUserFfi(
                    DEFAULT_SENDER_ID,
                    "Alice".takeIf { notificationUsersHaveDisplayNames },
                    senderPictureUrl,
                ),
            receiver = NotificationUserFfi("self", "Me".takeIf { notificationReceiverHasDisplayName }, null),
        )

    /** Identifies only this fixture's platform card, including scenarios that isolate their conversation. */
    val notificationCardKey
        get() = LocalNotificationFormatter.conversationDismissalKey(update.accountRef, update.groupIdHex)

    /** Optional interleavings for real bootstrap, setup and accepted-identity tests. */
    var startupProbe: StartupLifecycleProbe? = null

    private val proxiedMarmot =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            // Value-class parameters mangle JVM names, so route on the source-level Marmot method name.
            when (method.name.substringBefore('-')) {
                "onboardingRecoveryRequired" -> onOnboardingRecoveryRequired(arguments.str(0))
                "recoverOnboarding" -> onRecoverOnboarding?.invoke(arguments.str(0)) ?: unsupportedMarmot(method.name)
                "onboardingSnapshot" -> onOnboardingSnapshot?.invoke(arguments.str(0))
                "subscribeOnboarding" -> {
                    val probe = startupProbe ?: unsupportedMarmot(method.name)
                    allocateWithoutConstructor(StartupSetupSubscription::class.java).apply { owner = probe }
                }
                "runOnboarding" -> startupProbe?.checkpoint ?: unsupportedMarmot(method.name)
                "proposeOnboardingRelayRepair" -> startupProbe?.preview() ?: unsupportedMarmot(method.name)
                "cancelOnboardingRepair" -> startupProbe?.discard() ?: unsupportedMarmot(method.name)
                "cancelDeviceLink" -> startupProbe?.cancelLink(arguments.str(0)) ?: unsupportedMarmot(method.name)
                "beginOnboarding" ->
                    try {
                        onBeginOnboarding?.invoke(arguments.str(0)) ?: unsupportedMarmot(method.name)
                    } catch (error: MarmotKitException.OnboardingActionUnavailable) {
                        failSuspendedNativeCall(arguments, error)
                    }
                "login" -> onLegacyIdentityLogin?.invoke() ?: unsupportedMarmot(method.name)
                "start" -> {
                    runtimeStartCalls.incrementAndGet()
                    runtimeStartGate.await()
                    onRuntimeStart?.invoke()
                    runtimeStarted.set(true)
                }
                "catchUpAccounts" -> onCatchUpAccounts?.invoke() ?: unsupportedMarmot("catchUpAccounts")
                "telemetryInstallId" -> "test-install"
                "setRelayTelemetryRuntimeConfig" -> onPrivacyRuntimeConfig?.invoke() ?: Unit
                "setProductAnalyticsRuntimeConfig", "setAttachmentDownloadPolicy" -> Unit
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "setAuditLogSource", "setAuditOtlpConfigV5", "setAuditLogSettings" -> arguments?.first()
                "usageDiagnosticsSettings" -> {
                    onUsageDiagnosticsRead?.invoke()
                    emitAtFirstPostStartFfiBoundary()
                    UsageDiagnosticsSettingsFfi(
                        UsageDiagnosticsDecisionFfi.DECLINED,
                        "test-policy",
                        "test-registry",
                        0L,
                        false,
                    )
                }
                "usageDiagnosticsStatus" ->
                    UsageDiagnosticsStatusFfi(
                        UsageDiagnosticsDecisionFfi.DECLINED,
                        DiagnosticsExporterStatusFfi.DISABLED,
                        DiagnosticsExporterStatusFfi.UNSUPPORTED_BUILD,
                        0uL,
                        0uL,
                        0uL,
                        0uL,
                    )
                "relayTelemetrySettings" -> {
                    emitAtFirstPostStartFfiBoundary()
                    RelayTelemetrySettingsFfi(exportEnabled = false, exportIntervalSeconds = 60uL)
                }
                "auditLogSettings" -> {
                    onAuditLogSettings?.invoke()
                    AuditLogSettingsFfi(enabled = false)
                }
                "auditLogFiles" -> onAuditLogFiles()
                "subscribeEvents" -> openRuntimeEventSubscription()
                "chatNotificationSettings" ->
                    onChatNotificationSettings?.invoke(arguments.str(0), arguments.str(1))
                        ?: ChatNotificationSettingsFfi(
                            arguments.str(0),
                            "account-a",
                            arguments.str(1),
                            false,
                            null,
                            0L,
                            ChatNotificationModeFfi.ALL,
                        )
                "setChatMuted" ->
                    onSetChatMuted?.invoke(arguments.str(0), arguments.str(1), arguments!![2] as Long?)
                        ?: unsupportedMarmot(method.name)
                "groupRecoveryStatus" -> GroupRecoveryStatusFfi(arguments.str(1), false, 0u, 0u, emptyList())
                "notificationSettings" ->
                    onNotificationSettings?.invoke(arguments.str(0)) ?: notificationSettings(arguments.str(0))
                "setLocalNotificationsEnabled" ->
                    updateNotificationSettings(arguments.str(0)) {
                        it.copy(localNotificationsEnabled = arguments!![1] as Boolean)
                    }
                "setNativePushEnabled" -> handleSetNativePushEnabled(arguments.str(0), arguments!![1] as Boolean)
                "clearPushRegistration" -> {
                    val accountRef = arguments.str(0)
                    clearedPushRegistrations += accountRef
                    onClearPushRegistration?.invoke(accountRef) ?: stateBShareOutcome()
                }
                "upsertPushRegistrationV2" -> handleUpsertPushRegistrationV2(arguments!!)
                "setChatManuallyUnread" -> {
                    val marked = arguments!![2] as Boolean
                    manualUnreadWrites += Triple(arguments.str(0), arguments.str(1), marked)
                    (onSetChatManuallyUnread ?: unsupportedMarmot("setChatManuallyUnread"))(marked)
                }
                "markTimelineMessageRead" -> {
                    markReadCalls.incrementAndGet()
                    markReadRequests += Triple(arguments.str(0), arguments.str(1), arguments.str(2))
                    if (onMarkTimelineMessageRead != null) onMarkTimelineMessageRead.invoke() else markReadRow
                }
                "sendText" -> {
                    sendTextCalls.incrementAndGet()
                    (onSendText ?: unsupportedMarmot("sendText"))(arguments.str(0), arguments.str(1), arguments.str(2))
                }
                "localSendStatus" -> {
                    localSendStatusCalls.incrementAndGet()
                    val account = arguments.str(0)
                    val group = arguments.str(1)
                    val token = arguments.str(2)
                    onLocalSendStatus?.invoke(account, group, token)
                        ?: localSendStatuses[Triple(account, group, token)]
                }
                "sendTextWithClientToken" -> {
                    handleSendTextWithClientToken(arguments!!)
                }
                "reactToMessage" -> {
                    reactToMessageCalls.incrementAndGet()
                    (onReactToMessage ?: unsupportedMarmot("reactToMessage"))()
                }
                "groupMembers" -> {
                    val accountRef = arguments.str(0)
                    // A roster missing the querying account suppresses its unread count, so answer with the account.
                    accounts
                        .filter { it.label == accountRef || it.label in groupMemberAccountRefs }
                        .map { AppGroupMemberRecordFfi(it.accountIdHex, it.label, local = true) }
                }
                "npub" -> {
                    npubCalls.incrementAndGet()
                    "npub1coldidentityfallback"
                }
                "createIdentity" -> checkNotNull(onCreateIdentity) { "Unexpected identity creation" }.invoke()
                "createIdentityWithInitialProfile" -> {
                    val profile = arguments?.first() as UserProfileMetadataFfi
                    IdentityCreationResultFfi(
                        createNamedIdentity(profile),
                        profile,
                        dev.ipf.marmotkit.AccountSetupReadinessFfi.LOCAL_READY,
                    )
                }
                "listAccounts" -> {
                    onListAccounts?.invoke()
                    if (runtimeStarted.get()) onListAccountsAfterStart?.invoke()
                    accounts.toList()
                }
                "attachmentDownloadPolicy" -> {
                    readAttachmentPolicy(arguments.str(0))
                    AttachmentDownloadPolicyFfi(false, 2_000uL, 300uL, 40uL)
                }
                "automaticFetchPolicy" -> NativeFetchPolicyFixture().policy
                "setAutomaticFetchPolicy" -> Unit
                "beginNetworkClassUpdate" -> "fixture-generation"
                "setRuntimeNetworkClass" -> true
                "attachmentHistoryVersion" -> allocateWithoutConstructor(FixtureHistoryVersion::class.java)
                "attachmentHistoryPage" -> handleAttachmentHistoryPage(arguments!!)
                "listMedia" -> emptyList<Any>().also { listMediaCalls.incrementAndGet() }
                "openChatListWindow" -> {
                    val view = arguments!![1] as ChatListViewFfi
                    if (view == ChatListViewFfi.CHATS) localSnapshotSubscriptionCalls.incrementAndGet()
                    MarmotWindowTestFakes.chatListWindow(
                        view = view,
                        rows = MarmotWindowTestFakes.rowsForView(view, chatListRows),
                        onSnapshot = localSnapshotReadCalls::incrementAndGet,
                    )
                }
                "subscribeAccountAttention" -> MarmotWindowTestFakes.accountAttention()
                "accountUnreadSummary" -> {
                    accountUnreadSummaryCalls.incrementAndGet()
                    beforeAccountUnreadSummary()
                    unsupportedMarmot(method.name)
                }
                "subscribeChats" -> {
                    localSnapshotGroupSubscriptionCalls.incrementAndGet()
                    allocateWithoutConstructor(EmptyChatsSubscription::class.java).apply {
                        onSnapshot = localSnapshotReadCalls::incrementAndGet
                        groups = chatGroups
                    }
                }
                "chatList" -> {
                    directChatListCalls.incrementAndGet()
                    onChatList?.invoke(arguments.str(0)) ?: chatListRows
                }
                "presentedChatList" -> {
                    directChatListCalls.incrementAndGet()
                    val accountRef = arguments.str(0)
                    onPresentedRows?.invoke(accountRef)?.let { presentedChatListSnapshot(emptyList()).copy(rows = it) }
                        ?: presentedChatListSnapshot(
                            onPresentedChatList?.invoke(accountRef) ?: onChatList?.invoke(accountRef) ?: chatListRows,
                        )
                }
                "presentedChatListRow" -> {
                    val rows = onPresentedRows?.invoke(arguments.str(0)) ?: presentedChatListSnapshot(chatListRows).rows
                    rows.firstOrNull { it.row.groupIdHex == arguments.str(1) }
                }
                "readAvatarAssets" ->
                    onReadAvatarAssets?.invoke(arguments.str(0), arguments.strList(1)) ?: emptyList<AvatarBytesFfi>()
                "requestAvatarAssets" -> emptyList<AvatarAssetFfi>()
                "messages" -> messageRecords.also { notificationMessageHistoryCalls.incrementAndGet() }
                "parseMarkdown" -> {
                    markdownParseCalls.incrementAndGet()
                    val raw = arguments?.firstOrNull() as? String
                    markdownDocumentFactory?.invoke(raw) ?: markdownDocument(raw)
                }
                "groupMemberIdsPage" -> {
                    memberProjectionCalls.incrementAndGet()
                    onGroupMemberIdsPage?.invoke(arguments.strList(1)) ?: emptyList<AppGroupMemberIdsFfi>()
                }
                "userProfile" -> onUserProfile?.invoke(arguments.str(0))
                "cachedIdentityProjections" -> handleCachedIdentityProjections(arguments.strList(0))
                "downloadProfileImage" -> {
                    val download = profileImageDownload ?: error("Unexpected Marmot call: downloadProfileImage")
                    download(arguments.str(2), (arguments!![3] as Long).toULong())
                }
                "groupDetails" -> {
                    notificationGroupDetailsCalls.incrementAndGet()
                    onGroupDetails?.invoke(arguments.str(0), arguments.str(1))
                        ?: throw UnsupportedOperationException(
                            "Notification avatar group details are unavailable in this fixture",
                        )
                }
                "isUserBlocked" -> onIsUserBlocked?.invoke(arguments.str(0), arguments.str(1)) ?: false
                "displayName" -> {
                    val id = arguments.str(0)
                    val call = if (id == update.sender.accountIdHex) senderDisplayNameCalls.incrementAndGet() else 0
                    onDisplayName?.invoke(call, id) ?: localDisplayName
                }
                "nip46Resume" -> handleNip46Resume(arguments!!)
                "registerExternalSigner" -> {
                    signerRegistrationCalls.incrementAndGet()
                    val accountRef = arguments?.getOrNull(0) as? String
                    val signer = arguments?.getOrNull(1) as? ExternalAccountSignerFfi
                    if (accountRef != null && signer != null) registeredExternalSigners[accountRef] = signer
                    signer?.let(onSignerRegistration)
                }
                "signOut" -> {
                    onSignOutAccount?.invoke(arguments.str(0))
                    SignOutOutcomeFfi(0u, emptyList(), LocalCleanupReportFfi(completed = true, reason = null))
                }
                "signOutAndWipe" ->
                    onSignOutAndWipe?.invoke(arguments.str(0))
                        ?: WipeOutcomeFfi(
                            groupsLeft = 0u,
                            groupLeaveFailures = emptyList(),
                            keyPackagesDeleted = 1u,
                            keyPackageFailures = emptyList(),
                            localCleanup = LocalCleanupReportFfi(completed = true, reason = null),
                            groupsLeftToSiblings = 0u,
                            siblingsNotReached = false,
                        )
                "quarantinedGroups" -> emptyList<Any>()
                "signInAccount" -> {
                    val accountRef = arguments.str(0)
                    signInRequests += accountRef
                    signInFailure?.let { throw it }
                    onSignInAccount?.invoke(accountRef)
                    accounts.first { it.label == accountRef }
                }
                "chatListRow" -> {
                    chatListRowCalls.incrementAndGet()
                    onChatListRow?.invoke(arguments.str(0), arguments.str(1))
                }
                "pauseMaintenance" -> Unit
                "resumeMaintenance" -> Unit
                "shutdownAndClose" -> startupProbe?.shutdown() ?: Unit
                "toString" -> "NotificationBootstrapMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> unsupportedMarmot(method.name)
            }
        } as MarmotInterface

    internal val marmot = proxiedMarmot.answeringTimelineReads(::handleTimelineMessages)

    private var nextRuntimeMarmot = marmot

    /** Simulates reopening the same durable account store through a new native client. */
    fun useFreshNativeOnRetry() {
        nextRuntimeMarmot = proxiedMarmot.answeringTimelineReads(::handleTimelineMessages)
    }

    val appState =
        WhiteNoiseAppState(
            context = appContext,
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = accountIdHexResolver,
            accounts = emptyList(),
            activeAccountRef = initialActiveAccountRef,
            profileReader = if (profileRefreshRequest != null) { _ -> null } else null,
            profileRefreshRequest = profileRefreshRequest,
            marmotRuntimeFactory = { AppMarmotRuntime(rootPath = "test", marmot = nextRuntimeMarmot) },
            notificationSubscriber = { subscribe() },
            notificationDispatcher = notificationDispatchGate ?: notificationDispatcher,
            marmotIoDispatcher = marmotIoDispatcher,
            marmotTransferDispatcher = marmotTransferDispatcher,
            notificationReceiverTimeoutMillis = receiverTimeoutMillisState::get,
            pushWakeNowMs = pushWakeNowMs,
            pushWakeStorageDispatcher = pushWakeStorageDispatcher,
            schedulePushWakeRecovery = schedulePushWakeRecovery,
            bootstrapActionableTimeoutMillis = { this.bootstrapActionableTimeoutMillis },
            nativePushFallbackPlatform = nativePushFallbackPlatform,
            appLockPersistenceDispatcher = Dispatchers.Unconfined,
            pushServerConfigProvider = pushServerConfigProvider,
            fcmTokenReader = fcmTokenReader,
            nativePushCapabilityResolver = nativePushCapabilityResolver,
            notificationFirstPostTimingObserver = notificationFirstPostTimingObserver,
            preferences = hostPreferences,
            messageDraftRepository = messageDraftRepository,
        ).also { if (!keepFirstPostContentDeadline) it.liftFirstPostContentDeadline() }

    private fun handleSetNativePushEnabled(
        accountRef: String,
        enabled: Boolean,
    ): NotificationSettingsFfi {
        nativePushSettingWrites += accountRef to enabled
        return updateNotificationSettings(accountRef) { current ->
            onSetNativePushEnabled?.invoke(accountRef, enabled) ?: current.copy(nativePushEnabled = enabled)
        }
    }

    /** Records a v2 push registration upsert and returns a synthetic completed share outcome. */
    private fun handleUpsertPushRegistrationV2(arguments: Array<Any?>): Any {
        val accountRef = arguments.str(0)
        upsertedPushRegistrations += accountRef
        upsertedPushTokens += arguments.str(2)
        upsertedPushKemPublicKeys += (arguments[4] as ByteArray?)?.copyOf()
        // A failing hook resumes the call with its error, as the binding does, so callers see its type.
        runCatching { onUpsertPushRegistration?.invoke(accountRef) }
            .exceptionOrNull()
            ?.let { return failSuspendedNativeCall(arguments, it) }
        val registration =
            PushRegistrationFfi(
                accountRef,
                notificationSettings(accountRef).accountIdHex,
                PushPlatformFfi.FCM,
                arguments.str(2),
                arguments.str(3),
                arguments[5] as String?,
                0L,
                0L,
                null,
            )
        return PushRegistrationSyncResultFfi(registration = registration, share = stateBShareOutcome())
    }

    private fun handleAttachmentHistoryPage(arguments: Array<Any?>): AttachmentPageReadFfi {
        attachmentHistoryPageCalls.incrementAndGet()
        val limit = (arguments[2] as Number).toInt()
        val start = (arguments[3] as? FixtureHistoryCursor)?.offset ?: 0
        val end = minOf(attachmentHistory.size, start + limit)
        val more = end < attachmentHistory.size
        val restart = start > 0 && attachmentHistoryRestartsLeft.getAndUpdate { maxOf(0, it - 1) } > 0
        if (restart) return AttachmentPageReadFfi.RestartRequired
        val cursor =
            if (more) allocateWithoutConstructor(FixtureHistoryCursor::class.java).apply { offset = end } else null
        return AttachmentPageReadFfi.Page(
            AttachmentPageFfi(
                attachmentHistory.subList(start, end),
                allocateWithoutConstructor(FixtureHistoryVersion::class.java),
                cursor,
                more,
            ),
        )
    }

    private fun handleTimelineMessages(
        accountRef: String,
        query: TimelineMessageQueryFfi,
    ): TimelinePageFfi {
        notificationTimelineCalls.incrementAndGet()
        return onTimelineQuery?.invoke(accountRef, query)
            ?: storedPage(query, onTimelineMessages?.invoke(accountRef, query.groupIdHex.orEmpty()) ?: timelinePage)
    }

    /** Records each identity page and lets [onIdentityPage] hold the read before the fixture returns profiles. */
    private fun handleCachedIdentityProjections(ids: List<String>): List<CachedIdentityProjectionFfi> {
        identityProjectionPages += ids.toList()
        onIdentityPage?.invoke(ids)
        return ids.map { id ->
            CachedIdentityProjectionFfi(
                requestedId = id,
                accountIdHex = id.lowercase(),
                localLabel = null,
                profile = onUserProfile?.invoke(id),
                resolvedName = onDisplayName?.invoke(0, id) ?: localDisplayName,
            )
        }
    }

    private fun handleNip46Resume(arguments: Array<Any?>): Any =
        try {
            if (onNip46Resume?.invoke(arguments.str(0)) == true) {
                allocateWithoutConstructor(FixtureRemoteSignerSession::class.java)
            } else {
                failSuspendedNativeCall(arguments, MarmotKitException.Nip46(Nip46ErrorFfi.Unavailable()))
            }
        } catch (error: MarmotKitException.Nip46) {
            failSuspendedNativeCall(arguments, error)
        }

    private fun updateNotificationSettings(
        accountRef: String,
        transform: (NotificationSettingsFfi) -> NotificationSettingsFfi,
    ): NotificationSettingsFfi {
        val updated = transform(notificationSettings(accountRef))
        notificationSettingsState[accountRef] = updated
        return updated
    }

    private fun defaultNotificationSettings(accountRef: String) =
        NotificationSettingsFfi(accountRef, "account-a", localNotificationsEnabled = true, nativePushEnabled = false)

    fun notificationSettings(accountRef: String): NotificationSettingsFfi =
        notificationSettingsState
            .computeIfAbsent(accountRef, ::defaultNotificationSettings)

    fun replaceNotificationSettings(settings: NotificationSettingsFfi) {
        notificationSettingsState[settings.accountRef] = settings
    }

    /** Bypasses UniFFI's cleaner registration, which Robolectric cannot access; subclasses never allocate a handle. */
    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> allocateWithoutConstructor(type: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
    }

    private class StartupSetupSubscription : OnboardingSubscription(NoPointer) {
        lateinit var owner: StartupLifecycleProbe

        /** Exposes the same checkpoint as the account inventory. */
        override fun snapshot() = owner.checkpoint

        /** Remains subscribed until the production controller drains its reader. */
        override suspend fun next(): OnboardingSnapshotFfi? = kotlinx.coroutines.awaitCancellation()

        /** Allows the test to observe and hold the detached reader. */
        override fun close() = owner.subscriptionClosed()
    }

    private class FixtureRemoteSignerSession : Nip46SessionFfi(NoPointer) {
        override fun status() = Nip46StatusFfi(Nip46StateFfi.UNAVAILABLE, null, null, null, 0u)

        override fun close() = Unit
    }

    private class FixtureHistoryVersion : AttachmentHistoryVersion(NoPointer) {
        override fun changeSince(previous: AttachmentHistoryVersion) = AttachmentHistoryChangeFfi.UNCHANGED

        override fun close() = Unit
    }

    private class FixtureHistoryCursor : AttachmentHistoryCursor(NoPointer) {
        var offset = 0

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

    private class FixtureEventsSubscription : EventsSubscription(NoPointer) {
        lateinit var events: Channel<MarmotEventFfi>
        lateinit var onDestroy: () -> Unit

        override suspend fun next(): MarmotEventFfi? =
            events.receiveCatching().let { result ->
                result.exceptionOrNull()?.let { throw it }
                result.getOrNull()
            }

        override fun destroy() = onDestroy()

        override fun close() = Unit
    }

    private class EmptyChatsSubscription : ChatsSubscription(NoPointer) {
        lateinit var onSnapshot: () -> Unit
        lateinit var groups: List<AppGroupRecordFfi>

        override fun snapshot(): List<AppGroupRecordFfi> = groups.also { onSnapshot() }

        override fun close() = Unit
    }

    @Suppress("ReturnCount", "LongMethod")
    private fun handleSendTextWithClientToken(arguments: Array<Any?>): Any {
        val account = arguments.str(0)
        val group = arguments.str(1)
        val text = arguments.str(2)
        val token = arguments.str(3)
        sentClientTokens += token
        val custom = onSendTextWithClientToken
        if (custom != null) {
            sendTextCalls.incrementAndGet()
            val acceptance =
                try {
                    custom(account, group, text, token)
                } catch (
                    @Suppress("TooGenericExceptionCaught") failure: Exception,
                ) {
                    return failSuspendedNativeCall(arguments, failure)
                }
            if (acceptance.messageIdHex.isNotEmpty()) {
                localSendStatuses.putIfAbsent(
                    Triple(account, group, token),
                    LocalSendStatusFfi.EngineOwned(acceptance.messageIdHex),
                )
            }
            return acceptance
        }
        val legacySend = onSendText ?: unsupportedMarmot("sendTextWithClientToken")
        val key = Triple(account, group, token)
        return when (val existing = localSendStatuses[key]) {
            is LocalSendStatusFfi.Completed -> {
                val id =
                    existing.summary.messageIds
                        .firstOrNull()
                        .orEmpty()
                LocalSendAcceptanceFfi(token, id)
            }
            is LocalSendStatusFfi.Queued -> LocalSendAcceptanceFfi(token, existing.messageIdHex)
            is LocalSendStatusFfi.EngineOwned -> LocalSendAcceptanceFfi(token, existing.messageIdHex)
            else -> {
                sendTextCalls.incrementAndGet()
                val summary =
                    try {
                        legacySend(account, group, text)
                    } catch (
                        @Suppress("TooGenericExceptionCaught") failure: Exception,
                    ) {
                        return failSuspendedNativeCall(arguments, failure)
                    }
                val id =
                    summary.messageIds
                        .firstOrNull()
                        .orEmpty()
                if (id.isNotEmpty()) {
                    localSendStatuses[key] =
                        if (summary.acceptDisposition == SendAcceptDispositionFfi.ACCEPTED_PENDING) {
                            LocalSendStatusFfi.EngineOwned(id)
                        } else {
                            LocalSendStatusFfi.Completed(summary)
                        }
                }
                LocalSendAcceptanceFfi(clientToken = token, messageIdHex = id)
            }
        }
    }

    /** Releases both asynchronous and synchronous subscription failure gates. */
    fun allowSubscriptions(recoveryTimeoutMillis: Long? = null) {
        recoveryTimeoutMillis?.let(receiverTimeoutMillisState::set)
        subscriptionFailures.set(false)
        synchronousSubscriptionGate.countDown()
        subscriptionGate.complete(Unit)
    }

    fun allowRuntimeStart() = runtimeStartGate.countDown()

    suspend fun bootstrap() = runWithMainLooperPumping { appState.bootstrap() }

    suspend fun retryBootstrap() = runWithMainLooperPumping { appState.retryBootstrap() }

    suspend fun ensureNotificationRuntimeStarted() {
        runWithMainLooperPumping { appState.ensureNotificationRuntimeStarted() }
    }

    suspend fun awaitPushDrain(timeoutMillis: Long): Boolean =
        runWithMainLooperPumping { appState.ensureNotificationRuntimeStartedAndAwaitPushDrain(timeoutMillis) }

    fun advanceNetworkIdentity() = appState.network.connectivitySignalOwner.noteNetworkIdentityChange()

    fun replacePushTokenStore(store: PushTokenStore) {
        listOf(appState, appState.notificationDelivery, appState.pushWakeRecovery).forEach { owner ->
            val field = owner.javaClass.getDeclaredField("pushTokenStore")
            field.isAccessible = true
            field.set(owner, store)
        }
    }

    fun startupRelayCatchUpRecorded(): Boolean = appState.performanceTrace.startupRelayCatchUpRecorded

    fun emitNotification(notification: NotificationUpdateFfi = update) = check(updates.trySend(notification).isSuccess)

    /** Delivers one service acknowledgement and waits for its sync or activation-owned mode transition. */
    suspend fun acknowledgeNativePushFallbackRuntime(generation: Long) {
        val acknowledge: suspend () -> Unit = {
            withContext(Dispatchers.Main.immediate) { appState.onNativePushFallbackRuntimeStarted(generation) }?.join()
            withTimeout(5_000L) { while (appState.notificationDeliveryModeBusy) yield() }
        }
        if (currentCoroutineContext()[MainLooperPumpingContext.Key] != null) {
            acknowledge()
        } else {
            runWithMainLooperPumping(acknowledge)
        }
    }

    suspend fun beginNativePushFallbackRuntimeAcknowledgement(generation: Long) =
        onMain {
            appState.onNativePushFallbackRuntimeStarted(generation)
        }

    suspend fun rejectNativePushFallbackRuntime(generation: Long) {
        onMain { appState.onNativePushFallbackRuntimeUnavailable(generation) }
    }

    suspend fun <T> onMain(block: suspend () -> T): T =
        runWithMainLooperPumping {
            withContext(Dispatchers.Main.immediate) { block() }
        }

    fun consumedUpdateCount(): Int = consumedUpdates.get()

    suspend fun awaitUpdateConsumed() = awaitConditionPolling { consumedUpdates.get() > 0 }

    internal fun activeCardNotificationOrNull(): Notification? =
        appContext
            .getSystemService(NotificationManager::class.java)
            .activeNotifications
            .firstOrNull { it.tag == notificationCardKey.tag && it.id == notificationCardKey.id }
            ?.notification

    suspend fun awaitNotificationPosted(advanceMainClock: () -> Boolean = { true }) =
        awaitMainLooper(advanceClock = advanceMainClock) { activeCardNotificationOrNull() != null }

    suspend fun awaitNotificationBody(expected: String) =
        awaitMainLooper {
            activeCardNotificationOrNull()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == expected
        }

    suspend fun awaitNotificationEnrichmentAttempt() {
        awaitConditionPolling(stepMillis = 1L) { notificationGroupDetailsCalls.get() > 0 }
    }

    suspend fun awaitSenderDisplayNameCalls(expected: Int) {
        awaitMainLooper { senderDisplayNameCalls.get() >= expected }
    }

    suspend fun runReceiptLoop() = appState.runMutedChatReceiptLoop(marmot)

    suspend fun runReceiptLoopWithStartupSubscription() {
        appState.runMutedChatReceiptLoop(marmot, initial = marmot.subscribeEvents())
    }

    suspend fun awaitRuntimeEventSubscription(expected: Int = 2) =
        awaitMainLooper { synchronized(runtimeEventLock) { runtimeEventSubscribers.size } >= expected }

    fun emitUpdate(update: NotificationUpdateFfi) {
        check(updates.trySend(update).isSuccess) { "Notification fixture channel is closed" }
    }

    /** Pre-warms the sender's npub cache off-main before resetting the test call counter. */
    suspend fun warmNpubCache() {
        appState.resolveNpubForDisplay(update.sender.accountIdHex)
        npubCalls.set(0)
    }

    fun releaseNotificationDispatch() {
        notificationDispatchGate?.release()
    }

    /** Releases all gates and closes the update stream without touching app data. */
    override fun close() {
        try {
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
        } finally {
            // Pacing is process-wide, so it is restored even when releasing a gate fails.
            runBlocking { NotificationPostPacer.shared.setUnpacedForTests(false) }
        }
    }

    suspend fun <T> runWithMainLooperPumping(block: suspend () -> T): T =
        runPumping(
            Dispatchers.Default + MainLooperPumpingContext,
            block,
        )

    suspend fun <T> runOnMainLooperPumping(block: suspend () -> T): T = runPumping(Dispatchers.Main.immediate, block)

    private suspend fun <T> runPumping(
        context: CoroutineContext,
        block: suspend () -> T,
    ): T =
        coroutineScope {
            val call = async(context) { block() }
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

    private suspend fun subscribe(): AppNotificationSubscription {
        subscriptionCalls.incrementAndGet()
        synchronousSubscriptionGate.await()
        if (subscriptionFailures.get()) throw IllegalStateException("subscription unavailable")
        subscriptionGate.await()
        subscriberAttached.set(true)
        return object : AppNotificationSubscription {
            override suspend fun next(): NotificationUpdateFfi? {
                val update = updates.receive()
                consumedUpdates.incrementAndGet()
                return update
            }

            override fun close() = subscriberAttached.set(false)
        }
    }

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

    private fun markdownDocument(raw: String?): MarkdownDocumentFfi {
        val source = raw.orEmpty()
        val inline =
            if (source.length >= 4 && source.startsWith("**") && source.endsWith("**")) {
                MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text(source.substring(2, source.length - 2))))
            } else {
                MarkdownInlineFfi.Text(source)
            }
        return stateBMarkdown().copy(blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(inline))))
    }

    /** Holds the first post-start dispatch until release, then permanently passes every dispatch through. */
    internal class PostStartNotificationDispatchGate(
        private val runtimeStarted: AtomicBoolean,
        private val delegate: CoroutineDispatcher = Dispatchers.IO,
        private val beforePendingPublication: (() -> Unit)? = null,
    ) : CoroutineDispatcher() {
        private class PendingDispatch(
            val context: CoroutineContext,
            val block: Runnable,
        )

        private val stateLock = Any()
        private var intercepted = false
        private var released = false
        private var pending: PendingDispatch? = null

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
            if (dispatchNow) delegate.dispatch(context, block)
        }

        fun release() {
            val ready =
                synchronized(stateLock) {
                    released = true
                    pending.also { pending = null }
                }
            ready?.let { delegate.dispatch(it.context, it.block) }
        }
    }
}

internal fun bootstrapNotificationUpdate(
    groupIdHex: String = "group-a",
    messageIdHex: String = "message-a",
    previewText: String = "Delivered while bootstrap is still running",
): NotificationUpdateFfi =
    stateBNotificationUpdate().copy(
        notificationKey = "startup:account-a:$messageIdHex",
        conversationKey = "conversation:account-a:$groupIdHex",
        accountIdHex = "account-a",
        groupIdHex = groupIdHex,
        groupName = "General",
        isDm = false,
        messageIdHex = messageIdHex,
        sender = NotificationUserFfi(DEFAULT_SENDER_ID, displayName = "Alice", pictureUrl = null),
        receiver = NotificationUserFfi("self", displayName = "Me", pictureUrl = null),
        previewText = previewText,
        timestampMs = 1_982L,
    )

/**
 * Lets the first card wait for its local content. The app gives that content 75 ms of real time and then posts a
 * fallback card, so on a busy machine a test about the resolved card would see the fallback instead.
 */
private fun WhiteNoiseAppState.liftFirstPostContentDeadline() {
    WhiteNoiseAppState::class.java
        .getDeclaredField("notificationFirstPostContentCoordinator")
        .apply { isAccessible = true }
        .set(
            this,
            NotificationFirstPostContentCoordinator(
                scope = notificationScope,
                dispatcher = notificationDispatcher,
                elapsedRealtimeMillis = SystemClock::elapsedRealtime,
                timeoutMillis = FIXTURE_AWAIT_TIMEOUT_MS,
            ),
        )
}

/** Pumps Robolectric's paused main looper until [predicate] holds or [timeoutMillis] expires. */
internal suspend fun awaitMainLooper(
    timeoutMillis: Long = FIXTURE_AWAIT_TIMEOUT_MS,
    advanceClock: () -> Boolean = { true },
    predicate: () -> Boolean,
) {
    withTimeout(timeoutMillis) {
        while (!predicate()) {
            val mainLooper = shadowOf(Looper.getMainLooper())
            if (advanceClock()) mainLooper.idleFor(Duration.ofMillis(1L)) else mainLooper.idle()
            delay(1L)
        }
    }
}

/** Polls [predicate] without advancing the main looper until it holds or [timeoutMillis] expires. */
internal suspend fun awaitConditionPolling(
    timeoutMillis: Long = FIXTURE_AWAIT_TIMEOUT_MS,
    stepMillis: Long = 10L,
    predicate: () -> Boolean,
) {
    withTimeout(timeoutMillis) { while (!predicate()) delay(stepMillis) }
}

private fun Array<Any?>?.str(index: Int = 0): String = this!![index] as String

private fun Array<Any?>?.strList(index: Int = 0): List<String> = (this!![index] as List<*>).map { it as String }

private fun unsupportedMarmot(name: String): Nothing =
    throw UnsupportedOperationException(
        "Unexpected Marmot call: $name",
    )

private fun presentedChatListSnapshot(rows: List<ChatListRowFfi>) =
    PresentedChatListSnapshotFfi(
        rows = MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, rows).rows,
        presentationVersion = PresentationVersionFfi(byteArrayOf(1), 0u),
    )
