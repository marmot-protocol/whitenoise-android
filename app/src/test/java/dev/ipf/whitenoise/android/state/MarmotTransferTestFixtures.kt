package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.EmojiSetAssetFfi
import dev.ipf.marmotkit.EmojiSetCoverFfi
import dev.ipf.marmotkit.EmojiSetEmojiFfi
import dev.ipf.marmotkit.EmojiSetFfi
import dev.ipf.marmotkit.EmojiSetSyncResultFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.InstalledCustomEmojiAssetFfi
import dev.ipf.marmotkit.InstalledCustomEmojiFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaDownloadResultFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.StickerAssetFfi
import dev.ipf.marmotkit.StickerFfi
import dev.ipf.marmotkit.StickerPackFfi
import dev.ipf.marmotkit.StickerSyncResultFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.UserEmojiListFfi
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import java.lang.reflect.Proxy
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation

/** Deterministic FFI fixtures and proxy helpers for [MarmotTransferDispatcherIsolationCoverageTest]. */
internal object MarmotTransferTestFixtures {
    const val ACCOUNT = "personal"
    const val IO_THREAD_NAME = "wn-marmot-io-lane"
    const val TRANSFER_THREAD_NAME = "wn-marmot-transfer-lane"
    val SELF_HEX = "ab".repeat(32)
    val SOURCE_GROUP = "11".repeat(32)
    val TARGET_GROUP = "22".repeat(32)
    val SOURCE_MSG = "33".repeat(32)
    val TINY_PNG: ByteArray =
        Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
        )
    private val OBJECT_METHODS = setOf("toString", "hashCode", "equals")
    private val LOCAL_READ_METHODS =
        setOf(
            "timelineMessages",
            "parseMarkdown",
            "markTimelineMessageRead",
            "recordHostTiming",
            "chatListRow",
            "groupDetails",
            "emojiSets",
            "emojiSet",
            "readInstalledCustomEmoji",
            "stickerPacks",
            "stickerPackShareLink",
        )
    private val TRANSFER_PROXY_METHODS =
        setOf(
            "downloadMedia",
            "uploadMedia",
            "downloadGroupBlossomImage",
            "uploadProfileImage",
            "catchUpAccounts",
            "catchUpAccountsWithId",
            "syncEmojiSets",
            "userEmojiList",
            "fetchEmojiSet",
            "fetchEmojiSetCover",
            "fetchEmojiSetAsset",
            "syncStickerPacks",
            "fetchStickerPack",
            "installStickerPack",
            "uninstallStickerPack",
            "fetchStickerAsset",
        )

    /** Dynamic `MarmotInterface` proxy answering local reads and transfer calls while optionally stalling transfers. */
    fun marmotProxy(
        onCall: (String) -> Unit = {},
        onTransferCall: (String) -> Unit = {},
    ): MarmotInterface {
        val admittedTokens = ConcurrentLinkedQueue<String>()
        val counter = AtomicInteger(0)
        return Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            val name = method.name.substringBefore('-')
            if (name !in OBJECT_METHODS) onCall(name)
            answerMarmotCall(proxy, name, arguments, admittedTokens, counter, onTransferCall)
        } as MarmotInterface
    }

    /** Minimal proxy for unused `PushWakeRecoveryHost` members in queued-staleness tests. */
    fun unusedPushWakeHost(state: WhiteNoiseAppState): PushWakeRecoveryHost =
        Proxy.newProxyInstance(
            PushWakeRecoveryHost::class.java.classLoader,
            arrayOf(PushWakeRecoveryHost::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getActiveAccountRef" -> state.activeAccountRef
                else -> error("Unexpected host call: ${method.name}")
            }
        } as PushWakeRecoveryHost

    /** Builds a deterministic encrypted attachment reference for forward tests. */
    fun mediaReference(
        fileName: String,
        hashByte: String,
    ) = MediaAttachmentReferenceFfi(
        version = EncryptedMediaVersionFfi.V1,
        fileName = fileName,
        mediaType = "text/plain",
        plaintextSha256 = hashByte.repeat(64),
        ciphertextSha256 = "c".repeat(64),
        nonceHex = "0".repeat(24),
        dim = null,
        thumbhash = null,
        sourceEpoch = 1uL,
        locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = "https://blossom.example/$fileName")),
    )

    /** Builds a group message notification update pointing at [TARGET_GROUP]. */
    fun groupNotificationUpdate() =
        stateBNotificationUpdate().copy(
            notificationKey = "message:$ACCOUNT:msg-5387",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            accountRef = ACCOUNT,
            accountIdHex = SELF_HEX,
            groupIdHex = TARGET_GROUP,
            isDm = false,
            messageIdHex = "msg-5387",
            sender = NotificationUserFfi(accountIdHex = "a".repeat(64), displayName = "Alice", pictureUrl = null),
            receiver = NotificationUserFfi(accountIdHex = SELF_HEX, displayName = "Bob", pictureUrl = null),
            previewText = "hello",
            isFromSelf = false,
        )

    /** Builds a deterministic `EmojiSetFfi` fixture for backend routing tests. */
    fun fixtureEmojiSet() =
        EmojiSetFfi(
            coordinate = "30030:$SELF_HEX:sample",
            kind = 30030u,
            authorPubkeyHex = SELF_HEX,
            identifier = "sample",
            eventIdHex = "44".repeat(32),
            createdAt = 1uL,
            title = "Sample",
            description = "Sample set",
            imageUrl = "https://blossom.example/cover.png",
            emoji = listOf(EmojiSetEmojiFfi("wave", "https://blossom.example/wave.png")),
            skipped = emptyList(),
            skippedCount = 0u,
            installed = null,
        )

    /** Routes one reflective [MarmotInterface] invocation to its deterministic fixture result. */
    @Suppress("LongParameterList")
    private fun answerMarmotCall(
        proxy: Any,
        name: String,
        arguments: Array<Any?>?,
        admittedTokens: ConcurrentLinkedQueue<String>,
        counter: AtomicInteger,
        onTransferCall: (String) -> Unit,
    ): Any? =
        when (name) {
            "toString" -> "MarmotTransferIsolationProxy"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === arguments?.firstOrNull()
            "localSendStatus" ->
                if (arguments!![2] in admittedTokens) LocalSendStatusFfi.EngineOwned("11".repeat(32)) else null
            "sendTextWithClientToken", "sendPreparedMediaWithClientToken" -> {
                val token = arguments!![if (name == "sendTextWithClientToken") 3 else 4] as String
                admittedTokens += token
                LocalSendAcceptanceFfi(clientToken = token, messageIdHex = "id-${counter.incrementAndGet()}")
            }
            in LOCAL_READ_METHODS -> answerLocalRead(name)
            in TRANSFER_PROXY_METHODS -> answerTransferCall(name, onTransferCall)
            else -> failUnexpectedCall(name, arguments)
        }

    /** Returns canned local DB/projection results for short FFI calls. */
    private fun answerLocalRead(name: String): Any? =
        when (name) {
            "timelineMessages" -> TimelinePageFfi(messages = emptyList(), hasMoreBefore = false, hasMoreAfter = false)
            "parseMarkdown" ->
                MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0))
            "markTimelineMessageRead" -> null
            "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
            "chatListRow" -> stateBChatRow()
            "groupDetails" -> fixtureGroupDetails()
            "emojiSets", "stickerPacks" -> emptyList<Any>()
            "emojiSet" -> fixtureEmojiSet()
            "readInstalledCustomEmoji" -> InstalledCustomEmojiAssetFfi(fixtureInstalledEmoji(), TINY_PNG)
            "stickerPackShareLink" -> "https://example.test/pack"
            else -> error("Unexpected local read: $name")
        }

    /** Returns canned transfer/pack/catch-up results after invoking [onTransferCall]. */
    @Suppress("CyclomaticComplexMethod")
    private fun answerTransferCall(
        name: String,
        onTransferCall: (String) -> Unit,
    ): Any {
        onTransferCall(name)
        return when (name) {
            "downloadMedia" ->
                MediaDownloadResultFfi(
                    plaintext = byteArrayOf(1, 2, 3, 4),
                    fileName = "note.txt",
                    mediaType = "text/plain",
                    sizeBytes = 4uL,
                    verification = verifiedTestText("note.txt"),
                )
            "uploadMedia" ->
                MediaUploadResultFfi(
                    attachments =
                        listOf(
                            MediaUploadAttachmentResultFfi(
                                reference = mediaReference("uploaded.txt", "d"),
                                encryptedSizeBytes = 20uL,
                            ),
                        ),
                    sent = null,
                )
            "downloadGroupBlossomImage" -> TINY_PNG
            "uploadProfileImage" -> "https://blossom.example/avatar.png"
            "uninstallStickerPack" -> Unit
            "catchUpAccounts", CATCH_UP_WITH_ID_METHOD, "catchUpAccountsWithId" -> 0UL
            "syncEmojiSets" -> EmojiSetSyncResultFfi(0u, 0u, complete = true)
            "userEmojiList" -> UserEmojiListFfi(null, null, null, emptyList(), emptyList(), complete = true)
            "fetchEmojiSet" -> fixtureEmojiSet()
            "fetchEmojiSetCover" ->
                EmojiSetCoverFfi("30030:$SELF_HEX:sample", "image/png", 1u, 1u, 1u, "77".repeat(32), TINY_PNG)
            "fetchEmojiSetAsset" ->
                EmojiSetAssetFfi("30030:$SELF_HEX:sample", "wave", "image/png", 1u, 1u, 1u, "88".repeat(32), TINY_PNG)
            "syncStickerPacks" -> StickerSyncResultFfi(0u, 0u, 0u, 0u)
            "fetchStickerPack", "installStickerPack" -> fixtureStickerPack()
            "fetchStickerAsset" -> StickerAssetFfi(fixtureSticker(), TINY_PNG)
            else -> error("Unexpected transfer call: $name")
        }
    }

    /** Raises a clear failure when an unexpected native method is invoked on the test proxy. */
    private fun failUnexpectedCall(
        name: String,
        arguments: Array<Any?>?,
    ): Nothing =
        if (arguments?.lastOrNull() is Continuation<*>) {
            error("Unexpected Marmot call: $name")
        } else {
            throw UnsupportedOperationException("Unexpected Marmot call: $name")
        }

    /** Builds deterministic encrypted group details for notification Blossom avatar loading. */
    private fun fixtureGroupDetails(): GroupDetailsFfi {
        val group =
            ShotsFixtures
                .group(
                    groupIdHex = TARGET_GROUP,
                    name = "Team",
                    admins = listOf(SELF_HEX),
                    nostrGroupIdHex = "22".repeat(32),
                ).copy(avatarUrl = null, imageHashHex = "33".repeat(32), pendingConfirmation = false)
        return GroupDetailsFfi(
            group = group,
            members = emptyList(),
            mlsState =
                AppGroupMlsStateFfi(
                    groupIdHex = group.groupIdHex,
                    protocolProfile = group.protocolProfile,
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                    epoch = 1uL,
                    memberCount = 2u,
                    unrecoverable = false,
                    requiredAppComponents = emptyList(),
                    disbandingEnabled = false,
                    disbanding = false,
                    disbandingBlockers = emptyList(),
                    disbandRequest = null,
                    encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
                ),
        )
    }

    /** Builds a deterministic `InstalledCustomEmojiFfi` metadata record. */
    private fun fixtureInstalledEmoji() =
        InstalledCustomEmojiFfi(
            setCoordinate = "30030:$SELF_HEX:sample",
            setTitle = "Sample",
            authorPubkeyHex = SELF_HEX,
            shortcode = "wave",
            mime = "image/png",
            width = 1u,
            height = 1u,
            frames = 1u,
            sha256 = "99".repeat(32),
            byteLen = TINY_PNG.size.toULong(),
            shortcodeCollision = false,
        )

    /** Builds a deterministic `StickerPackFfi` fixture for sticker library routing tests. */
    private fun fixtureStickerPack() =
        StickerPackFfi(
            coordinate = "30079:$SELF_HEX:pack",
            authorPubkeyHex = SELF_HEX,
            identifier = "pack",
            eventIdHex = "55".repeat(32),
            createdAt = 1uL,
            title = "Pack",
            description = null,
            cover = null,
            stickers = listOf(fixtureSticker()),
            license = null,
            installed = false,
        )

    /** Builds a deterministic `StickerFfi` fixture for sticker asset tests. */
    private fun fixtureSticker() =
        StickerFfi(
            packCoordinate = "30079:$SELF_HEX:pack",
            shortcode = "hi",
            url = "https://blossom.example/hi.png",
            plaintextSha256 = "66".repeat(32),
            mime = "image/png",
            width = 64u,
            height = 64u,
            alt = null,
            emoji = null,
        )
}
