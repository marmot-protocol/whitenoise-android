package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards draft preparation, restore, send, PDF inspection, preview metadata, and collection launch/recovery
 * against holding locks across untrusted provider I/O or issuing unbounded ContentResolver reads (#5847).
 */
class DraftProviderStallCoverageTest {
    /** No `preparationMutex`, `commitMutex`, or `withStoredDraftAdmission` block may hold locks across provider I/O. */
    @Test
    fun preparationCommitAndStoredDraftLocksNeverHoldProviderIo() {
        val paths =
            listOf(
                DRAFT_PATH,
                EXECUTION_PATH,
                PREPARATION_PATH,
                REMOVALS_PATH,
                STAGER_PATH,
                STAGER_READS_PATH,
                COLLECTION_RESTORE_PATH,
            )
        paths.forEach { path ->
            val violations = providerIoViolationsInsideMutex(appModuleSource(path))
            assertTrue("$path holds lock across provider I/O: $violations", violations.isEmpty())
        }
    }

    /** Negative self-test: hidden, multi-line, bare `.lock()`, wrapper, and stored-draft lock provider reads fail. */
    @Test
    fun mutexScannerRejectsHiddenMultilineWrapperAndCommitMutexProviderReads() {
        val samples =
            listOf(
                "suspend fun f() { preparationMutex\n.withLock { attachmentReader.readDocumentDraft(u, true) } }",
                "suspend fun f() { preparationMutex.lock() }",
                "suspend fun f() { commitMutex.withOptionalLock { contentResolver.openInputStream(uri) } }",
                "suspend fun f() { preparationMutex.withLock { acquireBoundedUriSource(r, s, u, 1L, o) } }",
                "suspend fun f() { preparationMutex.withLock { runBoundedProviderRead { safeGetType(r, u) } } }",
                "suspend fun f() { preparationMutex.withLock { appState.reconcileDraftSends(a, c) } }",
                "suspend fun f() { withStoredDraftAdmission(a, g) { runBoundedProviderRead { readable(u) } } }",
                "suspend fun f() { withStoredDraftAdmission(a, g) { probeUnrecoverableCollectionItems(op, r, d) } }",
                "suspend fun f() { withStoredDraftAdmission(a, g) { (::probeUnrecoverableCollectionItems)(o, r, d) } }",
            )
        samples.forEach { sample ->
            assertFalse("Expected violation for: $sample", providerIoViolationsInsideMutex(sample).isEmpty())
        }
        val commentOnly =
            """
            suspend fun ok() {
                // preparationMutex.withLock { safeGetType(resolver, uri) }
                preparationMutex.withLock {
                    val x = "openInputStream(uri)"
                }
            }
            """.trimIndent()
        assertTrue(providerIoViolationsInsideMutex(commentOnly).isEmpty())
    }

    /** Every draft, reader, stager, and in-memory media provider-read entry point routes through the stall watchdog. */
    @Test
    fun providerReadEntryPointsRouteThroughWatchdog() {
        val reader = stripKotlinCommentsAndStrings(appModuleSource(READER_PATH))
        val pickedDocs = reader.functionBody("readPickedDocuments")
        val pickedImages = reader.functionBody("readPickedImages")
        val draftDoc = declarationSlice(reader, "readDocumentDraftOutcome")
        val draftVisual = declarationSlice(reader, "readVisualDraftOutcome")
        assertTrue("readPickedDocuments must use guarded watchdog", "readGuardedDocumentInto(" in pickedDocs)
        assertTrue("readPickedImages must use isolated budget watchdog", "readGuardedVisualOutcome(" in pickedImages)
        assertTrue("readDocumentDraftOutcome must use guarded watchdog", "runGuardedDraftRead(" in draftDoc)
        assertTrue("readVisualDraftOutcome must use guarded watchdog", "runGuardedDraftRead(" in draftVisual)
        listOf("readRawAnimatedImageAttachment", "readRawDocument", "readFileBackedDocument", "readFileBackedVideo")
            .forEach { method ->
                val body = declarationSlice(reader, method)
                assertFalse("$method must not call bare openInputStream", "openInputStream(" in body)
                assertFalse("$method must not call bare queryContentSize", "queryContentSize(" in body)
            }

        val stager = stripKotlinCommentsAndStrings(appModuleSource(STAGER_PATH))
        val stagerReads = stripKotlinCommentsAndStrings(appModuleSource(STAGER_READS_PATH))
        val stageBody = stager.functionBody("stage")
        val permitted = declarationSlice(stagerReads, "acquirePermittedUriSource")
        val acquire = declarationSlice(stagerReads, "acquireBoundedUriSource")
        assertTrue(
            "PhotoDraftStager.stage must acquire permitted URI source",
            "acquirePermittedUriSource(" in stageBody,
        )
        assertTrue(
            "acquirePermittedUriSource must delegate to bounded source",
            "acquireBoundedUriSource(" in permitted,
        )
        assertTrue("acquireBoundedUriSource must use watchdog", "runBoundedProviderRead(" in acquire)
        assertTrue("acquireBoundedUriSource must use openBoundedInputStream", "openBoundedInputStream(" in acquire)

        val execution = stripKotlinCommentsAndStrings(appModuleSource(EXECUTION_PATH))
        val photoSlot = execution.functionBody("preparePhotoSlot")
        val stageSlot = execution.functionBody("stagePhotoSlot")
        assertTrue("preparePhotoSlot must bound every safeGetType", allCallsBoundedByWatchdog(photoSlot, "safeGetType"))
        assertTrue(
            "SourceTimedOut must fail cleanly",
            "PhotoDraftStageResult.SourceTimedOut -> failTimedOutVisual(" in stageSlot,
        )

        val pipeline = stripKotlinCommentsAndStrings(appModuleSource(PIPELINE_PATH))
        listOf("imageAnimationStatus", "readOriginalImageForUpload", "readVideoForUpload").forEach { method ->
            val slice = declarationSlice(pipeline, method)
            assertFalse("$method must use openBoundedInputStream", "openInputStream(" in slice)
        }
        val names = stripKotlinCommentsAndStrings(appModuleSource(OUTGOING_NAMES_PATH))
        assertFalse("DocumentImageSniff.readHeader must use openBoundedInputStream", "openInputStream(" in names)
        val passthrough = stripKotlinCommentsAndStrings(appModuleSource(JPEG_PASSTHROUGH_PATH))
        assertFalse("readBoundedLocalBytes must use openBoundedInputStream", "openInputStream(" in passthrough)
    }

    /** Send fallback, PDF inspection, and collection refusal paths bound every provider probe. */
    @Test
    fun siblingSendPdfAndCollectionRefusalPathsBoundProviderReads() {
        val sender = stripKotlinCommentsAndStrings(appModuleSource(SENDER_PATH))
        val prepareStaged = sender.functionBody("prepareStagedAttachments")
        assertTrue(
            "prepareStagedAttachments must bound every safeGetType",
            allCallsBoundedByWatchdog(prepareStaged, "safeGetType"),
        )

        val colSender = stripKotlinCommentsAndStrings(appModuleSource(COLLECTION_SENDER_PATH))
        val refusal = declarationSlice(colSender, "refusalMessage")
        assertFalse("refusalMessage must not call bare canReadCollectionUri", "canReadCollectionUri(" in refusal)
        val timedOutIdx = refusal.indexOf("providerTimedOut")
        val probeIdx = refusal.indexOf("isCollectionUriUnreadableBounded(")
        assertTrue("refusalMessage must check providerTimedOut before probing", timedOutIdx in 0 until probeIdx)

        val colProgress = stripKotlinCommentsAndStrings(appModuleSource(COLLECTION_PROGRESS_PATH))
        val boundedUnreadable = colProgress.functionBody("isCollectionUriUnreadableBounded")
        assertTrue(
            "isCollectionUriUnreadableBounded must bound canReadCollectionUri",
            allCallsBoundedByWatchdog(boundedUnreadable, "canReadCollectionUri"),
        )

        val pdf = stripKotlinCommentsAndStrings(appModuleSource(PDF_PATH))
        val inspectPdf = declarationSlice(pdf, "inspectComposerPdf")
        val withSnapshot = pdf.functionBody("withProviderPdfSnapshot")
        val readSnapshot = pdf.functionBody("readProviderPdfSnapshot")
        assertTrue("inspectComposerPdf must bound safeGetType", allCallsBoundedByWatchdog(inspectPdf, "safeGetType"))
        assertTrue("withProviderPdfSnapshot must use watchdog", "runBoundedProviderRead(" in withSnapshot)
        assertTrue("readProviderPdfSnapshot must use openBoundedInputStream", "openBoundedInputStream(" in readSnapshot)
        assertFalse("readProviderPdfSnapshot must not call bare openInputStream", "openInputStream(" in readSnapshot)
    }

    /** Collection launch, draft/collection restore, and shelf preview metadata bound every provider probe. */
    @Test
    fun collectionLaunchRestoreAndPreviewMetadataPathsBoundProviderReads() {
        val launch = stripKotlinCommentsAndStrings(appModuleSource(COLLECTION_LAUNCH_PATH))
        val preparation = stripKotlinCommentsAndStrings(appModuleSource(PREPARATION_PATH))
        val resolveSizes = preparation.functionBody("resolveCollectionItemSizes")
        assertTrue(
            "startCollectionSend must resolve sizes with watchdog",
            "resolveCollectionItemSizes(" in launch.functionBody("startCollectionSend"),
        )
        assertTrue(
            "resolveCollectionItemSizes must bound queryBoundedContentSize",
            allCallsBoundedByWatchdog(resolveSizes, "queryBoundedContentSize"),
        )

        val restore = stripKotlinCommentsAndStrings(appModuleSource(DRAFT_RESTORE_PATH))
        val materializeAll = restore.functionBody("materializeAll")
        assertTrue("materializeAll must call isReadableBounded", "isReadableBounded(" in materializeAll)
        assertFalse(
            "materializeAll must not call bare isReadable",
            Regex("""\bisReadable\(""").containsMatchIn(materializeAll),
        )

        val collectionRestore = stripKotlinCommentsAndStrings(appModuleSource(COLLECTION_RESTORE_PATH))
        val probeItems = collectionRestore.functionBody("probeUnrecoverableCollectionItems")
        assertTrue(
            "probeUnrecoverableCollectionItems must bound readable",
            allCallsBoundedByWatchdog(probeItems, "readable"),
        )
        assertTrue(
            "probeUnrecoverableCollectionItems must keep Saturated retryable",
            "ProviderReadResult.Saturated" in probeItems,
        )

        val preview = stripKotlinCommentsAndStrings(appModuleSource(PREVIEW_PATH))
        val previewMeta = preview.functionBody("rememberPreviewMetadata")
        assertTrue(
            "rememberPreviewMetadata must use loadBoundedPreviewMetadata",
            "loadBoundedPreviewMetadata(" in previewMeta,
        )
        val metaLoader = stripKotlinCommentsAndStrings(appModuleSource(PREVIEW_METADATA_LOADER_PATH))
        val loaderBody = metaLoader.functionBody("loadBoundedPreviewMetadata")
        assertTrue(
            "loadBoundedPreviewMetadata must bound safeGetType",
            allCallsBoundedByWatchdog(loaderBody, "safeGetType"),
        )
        assertTrue(
            "loadBoundedPreviewMetadata must bound queryDisplayName",
            allCallsBoundedByWatchdog(loaderBody, "queryDisplayName"),
        )
    }

    /** Send's early-photo path classifies, plans and copies unprepared photos only through stall-watched reads. */
    @Test
    fun earlyPhotoSendPathsBoundProviderReads() {
        val readiness = stripKotlinCommentsAndStrings(appModuleSource(EARLY_READINESS_PATH))
        assertTrue(
            "EarlyPhotoReadiness.classify must bound safeGetType",
            allCallsBoundedByWatchdog(readiness.functionBody("classify"), "safeGetType"),
        )
        val reads = stripKotlinCommentsAndStrings(appModuleSource(EARLY_READS_PATH))
        assertTrue(
            "resolveUnpreparedPhotoTypes must bound safeGetType",
            allCallsBoundedByWatchdog(reads.functionBody("resolveUnpreparedPhotoTypes"), "safeGetType"),
        )
        val picked = reads.functionBody("readPickedPhotoBounded")
        assertTrue("readPickedPhotoBounded must bound safeGetType", allCallsBoundedByWatchdog(picked, "safeGetType"))
        assertTrue("readPickedPhotoBounded must use openBoundedInputStream", "openBoundedInputStream(" in picked)
        val sends = stripKotlinCommentsAndStrings(appModuleSource(EARLY_SENDS_PATH))
        assertFalse("EarlyPhotoSends must not call bare openInputStream", "openInputStream(" in sends)
        assertFalse("EarlyPhotoSends must not call bare safeGetType", "safeGetType(" in sends)
        assertFalse("EarlyPhotoSends must not call bare queryContentSize", "queryContentSize(" in sends)
        assertTrue(
            "HeldBody.writeTo must stream the pick on a watchdog",
            allCallsBoundedByWatchdog(sends.functionBody("writeTo"), "copySource"),
        )
        val launch = stripKotlinCommentsAndStrings(appModuleSource(COLLECTION_LAUNCH_PATH))
        assertTrue(
            "startCollectionSend must plan unprepared photos from bounded types",
            "resolveUnpreparedPhotoTypes(" in launch.functionBody("startCollectionSend"),
        )
        assertFalse(
            "planCollectionOperation must not ask a provider for a type directly",
            "safeGetType(" in launch.functionBody("planCollectionOperation"),
        )
    }

    /** Negative self-test: comment spoofing, onAbandoned smuggling, `::` reference, and indented omission all fail. */
    @Test
    fun watchdogScannersRejectAllBypassPatterns() {
        val bypasses =
            listOf(
                "suspend fun broken() {\n// runBoundedProviderRead { safeGetType(resolver, uri) }\n" +
                    "val mime = safeGetType(resolver, uri)\n}",
                "suspend fun broken() {\nval a = runBoundedProviderRead { safeGetType(resolver, uriA) }\n" +
                    "val b = safeGetType(resolver, uriB)\n}",
                "suspend fun broken() {\nrunBoundedProviderRead(onAbandoned = " +
                    "{ safeGetType(resolver, uri) }) { Unit }\n}",
                "suspend fun broken() {\nval ref = ::runBoundedProviderRead\n" +
                    "if (true) { safeGetType(resolver, uri) }\n}",
                "suspend fun broken() {\nval a = runBoundedProviderRead { safeGetType(resolver, uriA) }\n" +
                    "val b = ::safeGetType\n}",
                "suspend fun broken() {\nval escaped = runBoundedProviderRead { ::safeGetType }\n" +
                    "escaped(resolver, uri)\n}",
            )
        bypasses.forEach { snippet ->
            assertFalse(allCallsBoundedByWatchdog(stripKotlinCommentsAndStrings(snippet), "safeGetType"))
        }
        val indentedClass =
            "internal class Sample {\n" +
                "    suspend fun firstMethod(): Int = 1\n" +
                "    suspend fun secondMethod(): Int = runGuardedDraftRead(100L) { _, _ -> null }\n" +
                "}"
        val firstSlice = declarationSlice(stripKotlinCommentsAndStrings(indentedClass), "firstMethod")
        assertFalse("indented declarationSlice must not bleed into next method", "runGuardedDraftRead(" in firstSlice)
    }

    /** Removing an attachment or changing inputs cancels in-flight preparation synchronously before async cleanup. */
    @Test
    fun removalAndInputChangesCancelInFlightPreparationImmediately() {
        val draft = stripKotlinCommentsAndStrings(appModuleSource(DRAFT_PATH))
        val removePhoto = draft.functionBody("releasePreparedPhoto")
        val photoCancel = removePhoto.indexOf("preparations.cancel(")
        val photoCleanup = removePhoto.indexOf("visualRemovals.remove(")
        assertTrue("releasePreparedPhoto must cancel before async removal", photoCancel in 0 until photoCleanup)

        val removeDoc = draft.functionBody("releasePreparedDocument")
        val docCancel = removeDoc.indexOf("preparations.cancel(")
        val docLaunch = removeDoc.indexOf("appState.launchMutation")
        assertTrue("releasePreparedDocument must cancel before launching cleanup", docCancel in 0 until docLaunch)

        val updateInputs = draft.functionBody("updateInputs")
        val cancelUnretained =
            stripKotlinCommentsAndStrings(appModuleSource(EXECUTION_PATH)).functionBody("cancelUnretainedPreparations")
        assertTrue("updateInputs must cancel all on owner change", "preparations.cancelAll()" in updateInputs)
        assertTrue("updateInputs must cancel removed picks", "cancelUnretainedPreparations(" in updateInputs)
        assertTrue(
            "cancelUnretainedPreparations retains current picks",
            "preparations.cancelExcept(" in cancelUnretained,
        )
    }

    /** Watchdog isolates untrusted aborts, bounds per-authority workers, and tracker isolates lane permits. */
    @Test
    fun watchdogAndTrackerIsolatePoolsAuthoritiesAndLanes() {
        val watchdog = stripKotlinCommentsAndStrings(appModuleSource(WATCHDOG_PATH))
        assertTrue("watchdog bridges via suspendCancellableCoroutine", "suspendCancellableCoroutine" in watchdog)
        assertTrue("watchdog schedules on real-time ScheduledExecutorService", "ScheduledExecutorService" in watchdog)
        assertFalse("watchdog must not use structured withTimeoutOrNull", "withTimeoutOrNull(" in watchdog)
        assertTrue("watchdog invokes onAbandoned for late results", "onAbandoned(" in watchdog)
        assertTrue("watchdog clears worker thread interrupt status", "Thread.interrupted()" in watchdog)
        assertTrue("watchdog isolates providerAbortExecutor", "providerAbortExecutor" in watchdog)
        assertTrue("watchdog isolates localCleanupExecutor", "localCleanupExecutor" in watchdog)
        val budget = stripKotlinCommentsAndStrings(appModuleSource(WORKER_BUDGET_PATH))
        assertTrue("ProviderWorkerBudget uses atomic per-slot WorkerPermit", "class WorkerPermit" in budget)
        assertTrue("ProviderWorkerBudget tracks abandoned workers separately", "state.abandoned" in budget)
        assertTrue("ProviderWorkerBudget queues healthy same-authority waiters", "state.waiters" in budget)
        assertTrue("watchdog distinguishes Saturated from TimedOut", "data object Saturated" in watchdog)
        assertTrue("watchdog enables allowCoreThreadTimeOut", "allowCoreThreadTimeOut(true)" in watchdog)

        val preparation = stripKotlinCommentsAndStrings(appModuleSource(PREPARATION_PATH))
        assertTrue("DraftPreparationTracker separates photoReadPermits", "photoReadPermits" in preparation)
        assertTrue("DraftPreparationTracker separates documentReadPermits", "documentReadPermits" in preparation)
        assertTrue("DraftPreparationTracker bounds uncommitted heap", "PendingCommitByteBudget" in preparation)
        assertTrue("DraftPreparationTracker cleans up when start() is false", "!launched.start()" in preparation)
    }

    /**
     * Composer photo reads hold a byte reservation until commit, and composer opens wait a first-byte limit while a
     * started stream keeps the idle limit.
     */
    @Test
    fun composerPhotoReadsReserveBytesAndOpensWaitForFirstByte() {
        val execution = stripKotlinCommentsAndStrings(appModuleSource(EXECUTION_PATH))
        val stagePhoto = execution.functionBody("stagePhotoSlot")
        assertTrue("stagePhotoSlot reads through the byte-reserving gate", "prep.photoSourceGate" in stagePhoto)
        assertTrue("stagePhotoSlot releases its reservation after the stage", "reservation?.release()" in stagePhoto)
        assertFalse("stagePhotoSlot must not read under permits alone", "readPermits" in stagePhoto)
        val preparation = stripKotlinCommentsAndStrings(appModuleSource(PREPARATION_PATH))
        val gate = preparation.functionBody("photoSourceGate")
        assertTrue("photoSourceGate reads under withBoundedRead", "withBoundedRead" in gate)
        assertTrue("photoSourceGate sizes the reservation to the source", "update(" in gate)

        val watchdog = stripKotlinCommentsAndStrings(appModuleSource(WATCHDOG_PATH))
        assertTrue("every bounded open starts a first-byte wait", "handle.beginOpen()" in watchdog)
        assertTrue("watchdog limits by phase", "idleNanos(handle.isAwaitingFirstByte())" in watchdog)
        val draft = stripKotlinCommentsAndStrings(appModuleSource(DRAFT_PATH))
        val stagerLimit = "providerFirstByteTimeoutMs = providerFirstByteTimeoutMs"
        assertTrue("composer stager gets the first-byte limit", stagerLimit in draft)
        assertTrue("composer reader gets the first-byte limit", "composerAttachmentReader(" in draft)
    }

    private companion object {
        const val DRAFT_PATH = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationMediaDraft.kt"
        const val EXECUTION_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationMediaDraftExecution.kt"
        const val PREPARATION_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationMediaDraftPreparation.kt"
        const val REMOVALS_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationVisualDraftRemovals.kt"
        const val READER_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationAttachmentReader.kt"
        const val STAGER_PATH = "src/main/java/dev/ipf/whitenoise/android/media/editor/PhotoDraftStager.kt"
        const val STAGER_READS_PATH =
            "src/main/java/dev/ipf/whitenoise/android/media/editor/PhotoDraftStagerProviderReads.kt"
        const val EARLY_READINESS_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/EarlyPhotoReadiness.kt"
        const val EARLY_READS_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/EarlyPhotoProviderReads.kt"
        const val EARLY_SENDS_PATH = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/EarlyPhotoSends.kt"
        const val PIPELINE_PATH = "src/main/java/dev/ipf/whitenoise/android/media/MediaPipeline.kt"
        const val OUTGOING_NAMES_PATH = "src/main/java/dev/ipf/whitenoise/android/media/OutgoingMediaNames.kt"
        const val JPEG_PASSTHROUGH_PATH = "src/main/java/dev/ipf/whitenoise/android/media/OutgoingJpegPassthrough.kt"
        const val SENDER_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationMediaSender.kt"
        const val COLLECTION_SENDER_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/AttachmentCollectionSender.kt"
        const val COLLECTION_PROGRESS_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/AttachmentCollectionProgress.kt"
        const val PDF_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/ComposerPdfShelfItem.kt"
        const val PREVIEW_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaPreview.kt"
        const val PREVIEW_METADATA_LOADER_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/PreviewMetadataLoader.kt"
        const val COLLECTION_LAUNCH_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/AttachmentCollectionLaunch.kt"
        const val DRAFT_RESTORE_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/DraftRestoreAttempt.kt"
        const val COLLECTION_RESTORE_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/AttachmentCollectionRestore.kt"
        const val WATCHDOG_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/ProviderReadWatchdog.kt"
        const val WORKER_BUDGET_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/ProviderWorkerBudget.kt"
    }
}

private val LOCK_BLOCK_REGEX =
    Regex(
        """\b(?:(?:preparationMutex|commitMutex)\s*\.\s*(withLock|withOptionalLock|lock)|""" +
            """(withStoredDraftAdmission)\s*\()""",
    )

private val FORBIDDEN_IN_MUTEX_NAMES =
    listOf(
        "readDocumentDraft",
        "readDocumentDraftOutcome",
        "readVisualDraft",
        "readVisualDraftOutcome",
        "safeGetType",
        "openInputStream",
        "openBoundedInputStream",
        "openAssetFileDescriptor",
        "openBoundedAssetFileDescriptor",
        "queryContentSize",
        "queryBoundedContentSize",
        "materializeAll",
        "isReadable",
        "isReadableBounded",
        "stageUri",
        "acquireBoundedUriSource",
        "acquirePermittedUriSource",
        "preparePhoto",
        "preparePhotoSlot",
        "stagePhotoSlot",
        "stageVisualAttachmentSlot",
        "prepareDocumentUri",
        "readPickedDocuments",
        "readPickedImages",
        "runBoundedProviderRead",
        "runGuardedDraftRead",
        "readGuardedDocumentInto",
        "readGuardedVisualOutcome",
        "reconcileDraftSends",
        "canReadCollectionUri",
        "isCollectionUriUnreadableBounded",
        "probeUnrecoverableCollectionItems",
    )

private val FORBIDDEN_IN_MUTEX_PATTERNS =
    FORBIDDEN_IN_MUTEX_NAMES.map { name ->
        name to Regex("""(?:\b${Regex.escape(name)}\s*(?:\(|\{)|::\s*${Regex.escape(name)}\b)""")
    } + ("stager.stage" to Regex("""\bstager\s*(?:\.\s*stage\s*\(|::\s*stage\b)"""))

/** Extracts every guarded lock block (after stripping comments/strings) and reports any forbidden provider I/O. */
private fun providerIoViolationsInsideMutex(rawSource: String): List<String> {
    val source = stripKotlinCommentsAndStrings(rawSource)
    val violations = mutableListOf<String>()
    LOCK_BLOCK_REGEX.findAll(source).forEach { match ->
        val op = match.groupValues[1].ifEmpty { match.groupValues[2] }
        if (op == "lock") {
            violations += "unstructured .lock() at offset ${match.range.first}"
        } else {
            val block =
                source.kotlinBlockFrom(
                    openDelimiter = match.range.last + 1,
                    description = "lock $op block",
                    searchForOpening = true,
                )
            FORBIDDEN_IN_MUTEX_PATTERNS
                .filter { (_, pattern) -> pattern.containsMatchIn(block) }
                .forEach { (name, _) -> violations += "$name inside $op at offset ${match.range.first}" }
        }
    }
    return violations
}

/**
 * Verifies [callName] appears at least once in [strippedBody], never escapes via `::callName` anywhere (even inside
 * a watchdog lambda), and every direct call lies inside the trailing body lambda of `runBoundedProviderRead`.
 */
@Suppress("ReturnCount") // Rejecting escaped callable references and absent calls are distinct fast checks.
private fun allCallsBoundedByWatchdog(
    strippedBody: String,
    callName: String,
): Boolean {
    val escaped = Regex.escape(callName)
    if (Regex("""::\s*$escaped\b""").containsMatchIn(strippedBody)) return false
    val calls = Regex("""\b$escaped\s*\(""").findAll(strippedBody).map { it.range.first }.toList()
    if (calls.isEmpty()) return false
    val boundedRanges =
        Regex("""(?<!::)\brunBoundedProviderRead\b""")
            .findAll(strippedBody)
            .mapNotNull { match -> watchdogBodyRange(strippedBody, match.range.last + 1) }
            .toList()
    return calls.all { offset -> boundedRanges.any { offset in it } }
}

/** Parses optional balanced `(...)` arguments then requires an immediate trailing `{ ... }` body lambda. */
private fun watchdogBodyRange(
    source: String,
    afterName: Int,
): IntRange? {
    var cursor = skipWhitespace(source, afterName)
    if (cursor < source.length && source[cursor] == '(') {
        val args =
            source.kotlinBlockFrom(
                openDelimiter = cursor,
                description = "runBoundedProviderRead args",
                opening = '(',
                closing = ')',
            )
        cursor = skipWhitespace(source, cursor + args.length)
    }
    if (cursor >= source.length || source[cursor] != '{') return null
    val body =
        source.kotlinBlockFrom(
            openDelimiter = cursor,
            description = "runBoundedProviderRead body",
            opening = '{',
            closing = '}',
        )
    return cursor until (cursor + body.length)
}

/** Advances [start] past ASCII whitespace characters in [source]. */
private fun skipWhitespace(
    source: String,
    start: Int,
): Int {
    var cursor = start
    while (cursor < source.length && source[cursor].isWhitespace()) cursor += 1
    return cursor
}

/** Slices a single-expression or block method from its header to the next member at the same or outer indentation. */
private fun declarationSlice(
    strippedSource: String,
    functionName: String,
): String {
    val headerPattern =
        """^[ \t]*(?:(?:private|internal|protected|public|override|suspend|inline)\s+)*""" +
            """fun\s+(?:<[^>]*>\s*)?(?:\w+\.)*${Regex.escape(functionName)}\s*\("""
    val header = Regex(headerPattern, RegexOption.MULTILINE).find(strippedSource) ?: error("Missing $functionName")
    val start = header.range.first
    val indent = strippedSource.substring(start, header.range.last).takeWhile { it == ' ' || it == '\t' }.length
    val lines = strippedSource.substring(start).lines()
    val kept = mutableListOf(lines.first())
    var index = 1
    while (index < lines.size) {
        val line = lines[index]
        val trimmed = line.trimStart()
        val lineIndent = line.length - trimmed.length
        val startsSibling =
            trimmed.isNotEmpty() &&
                lineIndent <= indent &&
                (
                    trimmed.startsWith("}") &&
                        lineIndent < indent ||
                        SIBLING_DECLARATION_PREFIX.containsMatchIn(trimmed)
                )
        if (startsSibling) break
        kept += line
        index += 1
    }
    return kept.joinToString("\n")
}

private val SIBLING_DECLARATION_PREFIX =
    Regex(
        """^(?:@|(?:(?:private|internal|protected|public|override|suspend|inline|data|sealed)\s+)*""" +
            """(?:fun|val|var|class|object|interface|companion)\b)""",
    )

/** Replaces Kotlin line comments, nested block comments, and string/char literals with spaces, preserving newlines. */
@Suppress("CyclomaticComplexMethod", "LongMethod") // Single-pass Kotlin lexical stripper preserving line offsets.
private fun stripKotlinCommentsAndStrings(source: String): String {
    val out = StringBuilder(source.length)
    var index = 0
    var blockDepth = 0
    var inLineComment = false
    var inTriple = false
    var inString = false
    var inChar = false
    while (index < source.length) {
        val current = source[index]
        val next = source.getOrNull(index + 1)
        when {
            inLineComment -> {
                if (current == '\n' || current == '\r') {
                    inLineComment = false
                    out.append(current)
                } else {
                    out.append(' ')
                }
                index += 1
            }
            blockDepth > 0 -> {
                if (current == '/' && next == '*') {
                    blockDepth += 1
                    out.append("  ")
                    index += 2
                } else if (current == '*' && next == '/') {
                    blockDepth -= 1
                    out.append("  ")
                    index += 2
                } else {
                    out.append(if (current == '\n' || current == '\r') current else ' ')
                    index += 1
                }
            }
            inTriple -> {
                if (source.startsWith("\"\"\"", index)) {
                    inTriple = false
                    out.append("   ")
                    index += 3
                } else {
                    out.append(if (current == '\n' || current == '\r') current else ' ')
                    index += 1
                }
            }
            inString -> {
                if (current == '\\' && index + 1 < source.length) {
                    out.append("  ")
                    index += 2
                } else if (current == '"') {
                    inString = false
                    out.append(' ')
                    index += 1
                } else {
                    out.append(if (current == '\n' || current == '\r') current else ' ')
                    index += 1
                }
            }
            inChar -> {
                if (current == '\\' && index + 1 < source.length) {
                    out.append("  ")
                    index += 2
                } else if (current == '\'') {
                    inChar = false
                    out.append(' ')
                    index += 1
                } else {
                    out.append(' ')
                    index += 1
                }
            }
            current == '/' && next == '/' -> {
                inLineComment = true
                out.append("  ")
                index += 2
            }
            current == '/' && next == '*' -> {
                blockDepth = 1
                out.append("  ")
                index += 2
            }
            source.startsWith("\"\"\"", index) -> {
                inTriple = true
                out.append("   ")
                index += 3
            }
            current == '"' -> {
                inString = true
                out.append(' ')
                index += 1
            }
            current == '\'' -> {
                inChar = true
                out.append(' ')
                index += 1
            }
            else -> {
                out.append(current)
                index += 1
            }
        }
    }
    return out.toString()
}
