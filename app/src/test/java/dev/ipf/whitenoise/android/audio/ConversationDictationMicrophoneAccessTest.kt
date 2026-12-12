package dev.ipf.whitenoise.android.audio

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.media.AudioManager
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [PrivacyGatedAppOps::class])
class ConversationDictationMicrophoneAccessTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val platform = AndroidConversationDictationPlatform(context)
    private val appOps = context.getSystemService(AppOpsManager::class.java)
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val shadowAppOps: PrivacyGatedAppOps get() = shadowOf(appOps) as PrivacyGatedAppOps

    @Before
    fun grantRuntimePermission() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @Test
    fun globalMicrophoneToggleRequiresVisibleRecoveryBeforeCapture() {
        setMode(AppOpsManager.MODE_FOREGROUND)
        audioManager.isMicrophoneMute = true

        assertEquals(
            AppOpsManager.MODE_IGNORED,
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName),
        )
        assertEquals(ConversationDictationMicrophoneAccess.MicrophoneMuted, platform.microphoneAccess())
    }

    @Test
    fun whileInUseAndAllowedGrantsRemainUsableWhenUnmuted() {
        listOf(AppOpsManager.MODE_ALLOWED, AppOpsManager.MODE_FOREGROUND).forEach { mode ->
            setMode(mode)
            assertEquals(ConversationDictationMicrophoneAccess.Granted, platform.microphoneAccess())
        }
    }

    @Test
    fun globalMicrophonePrivacyMayReportRawAndEffectiveIgnoredForAGrantedPermission() {
        setMode(AppOpsManager.MODE_IGNORED)
        audioManager.isMicrophoneMute = true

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
        audioManager.isMicrophoneMute = false
        setMode(AppOpsManager.MODE_ERRORED)
        assertEquals(ConversationDictationMicrophoneAccess.AppOpDenied, platform.microphoneAccess())
    }

    @Test
    fun privacyOnlyIgnoredAccessCanRequestNativeReminderWhenAudioManagerReportsUnmuted() {
        audioManager.isMicrophoneMute = false
        setMode(AppOpsManager.MODE_IGNORED)

        assertEquals(ConversationDictationMicrophoneAccess.MicrophoneMuted, platform.microphoneAccess())
        val unregister = platform.requestMicrophoneUnblock {}
        assertNotNull(unregister)
        assertEquals(1, shadowAppOps.notes)
        assertEquals(ConversationDictationMicrophoneAccess.MicrophoneMuted, platform.microphoneAccess())
        unregister?.invoke()
    }

    @Test
    fun policyDeniedAccessDoesNotRegisterNativeMicrophoneRecovery() {
        audioManager.isMicrophoneMute = false
        setMode(AppOpsManager.MODE_ERRORED)

        assertNull(platform.requestMicrophoneUnblock {})
        assertEquals(0, shadowAppOps.notes)
        assertEquals(ConversationDictationMicrophoneAccess.AppOpDenied, platform.microphoneAccess())
    }

    @Test
    fun audioManagerOnlyMuteDoesNotNoteAnAllowedMicrophoneAccess() {
        shadowAppOps.privacyOverlayEnabled = false
        setMode(AppOpsManager.MODE_ALLOWED)
        audioManager.isMicrophoneMute = true

        val unregister = platform.requestMicrophoneUnblock {}
        assertNotNull(unregister)
        assertEquals(0, shadowAppOps.notes)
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

    private fun setMode(mode: Int) {
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName, mode)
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
