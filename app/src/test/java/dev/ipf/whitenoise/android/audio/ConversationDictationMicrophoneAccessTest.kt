package dev.ipf.whitenoise.android.audio

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.media.AudioManager
import android.os.Process
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAppOpsManager
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as RecognitionSession

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [PrivacyGatedAppOps::class])
class ConversationDictationMicrophoneAccessTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val platform = AndroidConversationDictationPlatform(context)
    private val appOps = context.getSystemService(AppOpsManager::class.java)

    @Before
    fun grantRuntimePermission() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @Test
    fun globalMicrophoneToggleRequiresVisibleRecoveryBeforeCapture() {
        setMode(AppOpsManager.MODE_FOREGROUND)
        context.getSystemService(AudioManager::class.java).isMicrophoneMute = true

        // Detect privacy blocking before starting a recorder that would receive only silence.
        assertEquals(
            AppOpsManager.MODE_IGNORED,
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName),
        )
        assertEquals(ConversationDictationMicrophoneAccess.MicrophoneMuted, platform.microphoneAccess())
    }

    @Test
    fun whileInUseAndAllowedGrantsRemainUsableWhenUnmuted() {
        for (mode in listOf(AppOpsManager.MODE_ALLOWED, AppOpsManager.MODE_FOREGROUND)) {
            setMode(mode)
            assertEquals(ConversationDictationMicrophoneAccess.Granted, platform.microphoneAccess())
        }
    }

    @Test
    fun globalMicrophonePrivacyMayReportRawAndEffectiveIgnoredForAGrantedPermission() {
        setMode(AppOpsManager.MODE_IGNORED)
        context.getSystemService(AudioManager::class.java).isMicrophoneMute = true

        // The GrapheneOS Android 17 fixture reports MODE_IGNORED from both queries while global
        // microphone privacy is active, so raw mode cannot distinguish that overlay from app policy.
        assertEquals(
            AppOpsManager.MODE_IGNORED,
            appOps.unsafeCheckOpRawNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName),
        )
        assertEquals(
            AppOpsManager.MODE_IGNORED,
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName),
        )
        assertEquals(ConversationDictationMicrophoneAccess.MicrophoneMuted, platform.microphoneAccess())
    }

    @Test
    fun appOpDenialsRemainActionableWhenUnmuted() {
        context.getSystemService(AudioManager::class.java).isMicrophoneMute = false
        setMode(AppOpsManager.MODE_ERRORED)
        assertEquals(ConversationDictationMicrophoneAccess.AppOpDenied, platform.microphoneAccess())
    }

    @Test
    fun privacyOnlyIgnoredAccessCanRequestNativeReminderWhenAudioManagerReportsUnmuted() {
        // AOSP hides privacy-only mute from AudioManager but restricts the effective app-op.
        context.getSystemService(AudioManager::class.java).isMicrophoneMute = false
        setMode(AppOpsManager.MODE_IGNORED)

        assertEquals(ConversationDictationMicrophoneAccess.MicrophoneMuted, platform.microphoneAccess())
        val unregister = platform.requestMicrophoneUnblock {}
        assertNotNull(unregister)
        assertEquals(1, (shadowOf(appOps) as PrivacyGatedAppOps).notes)
        // Enqueueing the OS reminder is not a grant and must never admit capture.
        assertEquals(ConversationDictationMicrophoneAccess.MicrophoneMuted, platform.microphoneAccess())
        unregister?.invoke()
    }

    @Test
    fun policyDeniedAccessDoesNotRegisterNativeMicrophoneRecovery() {
        context.getSystemService(AudioManager::class.java).isMicrophoneMute = false
        setMode(AppOpsManager.MODE_ERRORED)

        val unregister = platform.requestMicrophoneUnblock {}
        assertNull(unregister)
        assertEquals(0, (shadowOf(appOps) as PrivacyGatedAppOps).notes)
        assertEquals(ConversationDictationMicrophoneAccess.AppOpDenied, platform.microphoneAccess())
    }

    @Test
    fun audioManagerOnlyMuteDoesNotNoteAnAllowedMicrophoneAccess() {
        val shadow = shadowOf(appOps) as PrivacyGatedAppOps
        shadow.privacyOverlayEnabled = false
        setMode(AppOpsManager.MODE_ALLOWED)
        context.getSystemService(AudioManager::class.java).isMicrophoneMute = true

        val unregister = platform.requestMicrophoneUnblock {}

        assertNotNull(unregister)
        assertEquals(0, shadow.notes)
        assertEquals(ConversationDictationMicrophoneAccess.MicrophoneMuted, platform.microphoneAccess())
        unregister?.invoke()
    }

    @Test
    @Config(sdk = [30])
    fun ignoredAccessBeforeSensorPrivacyRemainsAppPolicyDenial() {
        setMode(AppOpsManager.MODE_IGNORED)
        assertEquals(ConversationDictationMicrophoneAccess.AppOpDenied, platform.microphoneAccess())
    }

    @Test
    fun missingRuntimePermissionStillRequestsAndroidPermission() {
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        setMode(AppOpsManager.MODE_FOREGROUND)

        assertEquals(ConversationDictationMicrophoneAccess.RuntimePermissionRequired, platform.microphoneAccess())
    }

    /**
     * A microphone Android blocks by its privacy toggle alone, which the audio manager does not report as muted,
     * gets no start cue, and an open microphone does.
     */
    @Test
    fun privacyBlockedMicrophoneGetsNoStartCue() {
        val audio = context.getSystemService(AudioManager::class.java)
        audio.isMicrophoneMute = false
        audio.setStreamVolume(AudioManager.STREAM_SYSTEM, 5, 0)
        audio.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)

        setMode(AppOpsManager.MODE_IGNORED)
        val blocked = platform.playListeningCue()
        blocked?.invoke()
        setMode(AppOpsManager.MODE_ALLOWED)
        val open = platform.playListeningCue()
        open?.invoke()

        assertNull(blocked)
        assertNotNull(open)
    }

    /**
     * A Dictate tap that waits beside an earlier dictation opens no recorder while Android's privacy toggle blocks
     * the microphone: nothing listens, so nothing is heard or felt. The same tap records when access is allowed.
     */
    @Test
    fun queuedTapOpensARecorderOnlyWhileTheMicrophoneIsAllowed() {
        context.getSystemService(AudioManager::class.java).isMicrophoneMute = false
        setMode(AppOpsManager.MODE_IGNORED)
        val blocked = QueuedTapPlatform(platform)
        val refused = transcribingController(blocked)
        refused.continueDictation()

        setMode(AppOpsManager.MODE_ALLOWED)
        val open = QueuedTapPlatform(platform)
        val accepted = transcribingController(open)
        accepted.continueDictation()

        assertEquals("no recorder is opened on a blocked microphone", 0, blocked.capturesBegun)
        assertEquals(0, blocked.listeningCues)
        assertEquals("nothing listens for the tap's vibration to follow", 0L, refused.microphone.listeningSessionId)
        assertNull("the recording is dropped", refused.followUp.pending)
        assertFalse(refused.microphone.held)
        assertEquals(1, open.capturesBegun)
        assertEquals(1, open.listeningCues)
        assertEquals(accepted.gestureSessionId, accepted.microphone.listeningSessionId)
    }

    private fun setMode(mode: Int) {
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName, mode)
    }

    /** Builds a controller whose first dictation is being transcribed, so a Dictate tap records beside it. */
    private fun transcribingController(platform: ConversationDictationPlatform): ConversationDictationController {
        val target =
            ConversationDictationTarget("account", "group", TextFieldValue(), 0L, ConversationDictationMode.InApp)
        return ConversationDictationController(
            platform = platform,
            readDraft = { _, _ -> ConversationDictationDraftSnapshot(TextFieldValue(), 0L) },
            writeDraft = { _, _, _, _ -> 0L },
            providerDisclosureAccepted = { true },
            markProviderDisclosureAccepted = {},
            scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
        ).apply {
            nextSessionId = 1L
            state = ConversationDictationState.Processing(1L, target)
            finishRequested = true
            foregroundMicrophoneRequired = false
        }
    }

    /** Reads microphone access from the real [access] platform and counts the recorders and cues asked for. */
    private class QueuedTapPlatform(
        private val access: ConversationDictationPlatform,
    ) : ConversationDictationPlatform {
        var capturesBegun = 0
        var listeningCues = 0

        override fun hasRecordAudioPermission() = access.hasRecordAudioPermission()

        override fun microphoneAccess() = access.microphoneAccess()

        override fun recognitionAvailable() = true

        override fun followUpCaptureSupported() = true

        /** Counts the cue request and hands back a stop that does nothing. */
        override fun playListeningCue(): (() -> Unit)? {
            listeningCues += 1
            return {}
        }

        override fun followUpCaptures() =
            object : ConversationDictationFollowUpCaptures {
                override fun beginFollowUp(sessionId: Long) = true.also { capturesBegun += 1 }

                override fun finishFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean = true.also { onClosed() }

                override fun discardFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean = true.also { onClosed() }

                override fun adoptFollowUp(sessionId: Long) = true
            }

        override fun createSession(listener: ConversationDictationRecognitionListener): RecognitionSession =
            object : RecognitionSession {
                override fun start() = Unit

                override fun stop() = Unit

                override fun cancel() = Unit

                override fun destroy() = Unit
            }
    }
}

/** Models the effective privacy denial observed on the physical Android 17 fixture. */
@Implements(AppOpsManager::class)
class PrivacyGatedAppOps : ShadowAppOpsManager() {
    var privacyOverlayEnabled = true
    var notes = 0

    @Implementation
    public override fun noteOpNoThrow(
        op: Int,
        uid: Int,
        packageName: String?,
        attributionTag: String?,
        message: String?,
    ): Int {
        notes++
        return super.noteOpNoThrow(op, uid, packageName, attributionTag, message)
    }

    @Implementation
    @Suppress("OVERRIDE_DEPRECATION")
    public override fun unsafeCheckOpNoThrow(
        op: String,
        uid: Int,
        packageName: String,
    ): Int {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return if (privacyOverlayEnabled && context.getSystemService(AudioManager::class.java).isMicrophoneMute) {
            AppOpsManager.MODE_IGNORED
        } else {
            super.checkOpNoThrow(op, uid, packageName)
        }
    }
}
