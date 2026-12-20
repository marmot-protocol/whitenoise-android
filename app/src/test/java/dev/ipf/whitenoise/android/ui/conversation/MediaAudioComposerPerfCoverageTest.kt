package dev.ipf.whitenoise.android.ui.conversation

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.media.AudioAttributes
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionService
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.audio.AndroidConversationDictationPlatform
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.editor.EditorPixelSize
import dev.ipf.whitenoise.android.media.editor.EditorViewTransform
import dev.ipf.whitenoise.android.media.editor.NormalizedPoint
import dev.ipf.whitenoise.android.media.editor.PhotoEditGeometry
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import dev.ipf.whitenoise.android.media.editor.PhotoStrokeMode
import dev.ipf.whitenoise.android.media.sandbox.AvStreamFrame
import dev.ipf.whitenoise.android.media.sandbox.DecodedImage
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.InspectingMediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaProbe
import dev.ipf.whitenoise.android.media.sandbox.RawAudioTeardown
import dev.ipf.whitenoise.android.media.sandbox.RawAvPlaybackEngine
import dev.ipf.whitenoise.android.media.sandbox.RawAvPlaybackIntent
import dev.ipf.whitenoise.android.media.sandbox.RawAvRenderOwner
import dev.ipf.whitenoise.android.media.sandbox.RawAvRenderSession
import dev.ipf.whitenoise.android.media.sandbox.RawPcmSink
import dev.ipf.whitenoise.android.media.sandbox.awaitPendingPcmTeardown
import dev.ipf.whitenoise.android.media.sandbox.hardwarePcmTeardownTask
import dev.ipf.whitenoise.android.media.sandbox.validatedDecodedSourceInspection
import dev.ipf.whitenoise.android.ui.EmojiEntry
import dev.ipf.whitenoise.android.ui.common.viewerOneToOneScale
import dev.ipf.whitenoise.android.ui.conversation.composer.agentCommandHeaderKey
import dev.ipf.whitenoise.android.ui.conversation.composer.agentCommandRowKey
import dev.ipf.whitenoise.android.ui.conversation.media.IMAGE_VIEWER_MAX_SCALE
import dev.ipf.whitenoise.android.ui.conversation.media.ViewerOriginalSourceState
import dev.ipf.whitenoise.android.ui.conversation.media.ViewerPageLoadOutcome
import dev.ipf.whitenoise.android.ui.conversation.media.editor.drawEditorPreview
import dev.ipf.whitenoise.android.ui.conversation.media.isVerifiedRasterMagicBytes
import dev.ipf.whitenoise.android.ui.conversation.media.loadViewerPageOutcome
import dev.ipf.whitenoise.android.ui.conversation.media.viewerImageDimensions
import dev.ipf.whitenoise.android.ui.emojiBrowseSectionsFromUnicode
import dev.ipf.whitenoise.android.ui.emojiUnicodeSections
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import androidx.compose.ui.graphics.Canvas as ComposeCanvas

/**
 * Guards media, audio, dictation, and composer fast paths (#5696):
 * single-provider dictation checks and off-main discovery, single-IPC voice/PDF/photo opens,
 * off-main AudioTrack and voice-draft teardown, memoized emoji categories, non-teardown suggestion
 * lists, deferred MapView mount, and zero-saveLayer photo editor frames without strokes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MediaAudioComposerPerfCoverageTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    /** Resets the isolated media decoder test transport after each test. */
    @After
    fun resetTestTransport() {
        IsolatedMediaDecoder.installTestTransport(null)
    }

    /** (a) Pinned dictation checks verify only the pinned provider, and reconcile stays out of off-Main discovery. */
    @Test
    fun dictationPinnedCheckAvoidsFullDiscoveryAndAsyncPrepRunsOffMain() {
        val platformSource = source("audio/AndroidConversationDictationPlatform.kt")
        val pinnedBody = platformSource.functionBody("pinnedProviderAvailable")
        assertFalse(
            "pinnedProviderAvailable must not rescan all providers",
            "discoverConversationDictationProviders" in pinnedBody,
        )
        assertTrue(
            "pinnedProviderAvailable must check pinned installation",
            "providerInstallationIsCurrent(pinned)" in pinnedBody,
        )
        assertTrue(
            "pinnedProviderAvailable must check pinned components",
            "isPinnedDictationChoiceRunnable(" in pinnedBody,
        )
        val computeBody = platformSource.functionBody("computePreparedProvider")
        val applyBody = platformSource.functionBody("applyPreparedProvider")
        assertFalse(
            "computePreparedProvider must not mutate preferences off Main",
            "reconcileSavedDictationProvider" in computeBody || "dictationPreferences" in computeBody,
        )
        assertTrue(
            "applyPreparedProvider must reconcile saved preferences on Main",
            "reconcileSavedDictationProvider(dictationPreferences, choices)" in applyBody,
        )

        val routingSource = source("audio/ConversationDictationControllerRouting.kt")
        val prepBody = routingSource.functionBody("prepareAndStartTarget")
        assertTrue(
            "controller start must route through prepareProviderSelectionAsync",
            "prepareProviderSelectionAsync(" in prepBody,
        )
    }

    /** (a) Provider discovery reaches PackageManager only off Main, and the result lands on Main. */
    @Test
    fun dictationProviderDiscoveryRunsOffMainAndCallsBackOnMain() {
        installDictationService(packageName = "org.fast.dictation")
        // Records which threads reach PackageManager, the discovery boundary, before the callback lands.
        val discoveryOnMain = Collections.synchronizedList(mutableListOf<Boolean>())
        val calledBack = AtomicBoolean(false)
        val recordingContext =
            object : ContextWrapper(context) {
                override fun getPackageManager(): PackageManager {
                    if (!calledBack.get()) discoveryOnMain.add(Looper.getMainLooper().isCurrentThread)
                    return super.getPackageManager()
                }
            }
        val platform = AndroidConversationDictationPlatform(recordingContext)
        val result = AtomicReference<Boolean?>()
        val callbackOnMain = AtomicReference<Boolean?>()
        val done = CountDownLatch(1)
        val handle =
            platform.prepareProviderSelectionAsync { ready ->
                calledBack.set(true)
                callbackOnMain.set(Looper.getMainLooper().isCurrentThread)
                result.set(ready)
                done.countDown()
            }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (done.count > 0 && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals(true, result.get())
            assertTrue("discovery must reach PackageManager", discoveryOnMain.isNotEmpty())
            assertFalse("discovery must not run on Main", discoveryOnMain.any { it })
            assertEquals("onPrepared must run on Main", true, callbackOnMain.get())
            assertTrue(platform.pinnedProviderStillAvailable())
            assertTrue(platform.recognitionAvailable())
        } finally {
            handle.cancel()
        }
    }

    /** (b1) Audio-only voice playback skips pre-play probeUri IPC and closes drafts off Main. */
    @Test
    fun voicePlaybackSkipsPrePlayProbeUri() {
        val playerSource = source("audio/RawVoicePlaybackPlayer.kt")
        assertTrue(
            "RawVoicePlaybackPlayer must skip initial probeUri IPC",
            "skipInitialProbe = true" in playerSource,
        )
        assertTrue(
            "RawVoicePlaybackPlayer must close ephemeral draft off Main",
            "RawAudioTeardown.runOffMainIfMain" in playerSource,
        )
        assertTrue(
            "AndroidRawPcmDevice must opt into off-main teardown",
            "override val offMainTeardown: Boolean get() = true" in source("media/sandbox/RawPcmDevice.kt"),
        )

        val probeCalls = AtomicInteger()
        val engine =
            RawAvPlaybackEngine(
                context,
                Uri.parse("file:///voice.m4a"),
                wantVideo = false,
                wantAudio = true,
                externalAudioFocus = true,
                skipInitialProbe = true,
                listener =
                    object : RawAvPlaybackEngine.Listener {
                        /** Ignores state change callbacks in this preparation test. */
                        override fun onChanged() = Unit
                    },
                prepareProbe = {
                    probeCalls.incrementAndGet()
                    MediaProbe(0, 0, 5_000L, null)
                },
            )
        try {
            engine.prepare().get(1, TimeUnit.SECONDS)
            assertEquals("Audio-only voice prepare must not run probeUri", 0, probeCalls.get())
            assertTrue(engine.snapshot().prepared)
        } finally {
            engine.close()
        }
    }

    /** (b2) Hardware AudioTrack teardown bypasses blocked cleanup and fences replacement output after seek. */
    @Test
    fun rawAvRenderSessionDetachesHardwareTeardownAndFencesReplacementOutput() {
        val controlQueue = mutableListOf<Runnable>()
        val cleanupBlocked = CountDownLatch(1)
        val cleanupRelease = CountDownLatch(1)
        val cleanupThread = Executors.newSingleThreadExecutor()
        val replacementOpened = AtomicBoolean(false)
        try {
            cleanupThread.execute {
                cleanupBlocked.countDown()
                cleanupRelease.await(5, TimeUnit.SECONDS)
            }
            assertTrue(cleanupBlocked.await(2, TimeUnit.SECONDS))
            val session =
                RawAvRenderSession(
                    context = context,
                    uri = Uri.parse("file:///voice.m4a"),
                    wantVideo = false,
                    wantAudio = true,
                    owner = ActiveRenderOwner,
                    audioControlExecutor = Executor { controlQueue += it },
                    cleanupExecutor = cleanupThread,
                ) { _, _, _ ->
                    replacementOpened.set(true)
                    RecordingOffMainSink()
                }
            val hardwareSink = RecordingOffMainSink()
            setPrivateField(session, "pcm", hardwareSink)
            assertNull(session.pause())
            assertNull("pcm must be detached immediately under clockLock", getPrivateField(session, "pcm"))
            assertFalse("AudioTrack.pause must not run synchronously on caller thread", hardwareSink.paused.get())
            assertEquals(1, controlQueue.size)
            controlQueue.removeAt(0).run()
            assertTrue("pause must silence AudioTrack even while cleanup is blocked", hardwareSink.paused.get())
            assertTrue("pause must close AudioTrack even while cleanup is blocked", hardwareSink.closed.get())

            val seekSink = RecordingOffMainSink()
            setPrivateField(session, "pcm", seekSink)
            setPrivateField(session, "appliedSeek", 2L)
            assertNull(session.revokeAudioBefore(2L))
            assertEquals(1, controlQueue.size)
            val created = CountDownLatch(1)
            val pumpThread =
                Thread {
                    val frame = AvStreamFrame.Audio(ByteArray(4), 48_000, 1, 0L)
                    session.createPcm(frame, anchorUs = 0L, activation = 1L)
                    created.countDown()
                }
            pumpThread.start()
            Thread.sleep(50)
            assertFalse("replacement output must wait for retiring track to silence", replacementOpened.get())
            controlQueue.removeAt(0).run()
            assertTrue(seekSink.closed.get())
            assertTrue(created.await(2, TimeUnit.SECONDS))
            assertTrue(replacementOpened.get())
        } finally {
            cleanupRelease.countDown()
            cleanupThread.shutdownNow()
        }
    }

    /** (b3) Shared audioControlExecutor fences a new render session behind a prior session's hardware teardown. */
    @Test
    fun rawAudioTeardownFencesSharedExecutorAcrossSessions() {
        val priorStarted = CountDownLatch(1)
        val priorRelease = CountDownLatch(1)
        val priorClosed = AtomicBoolean(false)
        val priorSink =
            object : RecordingOffMainSink() {
                override fun close() {
                    priorStarted.countDown()
                    priorRelease.await(5, TimeUnit.SECONDS)
                    priorClosed.set(true)
                }
            }
        RawAudioTeardown.submitAudioControl(hardwarePcmTeardownTask(priorSink, pauseFirst = false))
        assertTrue(priorStarted.await(2, TimeUnit.SECONDS))
        val nextDone = CountDownLatch(1)
        Thread {
            awaitPendingPcmTeardown(null, RawAudioTeardown.audioControlExecutor)
            nextDone.countDown()
        }.start()
        Thread.sleep(40)
        assertFalse("new session must wait for prior shared hardware teardown", nextDone.count == 0L)
        priorRelease.countDown()
        assertTrue(nextDone.await(2, TimeUnit.SECONDS))
        assertTrue(priorClosed.get())
    }

    /** (c) PDF open requests render = true on initial inspect, seeds page 0 cache, and closes off Main. */
    @Test
    fun pdfOpenRendersFirstPageInInitialInspectAndClosesOffMain() {
        val pdfSource = source("ui/conversation/media/PdfDocumentPages.kt")
        val initialFn =
            pdfSource
                .substringAfter("private suspend fun inspectInitialPdfPage")
                .substringBefore("private val pdfTransportCloseScope")
        assertTrue(
            "initial inspect must pass render = true",
            "transport.pdf(file, domain, 0, PdfPagePolicy.MAX_EDGE, true)" in initialFn,
        )
        assertTrue(
            "initial inspect must promote page 0 to hardware bitmap",
            "DisplayBitmaps::toHardwareForDisplay" in initialFn,
        )
        assertTrue(
            "initial inspect must strip software bitmap from PdfResult metadata",
            "info.copy(bitmap = null)" in initialFn,
        )
        assertTrue(
            "initial inspect must wrap page 0 decode in decodeOwnedMedia for cancellation safety",
            "decodeOwnedMedia(" in initialFn,
        )

        val pagesFn = pdfSource.functionBody("PdfDocumentPages")
        val seedIdx = pagesFn.indexOf("cache.put(0, it)")
        val publishIdx = pagesFn.indexOf("inspection = info")
        assertTrue("page 0 must seed cache before publishing inspection", seedIdx in 0 until publishIdx)
        assertTrue("PDF list must use count-based items overload", "items(count, key = { it })" in pagesFn)
        assertFalse("PDF list must not allocate (0 until count).toList()", "(0 until count).toList()" in pagesFn)
        assertTrue(
            "PDF dispose must close transport off Main",
            "closePdfTransportOffMain(transport, domain)" in pagesFn,
        )
    }

    /** (d1) Large raster photo keeps original dimensions at 1x, 1:1 scale, zoom, and ReuseOriginal in 1 IPC. */
    @Test
    fun rasterPhotoViewerPreservesOriginalDimensionsInSingleDecodeIpcAndAcrossRevisit() {
        val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val expectedInspection = ImageInspection(4000, 3000, "image/jpeg", 1)
        val replyBundle =
            Bundle().apply {
                putInt("sourceWidth", 4000)
                putInt("sourceHeight", 3000)
                putString("mime", "image/jpeg")
                putInt("orientation", 1)
            }
        assertEquals(expectedInspection, validatedDecodedSourceInspection(replyBundle))

        val inspectCalls = AtomicInteger()
        val decodeCalls = AtomicInteger()
        installCountingTransport(inspectCalls, decodeCalls, 2560, 1920, expectedInspection)
        val ready = runBlocking { loadTestViewerOutcome(jpegBytes, "image/jpeg") } as ViewerPageLoadOutcome.Ready
        assertEquals("raster open must skip eager inspectViewerSource", 0, inspectCalls.get())
        assertEquals("raster open must perform one decode IPC", 1, decodeCalls.get())
        assertEquals(expectedInspection, ready.inspection)
        assertNotNull("single-IPC decode must populate ViewerOriginalImage immediately", ready.original)
        assertNull("no deferred inspection needed once decode IPC supplies metadata", ready.deferredRasterSource)

        val originalState = ViewerOriginalSourceState()
        originalState.apply(ready.inspection, ready.original, ready.deferredRasterSource)
        val (widthAt1x, heightAt1x) = viewerImageDimensions(originalState.inspection, ready.presentation)
        assertEquals(4000 to 3000, widthAt1x to heightAt1x)
        val oneToOneOriginal = viewerOneToOneScale(1080f, 1920f, widthAt1x, heightAt1x, IMAGE_VIEWER_MAX_SCALE)
        val oneToOnePreview = viewerOneToOneScale(1080f, 1920f, 2560, 1920, IMAGE_VIEWER_MAX_SCALE)
        assertTrue("1:1 scale must use original dimensions, not preview", oneToOneOriginal > oneToOnePreview)

        // Swipe away releases bytes while keeping inspection; swipe back reuses without IPC.
        originalState.clearSource()
        assertNull(originalState.original)
        val reuse =
            runBlocking { loadTestViewerOutcome(jpegBytes, "image/jpeg", hasExistingPresentation = true) }
                as ViewerPageLoadOutcome.ReuseOriginal
        originalState.applyReuse(reuse.inspection, reuse.original, reuse.deferredRasterSource)
        assertEquals(0, inspectCalls.get())
        assertEquals(1, decodeCalls.get())
        assertEquals(expectedInspection, originalState.inspection)
        assertNotNull("revisit must rebuild ViewerOriginalImage from preserved inspection", originalState.original)
        assertNull(originalState.deferredRaster)
        assertEquals(4000 to 3000, viewerImageDimensions(originalState.inspection, ready.presentation))
    }

    /** (d1b) Verified raster magic detects binary formats; missing decode metadata stays retryable on zoom. */
    @Test
    fun rasterMagicDetectionAndDeferredFallbackStayRetryable() {
        val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        assertTrue(isVerifiedRasterMagicBytes(jpegBytes))
        assertTrue(isVerifiedRasterMagicBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)))
        assertTrue(isVerifiedRasterMagicBytes("GIF89a0000".toByteArray()))
        assertTrue(isVerifiedRasterMagicBytes("RIFF0000WEBP".toByteArray()))
        assertTrue(isVerifiedRasterMagicBytes(byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray()))

        val inspectCalls = AtomicInteger()
        val decodeCalls = AtomicInteger()
        installCountingTransport(inspectCalls, decodeCalls, sourceInspection = null)
        val fallback = runBlocking { loadTestViewerOutcome(jpegBytes, "image/jpeg") } as ViewerPageLoadOutcome.Ready
        assertNull(fallback.inspection)
        assertNotNull(fallback.deferredRasterSource)
        val deferredEffectBody =
            source("ui/conversation/media/MediaViewerPage.kt").functionBody("deferredRasterInspectionEffect")
        assertTrue(
            "deferredRasterInspectionEffect must only apply non-null inspection so transient null stays retryable",
            "if (inspected != null)" in deferredEffectBody,
        )
    }

    /** (d2) Whitespace-padded SVG mislabeled as image/png still runs eager inspectViewerSource. */
    @Test
    fun paddedMislabeledSvgStillRunsEagerInspectViewerSource() {
        val paddedSvg = (" ".repeat(200) + "<svg xmlns='http://www.w3.org/2000/svg'/>").toByteArray()
        assertFalse("padded SVG must not pass raster magic check", isVerifiedRasterMagicBytes(paddedSvg))
        val inspectCalls = AtomicInteger()
        val decodeCalls = AtomicInteger()
        installCountingTransport(inspectCalls, decodeCalls)
        runBlocking { loadTestViewerOutcome(paddedSvg, "image/png") }
        assertEquals("mislabeled padded SVG must run eager inspectViewerSource", 1, inspectCalls.get())
    }

    /** (e1) Emoji sections stay memoized across recents updates and plus menu builds inside popup. */
    @Test
    fun emojiPickerMemoizesUnicodeSectionsAndMenuBuildsInsidePopup() {
        val entries =
            listOf(
                EmojiEntry("😀", "grinning face", 0, listOf("smile")),
                EmojiEntry("🐶", "dog face", 2, listOf("dog")),
                EmojiEntry("🍕", "pizza", 3, listOf("food")),
            )
        val unicodeSections = emojiUnicodeSections(entries)
        val first = emojiBrowseSectionsFromUnicode(unicodeSections, recents = listOf("😀"), custom = emptyList())
        val second = emojiBrowseSectionsFromUnicode(unicodeSections, recents = listOf("🍕", "😀"), custom = emptyList())
        assertEquals(unicodeSections.size + 1, first.size)
        assertEquals(unicodeSections.size + 1, second.size)
        for (i in unicodeSections.indices) {
            assertSame("Unicode section $i must be reused without re-grouping", first[i + 1], second[i + 1])
        }

        val emojiContent = source("ui/conversation/composer/EmojiPickerContent.kt")
        assertTrue(
            "rememberEmojiPickerModel must memoize unicodeSections on entries only",
            "remember(entries) { emojiUnicodeSections(entries) }" in emojiContent,
        )
        assertTrue("EmojiSectionGrid must set header contentType", "contentType = \"header\"" in emojiContent)
        assertTrue(
            "EmojiSectionGrid must set emoji contentType",
            "contentType = { _, _ -> \"emoji\" }" in emojiContent,
        )
        assertTrue("EmojiPickerContent must memoize pick handler", "rememberEmojiPickHandler(" in emojiContent)

        val menuFn =
            source("ui/conversation/composer/ComposerAttachmentMenu.kt")
                .functionBody("ComposerAttachmentMenu")
        val popupStart = menuFn.indexOf("KeyboardSafePopup(")
        val itemsBuild = menuFn.indexOf("composerAttachmentMenuItems(")
        val toolbarCapture = menuFn.indexOf("LocalTextToolbar.current")
        assertTrue(
            "composerAttachmentMenuItems must build inside KeyboardSafePopup",
            itemsBuild > popupStart && popupStart >= 0,
        )
        assertTrue(
            "LocalTextToolbar.current must be captured outside KeyboardSafePopup",
            toolbarCapture in 0 until popupStart,
        )
    }

    /** (e2) Suggestions keep unique keys and list state; voice recording/draft teardown stays off Main. */
    @Test
    fun suggestionsAndVoiceRecordingKeepMainThreadFree() {
        val duplicateKeys =
            listOf(
                agentCommandHeaderKey(0, "dup"),
                agentCommandHeaderKey(1, "dup"),
                agentCommandRowKey(0, "dup", 0, "help"),
                agentCommandRowKey(0, "dup", 1, "help"),
                agentCommandRowKey(1, "dup", 0, "help"),
            )
        assertEquals(
            "duplicate agent/command inputs must yield unique lazy keys",
            duplicateKeys.size,
            duplicateKeys.toSet().size,
        )

        val cmdFn =
            source("ui/conversation/composer/AgentCommandSuggestions.kt")
                .functionBody("AgentCommandSuggestions")
        assertTrue("AgentCommandSuggestions must use WhiteNoiseLazyColumn", "WhiteNoiseLazyColumn(" in cmdFn)
        assertFalse("AgentCommandSuggestions must not tear down list via key()", "key(" in cmdFn)
        assertTrue(
            "AgentCommandSuggestions must scroll via LaunchedEffect",
            "LaunchedEffect(resultIds) { listState.scrollToItem(0) }" in cmdFn,
        )

        val mentionFn = source("ui/conversation/composer/MentionPicker.kt").functionBody("MentionPicker")
        assertFalse("MentionPicker must not tear down list via key()", "key(" in mentionFn)
        assertTrue(
            "MentionPicker must scroll via LaunchedEffect",
            "LaunchedEffect(resultIds) { listState.scrollToItem(0) }" in mentionFn,
        )

        val voiceRec = source("audio/VoiceRecordingController.kt")
        val pauseResumeFn = voiceRec.functionBody("scheduleRecorderPauseState")
        assertTrue(
            "scheduleRecorderPauseState must dispatch pause/resume onto recorderDispatcher",
            "withContext(recorderDispatcher)" in pauseResumeFn && "appliedRecorderPaused" in pauseResumeFn,
        )

        val voiceOwner = source("audio/VoiceNoteSessionOwner.kt")
        assertTrue(
            "consume must offload finishConsumption onto io",
            "scope.launch(io) { store.finishConsumption(key) }" in voiceOwner.functionBody("consume"),
        )
        assertTrue(
            "consumeForQueue must offload finishConsumption onto io",
            "scope.launch(io) { store.finishConsumption(key) }" in voiceOwner.functionBody("consumeForQueue"),
        )
    }

    /** (e3) Camera I/O, reaction name measurements, and location map mount stay off Main. */
    @Test
    fun cameraReactionsAndLocationPickerKeepMainThreadFree() {
        val camera = source("ui/conversation/media/ConversationCameraController.kt")
        assertTrue(
            "camera quality prefs must read on ioExecutor",
            "resolveCameraMediaQuality(context)" in camera.functionBody("bind"),
        )
        assertTrue(
            "takePhoto must open output stream on ioExecutor",
            "ioExecutor.execute" in camera.functionBody("takePhoto"),
        )
        assertTrue(
            "startRecording must open FD on ioExecutor",
            "ioExecutor.execute" in camera.functionBody("startRecording"),
        )

        val reactions =
            source("ui/conversation/reactions/ReactionDetailsPopupPositionProvider.kt")
                .functionBody("rememberReactionDetailsMeasuredContentWidth")
        assertTrue("resolvedNames must be memoized with derivedStateOf", "derivedStateOf" in reactions)
        assertTrue(
            "text measurement must early-exit at maxUsefulPx",
            "if (widestNamePx >= maxUsefulPx) break" in reactions,
        )

        val pickerMap =
            source("ui/conversation/share/PickerMap.kt")
                .functionBody("rememberDeferredPickerMapView")
        assertTrue("PickerMap must defer MapView instantiation past first frame", "withFrameNanos" in pickerMap)
        assertTrue(
            "PickerMap must destroy an unmounted MapView on early disposal",
            "unmounted.onDestroy()" in pickerMap,
        )
        val locationPicker = source("ui/conversation/share/LocationPickerScreen.kt")
        assertTrue(
            "LocationPickerScreen must call onPick immediately alongside dismiss",
            "onPick(picked)" in locationPicker && "dismiss()" in locationPicker,
        )
        assertFalse(
            "LocationPickerScreen must not delay onPick behind close animation",
            "close { onPick(picked) }" in locationPicker,
        )
    }

    /** (f) PhotoEditorCanvasDrawing skips saveLayer when committed and transient stroke lists are empty. */
    @Test
    fun photoEditorCanvasDrawingSkipsSaveLayerWhenNoStrokesPresent() {
        val drawingSource = source("ui/conversation/media/editor/PhotoEditorCanvasDrawing.kt")
        val previewFn = drawingSource.functionBody("drawEditorPreview")
        assertTrue(
            "drawEditorPreview must guard strokes layer",
            "if (committedRecipe.strokes.isNotEmpty() || transientStroke.isNotEmpty())" in previewFn,
        )

        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val geometry =
            PhotoEditGeometry.create(
                encodedSize = EditorPixelSize(100, 100),
                exifOrientation = PhotoEditGeometry.EXIF_NORMAL,
                recipe = PhotoEditRecipe(),
                maxEdgePx = 100,
                maxPixels = 10_000L,
            )
        val transform = EditorViewTransform.fit(geometry.outputSize, 100f, 100f)
        val target = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val countingCanvas = SaveLayerCountingCanvas(target)
        val drawScope = CanvasDrawScope()

        drawScope.draw(Density(1f), LayoutDirection.Ltr, ComposeCanvas(countingCanvas), Size(100f, 100f)) {
            drawEditorPreview(
                previewBitmap = bitmap,
                geometry = geometry,
                viewTransform = transform,
                committedRecipe = PhotoEditRecipe(),
                transientCrop = null,
                transientStroke = emptyList(),
                transientMode = PhotoStrokeMode.Draw,
                transientColor = 0xFFFF0000.toInt(),
                transientWidth = 0.02f,
                cropMode = false,
            )
        }
        assertEquals("Empty strokes must not allocate an offscreen saveLayer", 0, countingCanvas.saveLayerCount)

        drawScope.draw(Density(1f), LayoutDirection.Ltr, ComposeCanvas(countingCanvas), Size(100f, 100f)) {
            drawEditorPreview(
                previewBitmap = bitmap,
                geometry = geometry,
                viewTransform = transform,
                committedRecipe = PhotoEditRecipe(),
                transientCrop = null,
                transientStroke = listOf(NormalizedPoint(0.2f, 0.2f), NormalizedPoint(0.5f, 0.5f)),
                transientMode = PhotoStrokeMode.Draw,
                transientColor = 0xFFFF0000.toInt(),
                transientWidth = 0.02f,
                cropMode = false,
            )
        }
        assertEquals("Non-empty strokes must use saveLayer for eraser isolation", 1, countingCanvas.saveLayerCount)
    }

    /** Installs a counting test media transport for decode/inspect IPC assertions. */
    private fun installCountingTransport(
        inspectCalls: AtomicInteger,
        decodeCalls: AtomicInteger,
        previewWidth: Int = 8,
        previewHeight: Int = 8,
        sourceInspection: ImageInspection? = ImageInspection(previewWidth, previewHeight, "image/jpeg", 1),
    ) {
        IsolatedMediaDecoder.installTestTransport(
            object : InspectingMediaDecodeTransport {
                /** Counts raster decode IPC calls and returns a stub bitmap. */
                override fun decode(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                    operation: Int,
                ): Bitmap {
                    decodeCalls.incrementAndGet()
                    return Bitmap.createBitmap(previewWidth, previewHeight, Bitmap.Config.ARGB_8888)
                }

                /** Counts decode IPC calls and pairs preview pixels with optional source inspection metadata. */
                override fun decodeWithInspection(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                ): DecodedImage {
                    decodeCalls.incrementAndGet()
                    val bitmap = Bitmap.createBitmap(previewWidth, previewHeight, Bitmap.Config.ARGB_8888)
                    return DecodedImage(bitmap, sourceInspection)
                }

                /** Counts metadata inspect IPC calls and returns a stub inspection. */
                override fun inspect(bytes: ByteArray): ImageInspection {
                    inspectCalls.incrementAndGet()
                    return sourceInspection ?: ImageInspection(previewWidth, previewHeight, "image/jpeg", 1)
                }
            },
        )
    }

    /** Loads a single viewer page outcome with stub attachment metadata for [mediaType]. */
    private suspend fun loadTestViewerOutcome(
        bytes: ByteArray,
        mediaType: String,
        hasExistingPresentation: Boolean = false,
    ): ViewerPageLoadOutcome {
        val ref =
            MediaAttachmentReferenceFfi(
                locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = "https://example.invalid/photo")),
                ciphertextSha256 = "00".repeat(32),
                plaintextSha256 = "22".repeat(32),
                nonceHex = "11".repeat(24),
                fileName = "photo",
                mediaType = mediaType,
                version = EncryptedMediaVersionFfi.V1,
                sourceEpoch = 1uL,
                dim = "8x8",
                thumbhash = null,
            )
        return loadViewerPageOutcome(
            data = bytes,
            reference = ref,
            domain = MediaTrustDomain.Unique,
            hasExistingPresentation = hasExistingPresentation,
            promoteAnimation = false,
            replaceTerminatedAnimation = false,
            animateCurrent = true,
            explicitGifPlayRequested = false,
        )
    }

    /** Reads an app-module Kotlin source file relative to `dev/ipf/whitenoise/android`. */
    private fun source(path: String): String = appModuleSource("src/main/java/dev/ipf/whitenoise/android/$path")

    /** Installs a runnable mock recognition service package in Robolectric's PackageManager. */
    @Suppress("DEPRECATION")
    private fun installDictationService(packageName: String) {
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                this.packageName = packageName
                versionCode = 1
                applicationInfo =
                    ApplicationInfo().apply {
                        this.packageName = packageName
                        enabled = true
                    }
                signingInfo =
                    SigningInfo().also {
                        shadowOf(it).setSignatures(arrayOf(Signature(byteArrayOf(4, 5, 6))))
                    }
            },
        )
        val service =
            ServiceInfo().apply {
                this.packageName = packageName
                name = "$packageName.Recognition"
                enabled = true
                exported = true
                permission = "android.permission.BIND_RECOGNITION_SERVICE"
                applicationInfo =
                    ApplicationInfo().apply {
                        this.packageName = packageName
                        enabled = true
                    }
            }
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(RecognitionService.SERVICE_INTERFACE),
            ResolveInfo().apply { serviceInfo = service },
        )
    }

    /** Reads a private field reflectively for white-box teardown verification. */
    private fun getPrivateField(
        target: Any,
        name: String,
    ): Any? =
        target.javaClass.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(target)
        }

    /** Sets a private field reflectively to inject a fake hardware sink in teardown tests. */
    private fun setPrivateField(
        target: Any,
        name: String,
        value: Any?,
    ) {
        target.javaClass.getDeclaredField(name).let {
            it.isAccessible = true
            it.set(target, value)
        }
    }
}

private class SaveLayerCountingCanvas(
    bitmap: Bitmap,
) : Canvas(bitmap) {
    var saveLayerCount = 0

    /** Counts offscreen layer allocations triggered during photo editor canvas draws. */
    override fun saveLayer(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        paint: Paint?,
    ): Int {
        saveLayerCount++
        return super.saveLayer(left, top, right, bottom, paint)
    }
}

private open class RecordingOffMainSink : RawPcmSink {
    override val sampleRate: Int = 48_000
    override val channels: Int = 1
    override val offMainTeardown: Boolean = true
    val paused = AtomicBoolean(false)
    val closed = AtomicBoolean(false)

    /** Discards PCM bytes written during teardown tests. */
    override fun write(
        bytes: ByteArray,
        offset: Int,
    ): Int = 0

    /** No-op start hook for teardown tests. */
    override fun play() = Unit

    /** Records whether [pause] was invoked by off-main teardown. */
    override fun pause() {
        paused.set(true)
    }

    /** No-op playback speed hook for teardown tests. */
    override fun speed(value: Float) = Unit

    /** No-op playback volume hook for teardown tests. */
    override fun volume(value: Float) = Unit

    /** Reports drained state for teardown tests. */
    override fun drained(): Boolean = true

    /** Reports zero written position for teardown tests. */
    override fun writtenPositionUs(): Long = 0L

    /** Reports zero playback position for teardown tests. */
    override fun positionUs(): Long = 0L

    /** Records whether [close] was invoked by off-main teardown. */
    override fun close() {
        closed.set(true)
    }
}

private object ActiveRenderOwner : RawAvRenderOwner {
    /** Returns a live playing intent for seek-fencing verification. */
    override fun intent(): RawAvPlaybackIntent =
        RawAvPlaybackIntent(
            alive = true,
            playing = true,
            activation = 1L,
            seek = 2L,
            positionUs = 0L,
            speed = 1f,
            gain = 1f,
            attributes = AudioAttributes.Builder().build(),
        )

    /** Unused preparation barrier stub. */
    override fun awaitPrepared() = Unit

    /** Unused stream open callback stub. */
    override fun opened(
        info: dev.ipf.whitenoise.android.media.sandbox.AvStreamInfo,
        activation: Long,
    ) = Unit

    /** Unused seek callback stub. */
    override fun seeked(
        activation: Long,
        seek: Long,
    ) = Unit

    /** Unused video frame callback stub. */
    override fun frame(
        bitmap: Bitmap,
        rotation: Int,
        activation: Long,
        seek: Long,
    ): Boolean = false

    /** Unused end-of-stream callback stub. */
    override fun ended(
        activation: Long,
        seek: Long,
        endUs: Long,
    ) = Unit

    /** Unused failure callback stub. */
    override fun failed(
        activation: Long,
        seek: Long?,
        failure: IOException,
    ) = Unit
}
