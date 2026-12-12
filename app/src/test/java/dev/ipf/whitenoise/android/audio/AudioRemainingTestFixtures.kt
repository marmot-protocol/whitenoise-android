@file:Suppress("MatchingDeclarationName") // Shared audio test fixtures around one capture stub.

package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.speech.RecognitionService
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch

/** Default stub for caller-audio capture tests; subclasses override only the hooks under test. */
internal open class StubAudioCaptureDevice(
    override val initialized: Boolean = true,
    override val recording: Boolean = true,
) : ConversationDictationAudioCaptureDevice {
    override fun start() = Unit

    override fun read(
        target: ShortArray,
        waitForSamples: Boolean,
    ): Int = 0

    override fun stop() = Unit

    override fun release() = Unit
}

internal fun scriptedCaptureDevice(
    initialized: Boolean = true,
    recording: Boolean = true,
    onStart: () -> Unit = {},
    onStop: () -> Unit = {},
    onRelease: () -> Unit = {},
    onRead: (target: ShortArray, waitForSamples: Boolean) -> Int = { _, _ -> 0 },
): ConversationDictationAudioCaptureDevice =
    object : StubAudioCaptureDevice(initialized = initialized, recording = recording) {
        override fun start() = onStart()

        override fun stop() = onStop()

        override fun release() = onRelease()

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int = onRead(target, waitForSamples)
    }

internal val TEST_CALLER_AUDIO_PCM = byteArrayOf(1, 2, 3, 4)

internal fun testPcmBuffer(
    sessionId: Long = 4L,
    pcm: ByteArray = TEST_CALLER_AUDIO_PCM,
): ConversationDictationAudioChunkBuffer =
    ConversationDictationAudioChunkBuffer(sessionId = sessionId, chunkBytes = pcm.size, maxBufferedBytes = 8).also {
        it.appendSpeech(pcm)
    }

internal fun ConversationDictationAudioChunkBuffer.appendSpeech(
    bytes: ByteArray,
    hasSpeech: Boolean = true,
) {
    assertTrue(append(bytes, bytes.size, hasSpeech = hasSpeech))
}

internal fun ConversationDictationAudioChunkBuffer.appendAndSeal(bytes: ByteArray) {
    appendSpeech(bytes)
    assertTrue(sealCurrentIfAtLeast(bytes.size))
}

internal fun sealedDictationCapture(
    buffer: ConversationDictationAudioChunkBuffer,
    writer: ConversationDictationAudioPipeWriter,
    elapsedRealtime: () -> Long = { 0L },
    startMessage: String = "sealed feed must not reopen the microphone",
): ConversationDictationCallerAudio =
    ConversationDictationCallerAudio(
        scriptedCaptureDevice(
            recording = false,
            onStart = { throw AssertionError(startMessage) },
            onRead = { _, _ -> throw AssertionError("capture sealed") },
        ),
        buffer,
        writer,
        elapsedRealtime = elapsedRealtime,
    ).also { it.finish {} }

internal fun ConversationDictationCallerAudioStream.closeQuietly() {
    cancel()
    closeProviderEnd()
}

internal fun ConversationDictationCallerAudioStream.closeAndDiscard(capture: ConversationDictationCallerAudio) {
    closeQuietly()
    capture.discard {}
}

internal fun ConversationDictationCallerAudio.openStartedStream(
    onFailure: (ConversationDictationCallerAudioFailure) -> Unit = {},
    contextEdges: ConversationDictationContextEdges? = null,
    continuousStreaming: Boolean = false,
    waitForProvider: Boolean = false,
): Pair<ConversationDictationCallerAudioStream, CountDownLatch> {
    val closed = CountDownLatch(1)
    val stream = checkNotNull(openProviderStream(onFailure, contextEdges, continuousStreaming))
    stream.onFeedClosed(closed::countDown)
    assertTrue(stream.start(waitForProvider))
    return stream to closed
}

internal fun testRecognitionListener(
    onResult: (String?) -> Unit = {},
    onError: (ConversationDictationFailure) -> Unit = {},
): ConversationDictationRecognitionListener =
    object : ConversationDictationRecognitionListener {
        override fun onReady() = Unit

        override fun onEndOfSpeech() = Unit

        override fun onResult(transcript: String?) = onResult(transcript)

        override fun onError(error: ConversationDictationFailure) = onError(error)
    }

@Suppress("LongParameterList")
internal fun Context.installTestRecognitionService(
    name: String = "Recognition",
    packageName: String = "org.offline",
    enabled: Boolean = true,
    exported: Boolean = true,
    appEnabled: Boolean = true,
    bindingPermission: String? = "android.permission.BIND_RECOGNITION_SERVICE",
    signature: Signature? = Signature(byteArrayOf(1, 2, 3)),
    installPackage: Boolean = true,
    systemApp: Boolean = false,
): ServiceInfo {
    if (installPackage) {
        shadowOf(packageManager).installPackage(
            PackageInfo().apply {
                this.packageName = packageName
                longVersionCode = 7L
                applicationInfo =
                    ApplicationInfo().apply {
                        this.packageName = packageName
                        this.enabled = appEnabled
                        if (systemApp) flags = flags or ApplicationInfo.FLAG_SYSTEM
                    }
                if (signature != null) {
                    signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
                }
            },
        )
    }
    val service =
        ServiceInfo().apply {
            this.packageName = packageName
            this.name = ComponentName(packageName, "$packageName.$name").className
            this.enabled = enabled
            this.exported = exported
            permission = bindingPermission
            applicationInfo =
                ApplicationInfo().apply {
                    this.enabled = appEnabled
                    this.packageName = packageName
                }
        }
    shadowOf(packageManager).addResolveInfoForIntent(
        Intent(RecognitionService.SERVICE_INTERFACE),
        ResolveInfo().apply { serviceInfo = service },
    )
    return service
}

internal fun Context.reinstallSignedPackage(
    packageName: String,
    versionCode: Long,
    vararg signatures: Signature,
) {
    val info =
        packageManager.getPackageInfo(packageName, 0).apply {
            longVersionCode = versionCode
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(signatures.toList().toTypedArray()) }
        }
    shadowOf(packageManager).installPackage(info)
}
