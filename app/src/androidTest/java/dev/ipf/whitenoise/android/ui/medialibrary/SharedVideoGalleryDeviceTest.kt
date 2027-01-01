package dev.ipf.whitenoise.android.ui.medialibrary

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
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
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.FixtureMediaAssets
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.ACCOUNT_ID
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.GROUP_ID
import dev.ipf.whitenoise.android.state.DefaultNetworkCapabilities
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.media.MEDIA_VIEWER_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.VIDEO_VIEWER_SURFACE_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.videoAttachmentOpenTestTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Exercises the shipping gallery, downlink admission, and local video viewer on Android. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class SharedVideoGalleryDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** Browsing stays cold, Download all reaches a second page, and the later Play tap uses retained bytes. */
    @Test
    fun coldGalleryWaitsForBatchTapAndRetainedClipOpensLocally() {
        val context = compose.activity.applicationContext
        MarmotAndroid.initialize(context)
        val fixture = SharedVideoDeviceHistory(FixtureMediaAssets.video())
        val app = compose.runOnIdle { fixture.appState(context) }
        val controller =
            compose.runOnIdle {
                ConversationController(app, conversationTimelineTestGroup(), startOnConstruction = false)
            }
        val mounted = mutableStateOf(true)
        try {
            mountGallery(app, controller, mounted)
            val download = compose.activity.getString(R.string.media_tap_to_download)
            compose.waitUntil(WAIT_MS) {
                compose.onAllNodesWithContentDescription(download).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("shared.filter.Videos").performTouchInput { click() }
            compose.onNodeWithContentDescription(download).assertIsDisplayed()
            val olderTile = compose.onNodeWithTag(videoAttachmentOpenTestTag(fixture.older.messageIdHex, 0))
            olderTile.assertDoesNotExist()
            assertTrue(fixture.explicitRequests.isEmpty())
            assertEquals(0, fixture.automaticRequests.get())
            assertEquals(0, fixture.nativeReads.get())

            val bulk = compose.activity.getString(R.string.shared_video_download_all)
            compose.onNodeWithContentDescription(bulk).performTouchInput { click() }
            compose.waitUntil(WAIT_MS) { fixture.explicitRequests.size == 2 }
            olderTile.assertDoesNotExist()
            compose.onNodeWithTag(MEDIA_VIEWER_CONTENT_TAG).assertDoesNotExist()
            assertEquals(0, fixture.nativeReads.get())

            val play = compose.activity.getString(R.string.reply_media_video)
            compose.waitUntil(WAIT_MS) {
                compose.onAllNodesWithContentDescription(play).fetchSemanticsNodes().size == 1
            }
            compose.runOnIdle { app.network.noteActiveNetworkSnapshot(isOnline = false) }
            compose
                .onNodeWithTag(videoAttachmentOpenTestTag(fixture.newer.messageIdHex, 0))
                .performTouchInput { click() }
            compose.waitUntil(WAIT_MS) {
                compose.onAllNodesWithTag(VIDEO_VIEWER_SURFACE_TAG).fetchSemanticsNodes().size == 1
            }
            assertTrue(fixture.nativeReads.get() > 0)
            assertEquals(listOf(fixture.newer.messageIdHex, fixture.older.messageIdHex), fixture.explicitRequests)
            assertEquals(0, fixture.automaticRequests.get())
        } finally {
            compose.runOnIdle {
                mounted.value = false
                controller.onCleared()
            }
            compose.waitForIdle()
            context.deleteSharedPreferences(fixture.account)
        }
    }

    /** Mounts the same shared gallery used by a conversation and lets the test dispose it. */
    private fun mountGallery(
        app: WhiteNoiseAppState,
        controller: ConversationController,
        mounted: MutableState<Boolean>,
    ) {
        compose.setContent {
            WhiteNoiseTheme {
                if (mounted.value) {
                    SharedContentDestination(
                        tiles = emptySharedMediaTiles(),
                        history = setOf(AttachmentCategoryFfi.IMAGE, AttachmentCategoryFfi.VIDEO),
                        controller = controller,
                        appState = app,
                        selectedCategory = SharedContentCategory.Media,
                        onSelectCategory = {},
                        onBack = { mounted.value = false },
                        onJumpToMessage = {},
                    )
                }
            }
        }
    }

    private companion object {
        const val WAIT_MS = 15_000L
    }
}

/** Scripted MDK boundary with a real MP4 already present only after an explicit demand. */
private class SharedVideoDeviceHistory(
    private val video: ByteArray,
) {
    val account = "shared-video-device-${UUID.randomUUID()}"
    val newer = entry("21", "New clip.mp4")
    val older = entry("22", "Older clip.mp4")
    val explicitRequests = CopyOnWriteArrayList<String>()
    val automaticRequests = AtomicInteger()
    val nativeReads = AtomicInteger()

    /** Keeps account settings and runtime separate from any existing test install. */
    fun appState(context: Context) =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(AccountSummaryFfi(account, ACCOUNT_ID, true, false, false, true, false)),
            activeAccountRef = account,
            profileReader = { null },
            profileRefreshRequest = {},
            preferences = context.getSharedPreferences(account, Context.MODE_PRIVATE),
            schedulePushWakeRecovery = { false },
            marmotRuntimeFactory = { error("Shared video fixture must stay offline") },
            initialMarmotRuntime = AppMarmotRuntime(account, runtime()),
        ).apply {
            runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = account)
            network.noteActiveNetworkSnapshot(
                isOnline = true,
                networkTypes = setOf(MediaAutoDownloadNetwork.WiFi),
                defaultCapabilities = DefaultNetworkCapabilities(isValidated = true, hasUnmeteredInternet = true),
            )
            setMediaAutoDownload(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.WiFi, true)
            check(shouldAutoDownloadMedia(MediaAutoDownloadType.Video))
        }

    /** Pages separately so a bulk scan can request a clip with no composed tile. */
    private fun runtime(): MarmotInterface =
        object : MarmotInterface by transferRuntime() {
            /** Returns one history page per cursor. */
            override suspend fun attachmentHistoryPage(
                account: String,
                groupIdHex: String,
                limit: UInt,
                cursor: AttachmentHistoryCursor?,
            ): AttachmentPageReadFfi {
                check(account == this@SharedVideoDeviceHistory.account && groupIdHex == GROUP_ID)
                val next = if (cursor == null) OlderPage() else null
                val entries = if (cursor == null) listOf(newer) else listOf(older)
                return AttachmentPageReadFfi.Page(AttachmentPageFfi(entries, HistoryVersion(), next, next != null))
            }

            /** Keeps the local history generation stable throughout the test. */
            override suspend fun attachmentHistoryVersion(
                account: String,
                groupIdHex: String,
            ): AttachmentHistoryVersion = HistoryVersion()
        }

    /** Observes the same request boundary used by the app-owned acquisition. */
    @Suppress("CyclomaticComplexMethod")
    private fun transferRuntime(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { _, method, args ->
            when (method.name.substringBefore('-')) {
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "attachmentLocalAssets" -> targets(args).map(::asset)
                "attachmentTransferSnapshot" -> AttachmentTransferSnapshotFfi(targets(args).map(::status))
                "subscribeAttachmentTransfers" ->
                    TransferFeed(AttachmentTransferSnapshotFfi(targets(args).map(::status)))
                "requestExplicitAttachment" ->
                    (checkNotNull(args)[2] as AttachmentLocalTargetFfi).messageIdHex.also {
                        explicitRequests += it
                    }
                "requestAutomaticAttachment" ->
                    error("Unexpected automatic request ${automaticRequests.incrementAndGet()}")
                "readAttachmentAsset" -> {
                    nativeReads.incrementAndGet()
                    val offset = (checkNotNull(args)[2] as Number).toInt()
                    val limit = (args[3] as Number).toInt()
                    AttachmentLocalBytesFfi(true, video.copyOfRange(offset, minOf(video.size, offset + limit)))
                }
                else -> error("Unexpected shared video fixture call ${method.name}")
            }
        } as MarmotInterface

    /** Native list positions match the input target order. */
    @Suppress("UNCHECKED_CAST")
    private fun targets(args: Array<out Any?>?) = checkNotNull(args)[2] as List<AttachmentLocalTargetFfi>

    /** Makes local data available only once the exact message was explicitly requested. */
    private fun asset(target: AttachmentLocalTargetFfi): AttachmentLocalAssetFfi {
        if (target.messageIdHex !in explicitRequests) return AttachmentLocalAssetFfi(null, 0uL, null)
        val verification =
            AttachmentVerificationFfi(
                AttachmentKindFfi.MP4,
                "video/mp4",
                AttachmentDeclaredMatchFfi.MATCHES,
                AttachmentOpenClassFfi.MEDIA,
                "clip.mp4",
            )
        return AttachmentLocalAssetFfi(target.messageIdHex, video.size.toULong(), verification)
    }

    /** Explicit demand admits and retains the simulated body immediately. */
    private fun status(target: AttachmentLocalTargetFfi): AttachmentTransferStatusFfi {
        val ready = target.messageIdHex in explicitRequests
        val state = if (ready) AttachmentTransferStateFfi.READY else AttachmentTransferStateFfi.NOT_REQUESTED
        return AttachmentTransferStatusFfi(target.messageIdHex.takeIf { ready }, state, null, 0uL, 0uL, null, null)
    }

    private class OlderPage : AttachmentHistoryCursor(NoPointer)

    private class HistoryVersion : AttachmentHistoryVersion(NoPointer) {
        /** All local reads observe the same history generation. */
        override fun changeSince(previous: AttachmentHistoryVersion) = AttachmentHistoryChangeFfi.UNCHANGED
    }

    private class TransferFeed(
        private val initial: AttachmentTransferSnapshotFfi,
    ) : AttachmentTransferSubscription(NoPointer) {
        private var sent = false

        /** Supplies the pre-demand snapshot and otherwise waits for its observer to close. */
        override suspend fun next(): AttachmentTransferSnapshotFfi {
            if (sent) awaitCancellation()
            sent = true
            return initial
        }

        /** No native handle was allocated for this simulated feed. */
        override fun cancel() = Unit

        /** No native handle was allocated for this simulated feed. */
        override fun close() = Unit
    }

    /** A confirmed video sent earlier from a different account. */
    private fun entry(
        id: String,
        name: String,
    ) = AttachmentEntryFfi(
        id.repeat(32),
        id.repeat(32),
        "31".repeat(32),
        1_700_000_000u,
        1_700_000_000u,
        1u,
        AttachmentCategoryFfi.VIDEO,
        AttachmentRoleFfi.SHARED,
        MediaAttachmentOutcomeFfi.Accepted(
            0u,
            MediaAttachmentReferenceFfi(
                emptyList(),
                id.repeat(32),
                "41".repeat(32),
                "51".repeat(12),
                name,
                "video/mp4",
                EncryptedMediaVersionFfi.V2,
                1u,
                null,
                null,
                null,
            ),
        ),
    )
}
