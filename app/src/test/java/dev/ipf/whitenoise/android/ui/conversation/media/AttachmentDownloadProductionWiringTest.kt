package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.conversationControllerSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Attachment download wiring that no behavior test drives yet. Behavior tests own the rest:
 * `AttachmentCacheHoldTest` and `VideoTileCacheProbeReadinessTest` (video cache probing), `DownloadNeverOpensTest`
 * and `ConversationVoiceDownloadAnchorScreenshotTest` (image and voice download promotion), `MediaTileLifecycleTest`
 * (the opening label), `MediaDownloadHostRegressionTest` and `CachedAttachmentPlaintextBoundedReadTest` (read
 * budgets), and `MediaImageBubbleLatencyTest` (durable source leases).
 */
class AttachmentDownloadProductionWiringTest {
    /** Retained-file disk validation runs inside the cache probe's IO context, before returning to Main. */
    @Test
    fun videoCacheEffectValidatesRetainedFilesOnIo() {
        val effect =
            source("MediaVideoCache.kt")
                .substringAfter("internal fun rememberCachedVideoAttachmentFileState(")
                .substringBefore("/** Keeps a resolver")
                .normalized()

        assertTrue(
            "Retained-file validation must run before IO exits",
            "withContext(Dispatchers.IO) { val probed = probe(context, messageIdHex, attachmentIndex, reference) " +
                "probed to validatedAttachmentCacheFile(expectedFile) }" in effect,
        )
    }

    /** Clearing an invalid retained file restarts the viewer resolver, while playback failure still requires Retry. */
    @Test
    fun viewerCacheInvalidationRestartsOnlyAdmittedMaterialization() {
        val viewer = source("MediaVideoViewer.kt").substringAfter("internal fun VideoViewerPage(").normalized()
        val lifecycle =
            source("EphemeralVideoLifecycle.kt").functionBody("videoViewerMaterializationEffect").normalized()

        assertTrue("videoViewerMaterializationEffect(" in viewer)
        assertTrue(
            "LaunchedEffect( contentKey, sourceEpoch, isCurrent, reloadToken, localFileState.value," in lifecycle,
        )
        assertTrue("shouldLoadVideoViewerFile(isCurrent, localFileState.value, playbackInvalidated)" in lifecycle)
        assertTrue(shouldLoadVideoViewerFile(isCurrent = true, localFile = null, playbackInvalidated = false))
        assertFalse(shouldLoadVideoViewerFile(isCurrent = true, localFile = null, playbackInvalidated = true))
        assertFalse(shouldLoadVideoViewerFile(isCurrent = false, localFile = null, playbackInvalidated = false))
    }

    /** APK installer completion is owned by the app shell, not the originating bubble. */
    @Test
    fun installerHandoffOwnerOutlivesTheOriginatingFileBubble() {
        val confirmation = source("ReceivedApkInstallConfirmation.kt").normalized()
        val shell = projectSource("ui/navigation/MainShell.kt").normalized()
        val appState = projectSource("state/AppState.kt").normalized()
        val work = projectSource("state/AttachmentDownloadWork.kt").normalized()

        assertTrue("requestAttachmentInstallerHandoff(" in confirmation)
        assertTrue(
            "onPersistenceFailure = { appState.present(couldntOpenMessage, copyable = true) }" in confirmation,
        )
        assertTrue("attachmentInstallerHandoffEffect(appState" in shell)
        assertTrue("EncryptedAttachmentInstallerHandoffRecordStore.create(appContext)" in appState)
        assertTrue("EncryptedAttachmentInstallerHandoffRecordStore.create(context)" in work)
    }

    /**
     * Video taps promote their download, image intents survive a sourceEpoch upgrade, and each surface
     * restores only the reader's own download that MDK still holds parked for storage when its chat is reopened.
     */
    @Test
    fun visibleMediaPromotesAnAutomaticTransferWhenTheUserTapsIt() {
        val image = source("MediaImageBubbles.kt").normalized()
        val video = mediaVideoSources().normalized()
        val voice = source("MediaVoice.kt").normalized()

        val bubble = source("MediaImageBubbles.kt").functionBody("MediaImageBubble")
        assertTrue("intentIdentity = \"\$key#\$attachmentIndex\"" in bubble)
        assertTrue(
            "decodeKeys = listOf(controller, key, attachmentIndex, reference.sourceEpoch, isSeededPreview)" in bubble,
        )
        val tile = source("MediaImageBubbles.kt").functionBody("MediaImageGridTile")
        assertTrue("intentIdentity = \"\$messageIdHex#\$attachmentIndex\"" in tile)
        val videoBubble = source("MediaVideo.kt").functionBody("MediaVideoBubble")
        val videoTile = source("MediaVideoGridTile.kt").functionBody("MediaVideoGridTile")
        assertTrue("rememberVideoTileLoadState(" in videoBubble)
        assertTrue("rememberVideoTileLoadState(" in videoTile)
        assertTrue("promoteInteractiveDownload(" in videoBubble)
        assertTrue("promoteInteractiveDownload(" in videoTile)
        assertEquals(1, occurrences(video, "afterInteractiveRequest()"))
        assertEquals(2, occurrences(video, "persistedAttachmentDownloadEffect("))
        assertEquals(1, occurrences(image, "restoreParkedDownloadOnEntry("))
        assertEquals(1, occurrences(video, "restoreParkedDownloadOnEntry("))
        assertEquals(1, occurrences(voice, "restoreParkedDownloadOnEntry("))
        val readerPark = "parkedByReader = failed && storageFailed && materializationIntent.readerRequested,"
        assertEquals(1, occurrences(image, readerPark))
        assertEquals(1, occurrences(video, readerPark))
        assertEquals(1, occurrences(voice, readerPark))
    }

    @Test
    fun visualMediaPolicyUsesAMonotonicIntentAndHandlesQueuedCancellation() {
        val image = source("MediaImageBubbles.kt").normalized()
        val video = mediaVideoSources().normalized()
        val voice =
            listOf("MediaVoice.kt", "EphemeralPlaybackLifecycle.kt")
                .joinToString("\n") { source(it) }
                .normalized()
        val policy = source("AttachmentDownloadPolicy.kt").normalized()

        assertTrue("rememberVideoTileLoadState(" in source("MediaVideo.kt").functionBody("MediaVideoBubble"))
        assertTrue("rememberVideoTileLoadState(" in source("MediaVideoGridTile.kt").functionBody("MediaVideoGridTile"))
        assertEquals(1, occurrences(image, "rememberAttachmentMaterializationIntent("))
        assertEquals(1, occurrences(video, "rememberAttachmentMaterializationIntent("))
        assertEquals(1, occurrences(voice, "rememberAttachmentMaterializationIntent("))
        assertEquals(1, occurrences(image, "afterMaterializationFailure("))
        assertEquals(1, occurrences(video, "afterMaterializationFailure("))
        assertEquals(1, occurrences(voice, "afterMaterializationFailure("))
        assertTrue("cause is CancellationException -> afterProducerCancellation(cause)" in policy)
    }

    /** Only an image already on the device keeps its accessible viewer action; a download offers no open. */
    @Test
    fun clickableImageLoadingProgressHasAnAccessibleName() {
        val image = source("MediaImageBubbles.kt").normalized()
        val indicator = source("MediaImageFirstFrameHelpers.kt").functionBody("MediaImagePendingIndicator").normalized()

        assertTrue(
            "MediaImagePendingIndicator( " +
                "localBytesOnEntry = load.cachedPlaintextOnEntry || load.retainedPlaintextOnEntry, " +
                "openingLabel = openingLabel, downloadingLabel = downloadingLabel, openLabel = openLabel, " +
                "onOpen = ::dispatchViewerOpen, )" in image,
        )
        assertTrue(
            "if (localBytesOnEntry) { Modifier " +
                ".semantics { contentDescription = openingLabel } " +
                ".clickable(onClickLabel = openLabel, onClick = onOpen)" in indicator,
        )
        assertTrue("} else { Modifier.semantics { contentDescription = downloadingLabel } }" in indicator)
    }

    /** Guards file-open work against restarting for unrelated cache revisions. */
    @Test
    fun fileOpenEffectIsNotRestartedByUnrelatedCacheMutations() {
        val file = source("MediaFileBubble.kt").normalized()

        assertTrue(
            "LaunchedEffect( controller, pillKey, reference.sourceEpoch, " +
                "appState.attachmentOpens.revision, lifecycleOwner," in file,
        )
        assertFalse(
            "appState.attachmentOpens.revision, cacheRevision" in file,
        )
    }

    /** Guards that durable file-open intent survives until background availability is terminal. */
    @Test
    fun pendingFileOpenDoesNotReportFailureBeforeDurableCompletion() {
        val file = source("MediaFileBubble.kt").normalized()

        assertFalse("materializeMediaFileOrNotify(" in file)
        assertTrue("materialize = { acquireMediaFileForExternalOpenOrNull(" in file)
        assertTrue("awaitNextDurableAvailability = { controller.awaitNextAttachmentAvailability(" in file)
        assertTrue("awaitDurableWorkFinished = { controller.attachmentTransferRequest(" in file)
        assertTrue("attachmentDownloadWorkState(context, transfer)" in file)
        assertTrue("isCachedAfterDurableWork = { controller.hasCachedAttachmentAfterHydration(" in file)
        assertTrue("onTerminalFailure = { storageFull -> if (appState.attachmentOpens.consume(request))" in file)
        assertTrue(
            "AttachmentOpenTrace.finish(request, if (storageFull) \"storage_full\" else \"download_failed\")" in file,
        )
        assertTrue("presentUnavailableFile(appState, storageFull)" in file)
    }

    /** Interactive downloads enqueue durable work through one acquisition owner; terminal failure clears priority. */
    @Test
    fun everyInteractiveControllerDownloadHasDurableTerminalCleanup() {
        val controller = conversationControllerSource().normalized()
        val presentation = projectSource("state/ConversationAttachmentPresentation.kt").normalized()
        val worker = projectSource("state/AttachmentDownloadWorker.kt").normalized()

        assertTrue("attachmentPresentation.requestAttachmentTransfer(" in controller)
        assertTrue("attachmentPresentation.downloadAttachment(" in controller)
        assertTrue("appState.enqueueAttachmentDownload(request, priority)" in presentation)
        val resolver = projectSource("state/AttachmentPlaintextResolver.kt").normalized()
        assertTrue("internal suspend fun WhiteNoiseAppState.downloadAttachmentPlaintext(" in resolver)
        val byteDownload =
            resolver
                .substringAfter("internal suspend fun WhiteNoiseAppState.downloadAttachmentPlaintext(")
                .substringBefore("internal suspend fun WhiteNoiseAppState.downloadAttachmentPlaintextSource(")
        assertFalse("Byte reads must not bypass the native-aware source resolver", "downloadMedia(" in byteDownload)
        val sourceDownload =
            projectSource("state/AttachmentControllerCache.kt").substringAfter(
                "internal suspend fun ConversationController.downloadAttachmentSource(",
            )
        assertTrue(
            "File-backed consumers share the native-aware acquisition owner",
            "appState.downloadAttachmentPlaintextSource(" in sourceDownload &&
                "memoizedAttachmentAcquisition(" in resolver,
        )
        val durableDownload =
            projectSource("state/AppState.kt")
                .normalized()
                .substringAfter("internal suspend fun downloadAttachmentForDurableWork(")
                .substringBefore("suspend fun bootstrap()")
        assertTrue(
            "Durable cache hits must close a source lease instead of materializing large byte arrays",
            "downloadAttachmentPlaintextSource(" in durableDownload && ").use { }" in durableDownload,
        )
        assertFalse(
            "File-backed consumers must receive the whole lease, never a budgeted refusal",
            "nativeReadBudget" in sourceDownload || "nativeReadBudget" in durableDownload,
        )
        val retryDecision = worker.indexOf("if (shouldRetryAttachmentDownloadWork(")
        val terminalCleanup = worker.indexOf("intentStore.setInteractive(request, interactive = false)", retryDecision)
        val terminalFailure = worker.indexOf("Result.failure()", terminalCleanup)
        assertTrue(
            "A terminal worker failure must clear persisted interactive priority",
            retryDecision >= 0 && terminalCleanup > retryDecision && terminalFailure > terminalCleanup,
        )
    }

    /** Guards retained outgoing documents against bypassing transfer and encrypted-cache bookkeeping. */
    @Test
    fun retainedDocumentOpenStillUsesTransferCoordinator() {
        val access = source("MediaFileAccess.kt").normalized()
        val retainedBranch =
            access
                .substringAfter("if (retained != null)")
                .substringBefore("} else {")

        assertTrue(
            "Retained outgoing documents must preserve transfer state and encrypted-cache seeding",
            "requestAttachmentTransfer(" in retainedBranch && "retainedPlaintext = retained" in retainedBranch,
        )
    }

    /** The native draft, not a screen-owned URI list, owns unsent attachment bytes. */
    @Test
    fun conversationAttachmentDraftSurvivesScreenDisposal() {
        val disposal =
            projectSource("ui/conversation/ConversationMediaDraft.kt")
                .substringAfter("fun dispose()")
                .substringBefore("private suspend fun preparePhoto")
        assertFalse(
            "screen disposal must not delete the authoritative native draft",
            disposal.contains("stager.remove"),
        )
    }

    /** A cache-only render tries host copies first, reads MDK's retention through the guarded helper, never fetches. */
    @Test
    fun cacheOnlyImageRenderFallsBackToMdkRetentionWithoutATransfer() {
        val local = source("MediaImageCacheMaterialization.kt").normalized().substringAfter("if (allowNetwork)")
        val host = local.indexOf("controller.cachedAttachmentPlaintext(")
        val native = local.indexOf("controller.retainedNativeAttachmentBytes(")
        assertTrue("host copies must be tried before MDK retention", host in 0 until native)

        val read =
            projectSource("state/MediaCachePresentationSession.kt")
                .normalized()
                .substringAfter("fun ConversationController.retainedNativeAttachmentBytes(")
                .substringBefore("/** Reconcile presentation state")
        assertTrue("the read must go through the guarded off-main helper", "readRetainedAttachmentBytes(" in read)
        val transferStarts = listOf("downloadAttachment", "acquireNativeAttachment", "enqueue", "requestAttachment")
        assertFalse("a cache-only read must never start a transfer", transferStarts.any { it in read })
    }

    private fun occurrences(
        source: String,
        needle: String,
    ): Int = source.windowed(needle.length).count { it == needle }

    private fun source(fileName: String): String = projectSource("ui/conversation/media/$fileName")

    /** The video surfaces span the bubble, grid tile, cache, viewer, and ephemeral lifecycle files. */
    private fun mediaVideoSources(): String =
        listOf(
            "MediaVideo.kt",
            "MediaVideoGridTile.kt",
            "MediaVideoCache.kt",
            "MediaVideoViewer.kt",
            "EphemeralVideoLifecycle.kt",
        ).joinToString("\n") { source(it) }

    private fun projectSource(relativePath: String): String =
        appModuleFile("src/main/java/dev/ipf/whitenoise/android/$relativePath")
            .motionOwnerSource()

    private fun String.normalized(): String = replace(Regex("\\s+"), " ")
}
