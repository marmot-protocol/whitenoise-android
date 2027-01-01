package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentAutomaticPermissionFfi
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentHandoffFfi
import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalBytesFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentPageFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.AttachmentRoleFfi
import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.AttachmentTransferSubscription
import dev.ipf.marmotkit.AutomaticAttachmentRequestFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.EventsSubscription
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.media.AttachmentHandoffRegistry
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.PersistentDisplayThumbnails
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.media.attachmentHandoffAuthority
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

/** Real host download/cache plumbing with a controllable, network-free native boundary. */
internal class MediaDownloadIntegrationFixture(
    accounts: List<AccountSummaryFfi> = emptyList(),
    preferences: android.content.SharedPreferences? = null,
    accountIdHexResolver: (String) -> String? = { null },
    profileReader: suspend (String) -> dev.ipf.marmotkit.UserProfileMetadataFfi? = { null },
    profileDisplayNameReader: suspend (String) -> String? = { null },
    profileRefreshRequest: suspend (String) -> Unit = {},
    seedEmptyBlockList: Boolean = true,
    diskBodyFenceAccount: ((String) -> String)? = null,
    diskNamespace: String = "",
) : AutoCloseable {
    private val root = Files.createTempDirectory("media-host-regression").toFile()
    private val keyProvider = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { 7 }, "AES") }
    private val diskRoot = java.io.File(root, "encrypted")

    val disk =
        DiskByteCache(
            diskRoot,
            maxBytes = 4L * 1024 * 1024,
            keyProvider = keyProvider,
            bodyFenceAccount = diskBodyFenceAccount,
            entryNamespace = diskNamespace,
        )
    val thumbnailRoot = java.io.File(root, "thumbnails")
    var thumbnails =
        PersistentDisplayThumbnails(
            DiskByteCache(thumbnailRoot, maxBytes = 4L * 1024 * 1024, keyProvider = keyProvider),
        )
        private set

    /** Bumped whenever a native job is admitted, so a fixture feed opened before admission can wait for it. */
    private val jobAdmissions = MutableStateFlow(0L)
    private val jobs = ConcurrentHashMap<String, Call>()
    val calls = CopyOnWriteArrayList<Call>()
    val entered = Channel<Call>(Channel.UNLIMITED)
    val cancellationObserved = CompletableDeferred<Unit>()
    val automaticDemands = AtomicInteger()
    val explicitDemands = AtomicInteger()
    val retryDemands = AtomicInteger()

    /** Chunk reads of retained plaintext, each of which the host writes into a lease file. */
    private val nativePhases = ConcurrentHashMap<String, AttachmentTransferStateFfi>()
    private val nativePolicyBlockReasons = ConcurrentHashMap<String, PolicyBlockReasonFfi>()

    /** Simulates MDK's hourly cleanup, persisted policy block, or reacquisition without changing Android policy. */
    fun setNativePhase(
        index: Int,
        phase: AttachmentTransferStateFfi,
        policyBlockReason: PolicyBlockReasonFfi? = null,
    ) {
        val request = qualifiedRequest(index)
        val target = AttachmentLocalTargetFfi(request.messageIdHex, checkNotNull(request.sourceMessageIdHex), 0u)
        val entryKey = key(request.accountRef, request.groupIdHex, target)
        nativePhases[entryKey] = phase
        if (policyBlockReason != null) {
            nativePolicyBlockReasons[entryKey] = policyBlockReason
        } else {
            nativePolicyBlockReasons.remove(entryKey)
        }
    }

    /** Removes MDK's retained local asset for [index] so the attachment becomes genuinely remote again. */
    fun evictNativeAsset(index: Int) {
        val request = qualifiedRequest(index)
        val target = AttachmentLocalTargetFfi(request.messageIdHex, checkNotNull(request.sourceMessageIdHex), 0u)
        val entryKey = key(request.accountRef, request.groupIdHex, target)
        jobs.remove(entryKey)
        nativePhases.remove(entryKey)
        nativePolicyBlockReasons.remove(entryKey)
        jobAdmissions.update { it + 1L }
    }

    val nativeAssetReads = AtomicInteger()

    /** Native progress feeds actually opened, distinct from one-shot metadata probes. */
    val nativeSubscriptions = AtomicInteger()

    /** Native progress feeds currently open (decremented on cancel/close). */
    val activeNativeSubscriptions = AtomicInteger()

    /** The retained asset's byte verdict is independent of the sender's attachment label. */
    @Volatile private var nativeVerification = verifiedTestPhoto()

    /** Make the fake MDK report the container actually exercised by a playback test. */
    fun verifyVideo() {
        nativeVerification =
            verifiedTestPhoto().copy(
                kind = AttachmentKindFfi.MP4,
                declaredMediaType = "video/mp4",
                fileName = "clip.mp4",
            )
    }

    /** Voice notes in the download tests are Ogg, while retained clips are MPEG-4 audio. */
    fun verifyOggVoice() {
        nativeVerification =
            verifiedTestPhoto().copy(
                kind = AttachmentKindFfi.OGG,
                declaredMediaType = "audio/ogg",
                fileName = "note.ogg",
            )
    }

    /** Gives retained files the verdict of a received web page, which other apps could run. */
    fun verifyHtml() {
        nativeVerification = verifiedTestText("page.html").copy(openClass = AttachmentOpenClassFfi.RUNS_CODE)
    }

    /** Verify the offline materializer with a retained MPEG-4 audio clip. */
    fun verifyM4aVoice() {
        nativeVerification =
            verifiedTestPhoto().copy(
                kind = AttachmentKindFfi.M4A,
                declaredMediaType = "audio/mp4",
                fileName = "clip.m4a",
            )
    }

    /** Overrides retained-asset length to exercise bounded presentation without allocating a large fixture. */
    var nativeAssetDeclaredBytes: ULong? = null

    /** Observes a caller's native metadata read without changing the returned transfer state. */
    var onNativeSnapshot: () -> Unit = {}

    /** Runs on the IO thread as a load probes MDK's retained copy, before it registers any acquisition. */
    @Volatile var onLocalAssetProbe: () -> Unit = {}

    @Volatile var onReadAttachmentAsset: () -> Unit = {}

    private val unreadableRetainedKeys = ConcurrentHashMap.newKeySet<String>()
    private val unavailableChunkKeys = ConcurrentHashMap.newKeySet<String>()

    /** Runs on the IO thread as an explicit request reaches MDK, before MDK admits the download. */
    @Volatile var onExplicitDemand: () -> Unit = {}

    /** Runs on the IO thread as a Retry demand reaches MDK, before MDK acknowledges it. */
    @Volatile var onRetryDemand: (String) -> Unit = {}

    /** Automatic requests still to refuse as policy-blocked, as MDK does before the host's approval lands. */
    val automaticPolicyBlocks = AtomicInteger()

    /** The state those refused automatic requests report: policy-blocked, or never admitted. */
    @Volatile var automaticRefusal = AttachmentTransferStateFfi.POLICY_BLOCKED

    /** Optional typed policy-block reason returned alongside [automaticRefusal] when MDK refuses automatic demand. */
    @Volatile var automaticPolicyBlockReason: PolicyBlockReasonFfi? = null

    /** Runs as each policy-blocked refusal is returned, so a test can move the host's approval meanwhile. */
    @Volatile var onAutomaticPolicyBlock: () -> Unit = {}

    /** When set, automatic requests are refused unless the last applied approval allows images, as in MDK. */
    @Volatile var enforceNativePermission = false

    @Volatile private var nativeImagesAllowed = false
    private val fetchPolicy = NativeFetchPolicyFixture()
    val permissionApplications = AtomicInteger()
    val permissionHistory = CopyOnWriteArrayList<AttachmentAutomaticPermissionFfi>()
    var onPermissionApplied: () -> Unit = {}

    /** Native permission generations begun, one per refresh that reached the runtime. */
    val permissionBegins = AtomicInteger()
    val active = AtomicInteger()
    val peak = AtomicInteger()
    var onDownload: (Call) -> Unit = {}

    /** Answers native timeline page reads, which row tag lookups step through; unexpected unless a test sets it. */
    @Volatile var onTimelineMessages: (TimelineMessageQueryFfi) -> TimelinePageFfi = {
        error("Unexpected native method: timelineMessages")
    }

    /** Answers native group metadata reads; defaults to an accepted conversation (`pendingConfirmation = false`). */
    @Volatile var onGroupDetails: (accountRef: String, groupIdHex: String) -> dev.ipf.marmotkit.GroupDetailsFfi = {
        _,
        groupIdHex,
        ->
        val details = testGroupMutationResult(listOf("self"), emptyList()).details
        details.copy(group = details.group.copy(groupIdHex = groupIdHex, pendingConfirmation = false))
    }

    /** Answers native blocked-sender checks; defaults to unblocked unless a test overrides it. */
    @Volatile var onIsUserBlocked: (accountRef: String, userAccountIdHex: String) -> Boolean = { _, _ -> false }

    /** Observes durable avatar acquisition requests (`requestAvatarAssets`). */
    @Volatile var onRequestAvatarAssets: (accountRef: String, targets: List<String>) -> Unit = { _, _ -> }

    /** Answers reads of MDK's stored pictures (`readAvatarAssets`) from the local store. */
    @Volatile var onReadAvatarAssets: (references: List<String>) -> List<dev.ipf.marmotkit.AvatarBytesFfi> = {
        error("Unexpected native method: readAvatarAssets")
    }

    /** Answers native profile-image downloads (`downloadProfileImage`), used by public JPEG previews. */
    @Volatile var onDownloadProfileImage: (url: String, maxBytes: ULong) -> ByteArray = { _, _ ->
        error("Unexpected native method: downloadProfileImage")
    }

    /** Answers reaction attachment lookups (`reactionAttachment`). */
    @Volatile var onReactionAttachment: (String, String, String) -> AttachmentEntryFfi? = { _, _, _ -> null }

    /** Answers sticker pack listings (`stickerPacks`) and asset fetches (`fetchStickerAsset`). */
    @Volatile var onStickerPacks: () -> List<dev.ipf.marmotkit.StickerPackFfi> = { emptyList() }

    @Volatile
    var onFetchStickerAsset: (String, dev.ipf.marmotkit.StickerRefFfi) -> dev.ipf.marmotkit.StickerAssetFfi =
        { _, _ -> error("Unexpected native method: fetchStickerAsset") }

    /** Counts attachment history page lookups so tests can prove blocked/pending work stops before lookup. */
    val historyPageReads = AtomicInteger()

    /** Answers attachment history reads in one page; defaults to 32 photos sent at the same second. */
    @Volatile var historyEntries: List<AttachmentEntryFfi> =
        List(32) { index ->
            val request = qualifiedRequest(index)
            AttachmentEntryFfi(
                request.messageIdHex,
                checkNotNull(request.sourceMessageIdHex),
                "sender",
                1u,
                1u,
                1u,
                AttachmentCategoryFfi.IMAGE,
                AttachmentRoleFfi.SHARED,
                MediaAttachmentOutcomeFfi.Accepted(0u, reference(index)),
            )
        }

    /** When set, `subscribeEvents` opens a feed that stays silent; otherwise the call is unexpected. */
    @Volatile var allowsQuietEvents = false

    private val handoffScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handoffLeaseSeq = AtomicInteger()
    private val handoffLeaseFiles = ConcurrentHashMap<String, File>()
    private val handoffAccountsRoot =
        attachmentHandoffAccountsRoot(ApplicationProvider.getApplicationContext()).apply { mkdirs() }

    var explicitDemandFailure: Throwable? = null
    val state =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = accountIdHexResolver,
            accounts = accounts,
            activeAccountRef = ACCOUNT,
            preferences = preferences,
            profileReader = profileReader,
            profileDisplayNameReader = profileDisplayNameReader,
            profileRefreshRequest = profileRefreshRequest,
        ).also {
            field("marmotRuntime").set(it, AppMarmotRuntime("test", nativeBoundary()))
            field("diskMediaCache").set(it, disk)
            field("displayThumbnails").set(it, thumbnails)
            it.installAttachmentHandoffsForTesting(createSyntheticHandoffCoordinator(it.appContext))
            if (seedEmptyBlockList) {
                it.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT)
            }
        }

    /** Models account activation without native sign-in, retaining every test cache and conversation owner. */
    @Suppress("UNCHECKED_CAST")
    fun activateAccount(account: String) {
        val delegate = field("activeAccountRef\$delegate").get(state) as androidx.compose.runtime.MutableState<String?>
        delegate.value = account
    }

    /** A suspended native result; each test chooses when and whether verified bytes arrive. */
    class Call(
        val account: String,
        val group: String,
        val reference: MediaAttachmentReferenceFfi,
    ) {
        val result = CompletableDeferred<ByteArray>()
        internal val observed = CompletableDeferred<Unit>()

        @Volatile var bytes: ByteArray? = null

        @Volatile var failure: Throwable? = null

        @Volatile var paused = false
        internal val pausedSignal = CompletableDeferred<Unit>()

        /** The state a held job reports: PAUSED, or RETRY_SCHEDULED for a job sleeping on its retry backoff. */
        @Volatile var heldState = AttachmentTransferStateFfi.PAUSED

        /**
         * Holds the job without network work, as MDK does when the host revokes its automatic permission mid-transfer
         * ([AttachmentTransferStateFfi.PAUSED]) or while a failed attempt waits out its backoff
         * ([AttachmentTransferStateFfi.RETRY_SCHEDULED]).
         */
        fun pause(state: AttachmentTransferStateFfi = AttachmentTransferStateFfi.PAUSED) {
            heldState = state
            paused = true
            pausedSignal.complete(Unit)
        }

        internal val resumedSignal = CompletableDeferred<Unit>()

        /** Lets a paused job transfer again, as MDK does once the host allows its type, without finishing it. */
        fun resume() {
            paused = false
            resumedSignal.complete(Unit)
        }

        /** Completes one synthetic native operation successfully. */
        fun succeed(bytes: ByteArray) {
            this.bytes = bytes
            result.complete(bytes)
        }

        /** Delivers a native failure without fabricating any successful plaintext. */
        fun fail(failure: Throwable) {
            this.failure = failure
            result.completeExceptionally(failure)
        }
    }

    /** Replaces only the existing runtime handle; no bootstrap, worker, or socket is started. */
    @Suppress(
        "CyclomaticComplexMethod",
        "LongMethod",
    ) // One exhaustive proxy dispatch keeps unexpected native calls fatal.
    private fun nativeBoundary(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "attachmentHistoryVersion" -> historyVersion()
                "attachmentHistoryPage" -> {
                    historyPageReads.incrementAndGet()
                    AttachmentPageReadFfi.Page(
                        AttachmentPageFfi(
                            historyEntries,
                            historyVersion(),
                            null,
                            false,
                        ),
                    )
                }
                "attachmentLocalAssets" ->
                    targets(args!!).also { onLocalAssetProbe() }.map { target ->
                        val key = key(args[0] as String, args[1] as String, target)
                        val bytes = jobs[key]?.bytes
                        val declared =
                            nativeAssetDeclaredBytes ?: bytes?.size?.toULong() ?: 64uL
                        if (bytes != null || key in unreadableRetainedKeys || key in unavailableChunkKeys) {
                            localAssetFixture(key, declared, nativeVerification)
                        } else {
                            localAssetFixture(null, 0u)
                        }
                    }
                "readAttachmentAsset" -> {
                    nativeAssetReads.incrementAndGet()
                    onReadAttachmentAsset()
                    val assetKey = args!![1] as String
                    if (assetKey in unreadableRetainedKeys) {
                        throw java.io.IOException("corrupt retained body")
                    }
                    if (assetKey in unavailableChunkKeys) {
                        return@newProxyInstance AttachmentLocalBytesFfi(false, byteArrayOf())
                    }
                    val bytes = jobs[assetKey]?.bytes
                    val offset = (args[2] as Number).toLong().toULong()
                    val limit = (args[3] as Number).toInt().toUInt()
                    if (bytes == null) {
                        AttachmentLocalBytesFfi(false, byteArrayOf())
                    } else {
                        AttachmentLocalBytesFfi(
                            true,
                            bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + limit.toInt())),
                        )
                    }
                }
                "attachmentTransferSnapshot" -> {
                    onNativeSnapshot()
                    AttachmentTransferSnapshotFfi(
                        targets(args!!).map {
                            status(key(args[0] as String, args[1] as String, it))
                        },
                    )
                }
                "subscribeAttachmentTransfers" -> {
                    nativeSubscriptions.incrementAndGet()
                    activeNativeSubscriptions.incrementAndGet()
                    subscription(key(args!![0] as String, args[1] as String, targets(args).single()))
                }
                "requestAutomaticAttachment", "requestExplicitAttachment", "downloadAttachmentAgain" -> {
                    val key = key(args!![0] as String, args[1] as String, args[2] as AttachmentLocalTargetFfi)
                    val automatic = method.name.substringBefore('-') == "requestAutomaticAttachment"
                    val retry = method.name.substringBefore('-') == "downloadAttachmentAgain"
                    if (automatic) {
                        automaticDemands.incrementAndGet()
                        val denied = enforceNativePermission && !nativeImagesAllowed
                        // MDK saves a size refusal and answers every later automatic request with it.
                        val tooLarge = nativePolicyBlockReasons[key] == PolicyBlockReasonFfi.SIZE_LIMIT
                        if (denied || tooLarge || automaticPolicyBlocks.getAndUpdate { maxOf(0, it - 1) } > 0) {
                            onAutomaticPolicyBlock()
                            val blocked =
                                if (denied || tooLarge) AttachmentTransferStateFfi.POLICY_BLOCKED else automaticRefusal
                            val reason =
                                if (blocked == AttachmentTransferStateFfi.POLICY_BLOCKED) {
                                    when {
                                        tooLarge -> PolicyBlockReasonFfi.SIZE_LIMIT
                                        denied -> PolicyBlockReasonFfi.NETWORK_OR_CATEGORY
                                        else -> automaticPolicyBlockReason
                                    }
                                } else {
                                    null
                                }
                            if (
                                blocked == AttachmentTransferStateFfi.POLICY_BLOCKED &&
                                (
                                    reason == PolicyBlockReasonFfi.SIZE_LIMIT ||
                                        reason == PolicyBlockReasonFfi.UNTRUSTED_HOST
                                )
                            ) {
                                nativePhases[key] = blocked
                                nativePolicyBlockReasons[key] = reason
                            }
                            return@newProxyInstance AutomaticAttachmentRequestFfi(
                                AttachmentTransferStatusFfi(null, blocked, reason, 0u, 0u, null, null),
                                false,
                            )
                        }
                        nativePhases.remove(key)
                        nativePolicyBlockReasons.remove(key)
                    } else if (retry) {
                        retryDemands.incrementAndGet()
                        onRetryDemand(key)
                        nativePhases.remove(key)
                        nativePolicyBlockReasons.remove(key)
                    } else {
                        explicitDemands.incrementAndGet()
                        onExplicitDemand()
                        // As in MarmotKit 0.25.0, explicit promotion also admits an automatic SIZE_LIMIT block.
                        nativePhases.remove(key)
                        nativePolicyBlockReasons.remove(key)
                    }
                    if (!automatic && jobs[key] != null) explicitDemandFailure?.let { throw it }
                    admit(args, key, explicit = retry)
                    if (automatic) {
                        AutomaticAttachmentRequestFfi(status(key), true)
                    } else {
                        key
                    }
                }
                "controlAttachment" -> {
                    jobs[args!![1] as String]?.result?.cancel()
                    cancellationObserved.complete(Unit)
                    true
                }
                "automaticFetchPolicy" -> fetchPolicy.policy
                "setAutomaticFetchPolicy" -> {
                    fetchPolicy.policy = args!![1] as dev.ipf.marmotkit.AutomaticFetchPolicyFfi
                }
                "beginNetworkClassUpdate" -> {
                    // Beginning an update revokes the current approval, as MDK does.
                    permissionBegins.incrementAndGet()
                    nativeImagesAllowed = false
                    "fixture-generation"
                }
                "setRuntimeNetworkClass" -> {
                    permissionApplications.incrementAndGet()
                    val permission = fetchPolicy.applied(args!![2])
                    nativeImagesAllowed = permission.images
                    permissionHistory.add(permission)
                    onPermissionApplied()
                    true
                }
                "groupDetails" -> onGroupDetails(args!![0] as String, args[1] as String)
                "isUserBlocked" -> onIsUserBlocked(args!![0] as String, args[1] as String)
                "requestAvatarAssets" -> {
                    @Suppress("UNCHECKED_CAST")
                    onRequestAvatarAssets(args!![0] as String, args[1] as List<String>)
                    Unit
                }
                "readAvatarAssets" -> {
                    @Suppress("UNCHECKED_CAST")
                    onReadAvatarAssets(args!![1] as List<String>)
                }
                "downloadProfileImage" ->
                    onDownloadProfileImage(args!![2] as String, (args[3] as Number).toLong().toULong())
                "reactionAttachment" -> onReactionAttachment(args!![0] as String, args[1] as String, args[2] as String)
                "stickerPacks" -> onStickerPacks()
                "fetchStickerAsset" ->
                    onFetchStickerAsset(args!![0] as String, args[1] as dev.ipf.marmotkit.StickerRefFfi)
                "timelineMessages" -> onTimelineMessages(args!![1] as TimelineMessageQueryFfi)
                "subscribeEvents" -> {
                    check(allowsQuietEvents) { "Unexpected native method: subscribeEvents" }
                    nativeStub(QuietEvents::class.java)
                }
                "downloadMedia" -> error("Legacy network fallback is forbidden")
                "toString" -> "SyntheticMediaBoundary"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> error("Unexpected native method: ${method.name}")
            }
        } as MarmotInterface

    /** Extracts ordered targets without silently replacing source identity. */
    private fun targets(args: Array<out Any?>): List<AttachmentLocalTargetFfi> {
        @Suppress("UNCHECKED_CAST")
        return args[2] as List<AttachmentLocalTargetFfi>
    }

    /** This fixture has one immutable history generation, including across final-page checks. */
    private fun historyVersion(): AttachmentHistoryVersion = nativeStub(FixedHistoryVersion::class.java)

    /** Avoids creating a real JNI cleaner or owning any native resource. */
    private class FixedHistoryVersion : AttachmentHistoryVersion(NoPointer) {
        /** Every local history read observes this fixture's immutable generation. */
        override fun changeSince(previous: AttachmentHistoryVersion) = AttachmentHistoryChangeFfi.UNCHANGED

        override fun close() = Unit
    }

    /** Delivers no event and holds no native handle, so an observer neither wakes nor retries. */
    private class QuietEvents : EventsSubscription(NoPointer) {
        /** Waits until the observer is cancelled. */
        override suspend fun next(): MarmotEventFfi? = awaitCancellation()

        /** Has no native handle to release. */
        override fun destroy() = Unit

        /** Has no native handle to release. */
        override fun close() = Unit
    }

    /** Isolates native jobs by account, group, and original source slot. */
    private fun key(
        account: String,
        group: String,
        target: AttachmentLocalTargetFfi,
    ) = "$account/$group/${target.messageIdHex}/${target.sourceMessageIdHex}/${target.attachmentIndex}"

    /** Atomically joins concurrent automatic and explicit demands, as the native boundary does. */
    @Synchronized
    private fun admit(
        args: Array<out Any?>,
        key: String,
        explicit: Boolean,
    ) {
        val existing = jobs[key]
        if (existing != null && !explicit) return
        if (existing != null && !existing.result.isCancelled && existing.failure == null) {
            if (!existing.paused || existing.heldState != AttachmentTransferStateFfi.STORAGE_BLOCKED) return
            existing.result.cancel()
        }
        val target = args[2] as AttachmentLocalTargetFfi
        val index =
            target.messageIdHex
                .takeLast(8)
                .toLong(16)
                .toInt() - 17
        val call = Call(args[0] as String, args[1] as String, reference(index))
        jobs[key] = call
        jobAdmissions.update { it + 1L }
        calls += call
        val activeNow = active.incrementAndGet()
        peak.updateAndGet { maxOf(it, activeNow) }
        call.result.invokeOnCompletion { active.decrementAndGet() }
        onDownload(call)
        check(entered.trySend(call).isSuccess)
    }

    /** Marks attachment [index] as a READY retained descriptor whose body fails to read. */
    fun markRetainedBodyUnreadable(index: Int) {
        retainNatively(index, ByteArray(64))
        val request = qualifiedRequest(index)
        val target =
            AttachmentLocalTargetFfi(
                request.messageIdHex,
                checkNotNull(request.sourceMessageIdHex),
                request.attachmentIndex.toUInt(),
            )
        unreadableRetainedKeys.add(key(request.accountRef, request.groupIdHex, target))
    }

    /** Marks attachment [index] as a READY retained descriptor whose chunk read returns available=false. */
    fun markRetainedChunkUnavailable(index: Int) {
        retainNatively(index, ByteArray(64))
        val request = qualifiedRequest(index)
        val target =
            AttachmentLocalTargetFfi(
                request.messageIdHex,
                checkNotNull(request.sourceMessageIdHex),
                request.attachmentIndex.toUInt(),
            )
        unavailableChunkKeys.add(key(request.accountRef, request.groupIdHex, target))
    }

    /** Marks attachment [index] as retained by MDK with [bytes] without recording a transfer or touching caches. */
    fun retainNatively(
        index: Int,
        bytes: ByteArray,
    ) {
        val request = qualifiedRequest(index)
        val target =
            AttachmentLocalTargetFfi(
                request.messageIdHex,
                checkNotNull(request.sourceMessageIdHex),
                request.attachmentIndex.toUInt(),
            )
        jobs[key(request.accountRef, request.groupIdHex, target)] =
            Call(request.accountRef, request.groupIdHex, reference(index)).also { it.succeed(bytes) }
        jobAdmissions.update { it + 1L }
    }

    /** Returns local-only transfer metadata, never creating a job from a read. */
    private fun status(key: String): AttachmentTransferStatusFfi {
        val call = jobs[key]
        val state =
            nativePhases[key]
                ?: when {
                    call == null -> AttachmentTransferStateFfi.NOT_REQUESTED
                    call.bytes != null -> AttachmentTransferStateFfi.READY
                    call.failure != null -> AttachmentTransferStateFfi.FAILED
                    call.result.isCancelled -> AttachmentTransferStateFfi.CANCELLED
                    call.paused -> call.heldState
                    else -> AttachmentTransferStateFfi.DOWNLOADING
                }
        return AttachmentTransferStatusFfi(
            if (call == null) null else key,
            state,
            nativePolicyBlockReasons[key],
            0u,
            0u,
            null,
            null,
        )
    }

    /** Emits the DOWNLOADING snapshot when a subscription opened before the job was admitted (off by default). */
    @Volatile var emitAdmissionSnapshot = false

    /** Emits an initial snapshot like a native feed: open until a job exists, silent after READY. */
    private fun subscription(key: String): AttachmentTransferSubscription {
        val initialSnapshot = AttachmentTransferSnapshotFfi(listOf(status(key)))
        val cursor = FixtureSubscriptionCursor(initialSnapshot.items.single().state, emitAdmissionSnapshot)
        val released = AtomicBoolean(false)
        return nativeStub(FixtureTransferFeed::class.java).also {
            it.onRelease = {
                if (released.compareAndSet(false, true)) activeNativeSubscriptions.decrementAndGet()
            }
            it.nextSnapshot = { nextSubscriptionSnapshot(key, initialSnapshot, cursor) }
        }
    }

    private suspend fun nextSubscriptionSnapshot(
        key: String,
        initialSnapshot: AttachmentTransferSnapshotFfi,
        cursor: FixtureSubscriptionCursor,
    ): AttachmentTransferSnapshotFfi {
        if (cursor.takeInitial()) return initialSnapshot
        if (cursor.readyDelivered) awaitCancellation()
        jobAdmissions.first { jobs[key] != null }
        val call = checkNotNull(jobs[key])
        call.observed.complete(Unit)
        cursor.awaitNextStep(call)
        return AttachmentTransferSnapshotFfi(listOf(status(key))).also { snapshot ->
            cursor.readyDelivered = snapshot.items.single().state == AttachmentTransferStateFfi.READY
        }
    }

    private class FixtureSubscriptionCursor(
        initialState: AttachmentTransferStateFfi,
        emitAdmissionSnapshot: Boolean,
    ) {
        private var initial = true
        private var admittedDelivered =
            !emitAdmissionSnapshot || initialState != AttachmentTransferStateFfi.NOT_REQUESTED
        private var pauseDelivered = false
        private var resumeDelivered = false
        var readyDelivered = initialState == AttachmentTransferStateFfi.READY

        fun takeInitial(): Boolean = initial.also { initial = false }

        suspend fun awaitNextStep(call: Call) {
            if (!admittedDelivered) {
                admittedDelivered = true
                return
            }
            val deliverPause =
                !pauseDelivered &&
                    select {
                        call.result.onJoin { false }
                        call.pausedSignal.onJoin { true }
                    }
            if (deliverPause) {
                pauseDelivered = true
                return
            }
            val deliverResume =
                pauseDelivered &&
                    !resumeDelivered &&
                    select {
                        call.result.onJoin { false }
                        call.resumedSignal.onJoin { true }
                    }
            if (deliverResume) {
                resumeDelivered = true
            } else {
                call.result.await()
            }
        }
    }

    /** Scripted feed allocated without running UniFFI's Android native-cleaner constructor. */
    private class FixtureTransferFeed : AttachmentTransferSubscription(NoPointer) {
        lateinit var nextSnapshot: suspend () -> AttachmentTransferSnapshotFfi?
        var onRelease: (() -> Unit)? = null
        private var closed = false

        /** Observes completion without acquiring or cancelling native work. */
        override suspend fun next(): AttachmentTransferSnapshotFfi? {
            if (closed) return null
            return nextSnapshot()
        }

        /** Cancels observation only, preserving the fixture's native job. */
        override fun cancel() {
            closed = true
            onRelease?.invoke()
        }

        /** Releases only the observation lifetime. */
        override fun close() {
            closed = true
            onRelease?.invoke()
        }
    }

    /** Uses the repository's established constructor-free stub pattern for generated native handles. */
    private fun <T> nativeStub(type: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        @Suppress("UNCHECKED_CAST")
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
    }

    /** Discards the encrypted index as after restart; an optional key callback can hold test-owned reads. */
    fun reopenDisk(onKeyRequest: () -> Unit = {}) {
        val provider =
            DiskByteCacheKeyProvider {
                onKeyRequest()
                keyProvider.getOrCreate()
            }
        field("diskMediaCache").set(state, DiskByteCache(diskRoot, maxBytes = 4L * 1024 * 1024, keyProvider = provider))
    }

    /** Another view of the encrypted files that hold the display thumbnails. */
    fun openThumbnailDisk(provider: DiskByteCacheKeyProvider = keyProvider): DiskByteCache {
        val limit = 4L * 1024 * 1024
        return DiskByteCache(thumbnailRoot, maxBytes = limit, keyProvider = provider)
    }

    /** As [reopenDisk] for display thumbnails. Skip [prepareIndex] to gate the first index read too. */
    fun reopenThumbnails(
        prepareIndex: Boolean = true,
        onKeyRequest: (() -> Unit)? = null,
    ) {
        var started = false
        val provider =
            DiskByteCacheKeyProvider {
                if (started) onKeyRequest?.invoke()
                keyProvider.getOrCreate()
            }
        thumbnails = PersistentDisplayThumbnails(openThumbnailDisk(provider))
        if (prepareIndex && onKeyRequest != null) thumbnails.prepare()
        started = true
        field("displayThumbnails").set(state, thumbnails)
    }

    /** Damages only the payload authentication tag of this fixture's single encrypted entry. */
    fun corruptPayload(): java.io.File {
        val file = checkNotNull(diskRoot.listFiles()).single { it.extension == "enc" }
        RandomAccessFile(file, "rw").use {
            val offset = it.length() - 1
            it.seek(offset)
            val last = it.readByte().toInt()
            it.seek(offset)
            it.writeByte(last xor 1)
        }
        return file
    }

    /** Waits for real IO cache misses to register, so priority assertions cannot race test setup. */
    suspend fun awaitOwners(count: Int) =
        withContext(Dispatchers.IO) {
            withTimeout(10_000) {
                val owners = state.downloads.inFlightAttachmentAcquisitions
                val lockField = owners.javaClass.getDeclaredField("lock").apply { isAccessible = true }
                val entriesField = owners.javaClass.getDeclaredField("entries").apply { isAccessible = true }
                val lock = checkNotNull(lockField.get(owners))
                while (synchronized(lock) { (entriesField.get(owners) as Map<*, *>).size } != count) {
                    delay(1)
                }
            }
        }

    /** Waits for an explicit promotion to cross the real IO cache probe before completing native work. */
    suspend fun awaitExplicitDemands(count: Int) =
        withContext(Dispatchers.IO) {
            withTimeout(10_000) {
                while (explicitDemands.get() != count) delay(1)
            }
        }

    /** Cancels only fixture-owned work and deletes only its fresh temporary directory. */
    override fun close() {
        state.attachmentHandoffs.retireAccountsExcept(null)
        handoffScope.cancel()
        handoffLeaseFiles.clear()
        handoffAccountsRoot.deleteRecursively()
        state.mutationsScope.cancel()
        calls.forEach { it.result.cancel() }
        entered.close()
        root.deleteRecursively()
    }

    /** Builds a Robolectric-safe MDK handoff coordinator backed by this fixture's retained job bytes. */
    private fun createSyntheticHandoffCoordinator(appContext: Context): AttachmentHandoffCoordinator =
        AttachmentHandoffCoordinator(
            authority = attachmentHandoffAuthority(appContext),
            gateway =
                object : AttachmentHandoffGateway {
                    /** Materializes a confined handoff file from retained fixture bytes, or returns null if absent. */
                    override suspend fun openMessageHandoff(
                        accountRef: String,
                        groupIdHex: String,
                        target: AttachmentLocalTargetFfi,
                        control: HandoffTransferControl,
                    ): AttachmentHandoffFfi? {
                        val entryKey = key(accountRef, groupIdHex, target)
                        val bytes = jobs[entryKey]?.bytes ?: return null
                        val verification = nativeVerification
                        val lease = handoffLeaseSeq.incrementAndGet().toString(16).padStart(32, '0')
                        val file =
                            File(handoffAccountsRoot, "$accountRef/handoff/$lease/${verification.fileName}").apply {
                                parentFile?.mkdirs()
                                writeBytes(bytes)
                            }
                        handoffLeaseFiles[lease] = file
                        return AttachmentHandoffFfi(
                            lease = lease,
                            path = file.absolutePath,
                            byteCount = bytes.size.toULong(),
                            mediaType = verification.declaredMediaType,
                            fileName = verification.fileName,
                            verification = verification,
                        )
                    }

                    /** Unused in download-fixture tests. */
                    override suspend fun openDraftHandoff(
                        accountRef: String,
                        revision: MessageDraftRevisionFfi,
                        attachmentId: String,
                        control: HandoffTransferControl,
                    ): AttachmentHandoffFfi? = null

                    /** Deletes the synthetic handoff lease directory on release. */
                    override suspend fun releaseHandoff(lease: String) {
                        handoffLeaseFiles.remove(lease)?.parentFile?.deleteRecursively()
                    }
                },
            revokeGrant = { uri -> appContext.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) },
            allowedRoot = { handoffAccountsRoot },
            registry = AttachmentHandoffRegistry.shared,
            newControl = {
                object : HandoffTransferControl {
                    private val cancelled = AtomicBoolean(false)

                    /** Records transfer cancellation. */
                    override fun cancel() = cancelled.set(true)

                    /** Reports whether cancellation was requested. */
                    override fun isCancelled(): Boolean = cancelled.get()

                    /** Returns zero synthetic progress bytes. */
                    override fun processedBytes(): ULong = 0uL

                    /** No-op close for synthetic control. */
                    override fun close() = Unit
                }
            },
            releaseRetryDelaysMs = listOf(1L),
            ioDispatcher = Dispatchers.IO,
            coordinatorScope = handoffScope,
        )

    /** Closes and drains every scope the state owns on [main]; call before `Dispatchers.resetMain()`. */
    fun closeAndDrain(main: TestDispatcher) {
        close()
        val deadline = System.nanoTime() + DRAIN_TIMEOUT_NANOS
        while (state.ownedScopeJobs().onEach { it.cancel() }.any { !it.isCompleted }) {
            check(System.nanoTime() < deadline) { "cancelled app-state work never finished on Main" }
            main.scheduler.advanceUntilIdle()
            Thread.sleep(1)
        }
    }

    /** Marks the account list as successfully loaded, as an account read that returned no accounts does. */
    fun markAccountListLoaded() {
        state.accountListLoaded = true
    }

    /** Marks [accountRef]/[groupIdHex] as the active foreground conversation so Retry callbacks can deliver. */
    fun markConversationVisible(
        accountRef: String = ACCOUNT,
        groupIdHex: String = GROUP,
    ) {
        field("suppression").set(
            state,
            NotificationSuppression().onForeground().onActiveConversation(groupIdHex, accountRef),
        )
        state.attachmentOpens.setDestination(
            AttachmentOpenDestination(accountRef = accountRef, groupIdHex = groupIdHex, navigationGeneration = 1L),
        )
    }

    companion object {
        const val ACCOUNT = "synthetic-account"
        private const val DRAIN_TIMEOUT_NANOS = 10_000_000_000L
        val GROUP = "01".repeat(16)

        /** Returns distinct, account-scoped request identities without user content. */
        fun request(
            index: Int,
            account: String = ACCOUNT,
        ) = qualifiedRequest(index).copy(accountRef = account)

        /** Supplies a complete native identity while keeping the synthetic target network-free. */
        fun qualifiedRequest(index: Int = 0) =
            AttachmentTransferRequest(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                messageIdHex = (index + 17).toString(16).padStart(64, '0'),
                attachmentIndex = 0,
                sourceMessageIdHex = (index + 33).toString(16).padStart(64, '0'),
            )

        /** Carries distinct media descriptors; no locator can reach a network endpoint. */
        fun reference(index: Int) =
            MediaAttachmentReferenceFfi(
                locators = emptyList(),
                ciphertextSha256 = index.toString(16).padStart(64, '0'),
                plaintextSha256 = (index + 32).toString(16).padStart(64, '0'),
                nonceHex = "00".repeat(12),
                fileName = "image-$index.png",
                mediaType = "image/png",
                version = EncryptedMediaVersionFfi.V1,
                sourceEpoch = 1uL,
                dim = "128x128",
                thumbhash = null,
            )

        /** Reuses the existing test-only field injection convention without new production seams. */
        private fun field(name: String): java.lang.reflect.Field {
            val reflected = WhiteNoiseAppState::class.java.getDeclaredField(name)
            reflected.isAccessible = true
            return reflected
        }
    }
}
