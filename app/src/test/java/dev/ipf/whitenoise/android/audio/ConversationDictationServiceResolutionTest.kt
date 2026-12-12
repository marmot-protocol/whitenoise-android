package dev.ipf.whitenoise.android.audio

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.ConversationDictationPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationServiceResolutionTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val platform = AndroidConversationDictationPlatform(context)
    private val ServiceInfo.componentName: ComponentName get() = ComponentName(packageName, name)

    @Test
    fun emptySystemSelectionUsesTheOneEligibleInstalledService() {
        context.installTestRecognitionService()
        assertTrue(platform.recognitionConfigured())
        assertTrue(platform.recognitionAvailable())
    }

    @Test
    fun android17RecognitionServicePermissionKeepsInAppProviderDiscoverable() {
        val service =
            context.installTestRecognitionService(bindingPermission = "android.permission.BIND_RECOGNITION_SERVICE")
        Settings.Secure.putString(context.contentResolver, VOICE_RECOGNITION_SERVICE_SETTING, null)

        assertTrue(platform.prepareProviderSelection())
        assertTrue(platform.recognitionAvailable())
        assertEquals(service.packageName, platform.speechProviderPackage())
    }

    @Test
    fun inventedSpeechBindingPermissionDoesNotOfferAService() {
        context.installTestRecognitionService(bindingPermission = "android.permission.BIND_SPEECH_RECOGNITION_SERVICE")
        assertTrue(discoverConversationDictationProviders(context).isEmpty())
        assertFalse(platform.prepareProviderSelection())
    }

    @Test
    fun unrelatedBindingPermissionDoesNotOfferAService() {
        context.installTestRecognitionService(bindingPermission = "android.permission.BIND_INPUT_METHOD")
        assertTrue(discoverConversationDictationProviders(context).isEmpty())
        assertFalse(platform.prepareProviderSelection())
    }

    @Test
    fun disabledAndPrivateServicesAreNotUsableProviders() {
        context.installTestRecognitionService(name = "Disabled", enabled = false)
        context.installTestRecognitionService(name = "Private", exported = false)
        context.installTestRecognitionService(name = "DisabledApp", appEnabled = false)
        assertFalse(platform.recognitionConfigured())
        assertFalse(platform.recognitionAvailable())
    }

    @Test
    fun staleAndroidSettingFallsThroughToTheSoleInstalledProvider() {
        context.installTestRecognitionService()
        Settings.Secure.putString(
            context.contentResolver,
            VOICE_RECOGNITION_SERVICE_SETTING,
            "org.missing/.Recognition",
        )
        assertTrue(platform.recognitionConfigured())
    }

    @Test
    fun serviceSelectionIsPinnedUntilTheNextSessionPreflight() {
        val component = context.installTestRecognitionService()
        assertTrue(platform.recognitionConfigured())
        component.enabled = false
        context.installTestRecognitionService(name = "Replacement")
        assertFalse(platform.recognitionAvailable())
        assertTrue(platform.recognitionConfigured())
        assertTrue(platform.recognitionAvailable())
    }

    @Test
    fun explicitOverrideChoosesOneOfMultipleInstalledServices() {
        context.installTestRecognitionService(packageName = "org.first")
        val selected = context.installTestRecognitionService(packageName = "org.second")
        ConversationDictationPreferences(context).setRecognitionServiceOverride(selected.componentName)

        assertTrue(platform.recognitionConfigured())
        assertEquals("org.second", platform.speechProviderPackage())
    }

    @Test
    fun removedExplicitOverrideClearsThePreferenceWithoutChoosingAnotherProvider() {
        val selected = context.installTestRecognitionService(packageName = "org.first")
        context.installTestRecognitionService(packageName = "org.second")
        val preferences = ConversationDictationPreferences(context)
        preferences.setRecognitionServiceOverride(selected.componentName)
        selected.enabled = false

        assertFalse(platform.recognitionConfigured())
        assertNull(preferences.current().recognitionServiceOverride)
    }

    @Test
    fun preferenceChangesDoNotReplaceTheProviderPinnedForTheCurrentSession() {
        val first = context.installTestRecognitionService(packageName = "org.first")
        val second = context.installTestRecognitionService(packageName = "org.second")
        val preferences = ConversationDictationPreferences(context)
        preferences.setRecognitionServiceOverride(first.componentName)
        assertTrue(platform.recognitionConfigured())

        preferences.setRecognitionServiceOverride(second.componentName)
        first.enabled = false

        assertFalse(platform.recognitionAvailable())
        assertEquals("org.first", platform.speechProviderPackage())
    }

    @Test
    fun savedWhiteNoiseSelectionTakesPriorityOverAndroidSelection() {
        val first = context.installTestRecognitionService(packageName = "org.first")
        val second = context.installTestRecognitionService(packageName = "org.second")
        ConversationDictationPreferences(context).setRecognitionServiceOverride(second.componentName)
        Settings.Secure.putString(
            context.contentResolver,
            VOICE_RECOGNITION_SERVICE_SETTING,
            first.componentName.flattenToString(),
        )
        assertTrue(platform.recognitionConfigured())
        assertEquals("org.second", platform.speechProviderPackage())
    }

    @Test
    fun installedVersionChangeInvalidatesPinnedIdentityButKeepsTheSavedChoice() {
        val first = context.installTestRecognitionService(packageName = "org.first")
        context.installTestRecognitionService(packageName = "org.second")
        val preferences = ConversationDictationPreferences(context)
        preferences.setRecognitionServiceOverride(first.componentName)
        assertTrue(platform.recognitionConfigured())
        val updated = context.packageManager.getPackageInfo("org.first", 0).apply { longVersionCode = 8 }
        shadowOf(context.packageManager).installPackage(updated)
        assertFalse(platform.recognitionAvailable())
        assertTrue(platform.recognitionConfigured())
        assertEquals("org.first", platform.speechProviderPackage())
        assertEquals(8L, preferences.current().providerSelection?.versionCode)
    }

    @Test
    fun componentDisableOverrideInvalidatesSavedSelection() {
        val first = context.installTestRecognitionService()
        ConversationDictationPreferences(context).setRecognitionServiceOverride(first.componentName)
        context.packageManager.setComponentEnabledSetting(
            first.componentName,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
        assertFalse(platform.prepareProviderSelection())
        assertNull(ConversationDictationPreferences(context).current().providerSelection)
    }

    @Test
    fun packageDisableAndUninstallInvalidatePinnedIdentity() {
        val first = context.installTestRecognitionService()
        assertTrue(platform.prepareProviderSelection())
        context.packageManager.setApplicationEnabledSetting(
            first.packageName,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
        assertFalse(platform.recognitionAvailable())
        context.packageManager.setApplicationEnabledSetting(
            first.packageName,
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.DONT_KILL_APP,
        )
        assertTrue(platform.prepareProviderSelection())
        shadowOf(context.packageManager).removePackage(first.packageName)
        assertFalse(platform.recognitionAvailable())
    }

    @Test
    fun testOnlyAndServicesWithoutBindingPermissionAreNotOffered() {
        context.installTestRecognitionService(name = "TestOnly").applicationInfo.flags = ApplicationInfo.FLAG_TEST_ONLY
        context.installTestRecognitionService(name = "NoBindingPermission").permission = null
        assertFalse(platform.prepareProviderSelection())
    }

    @Test
    fun activityOnlySelectionRoutesExplicitlyAndCannotSwitchWhenItDisappears() {
        context.installTestRecognitionService(packageName = "org.window", enabled = false)
        val activity =
            ActivityInfo().apply {
                packageName = "org.window"
                name = "org.window.Window"
                enabled = true
                exported = true
                applicationInfo = context.packageManager.getApplicationInfo(packageName, 0)
            }
        shadowOf(context.packageManager).addResolveInfoForIntent(
            conversationDictationRecognitionActivityIntent(),
            ResolveInfo().apply { activityInfo = activity },
        )
        assertTrue(platform.prepareProviderSelection())
        assertFalse(platform.recognitionAvailable())
        assertEquals(ConversationDictationCallerAudioRequirement.Unsupported, platform.callerAudioRequirement())
        assertEquals(ComponentName("org.window", "org.window.Window"), platform.providerActivityIntent().component)
        activity.enabled = false
        context.installTestRecognitionService(packageName = "org.replacement")
        assertFalse(platform.recognitionActivityAvailable())
        assertEquals("org.window", platform.speechProviderPackage())
    }

    /** An unverified package occupying `app.offlinespeechtotext` is excluded from discovery choices. */
    @Test
    fun unverifiedOfflineSpeechToTextPackageIsExcludedFromDiscovery() {
        context.installTestRecognitionService(
            packageName = OFFLINE_SPEECH_TO_TEXT_PACKAGE,
            name = "dev.notune.transcribe.VoiceRecognitionService",
            signature = Signature(byteArrayOf(9, 9, 9)),
        )
        context.installTestRecognitionService(packageName = "org.thirdparty", signature = sig(2))

        val discovered = discoverConversationDictationProviders(context)
        assertEquals(listOf("org.thirdparty"), discovered.map { it.packageName })
        assertTrue(discovered.none { it.packageName == OFFLINE_SPEECH_TO_TEXT_PACKAGE })
        assertTrue(platform.prepareProviderSelection())
        assertEquals("org.thirdparty", platform.speechProviderPackage())
    }

    /** A third-party speech provider signed by multiple keys has no single digest and is excluded from discovery. */
    @Test
    fun multiSignerThirdPartyProviderIsExcludedFromDiscovery() {
        context.installTestRecognitionService(packageName = "org.multisigner")
        context.reinstallSignedPackage("org.multisigner", 7L, sig(1), sig(2))
        context.installTestRecognitionService(packageName = "org.single", signature = sig(3))

        assertNull(context.packageManager.speechProviderInstallation("org.multisigner")?.signer)
        val discovered = discoverConversationDictationProviders(context)
        assertEquals(listOf("org.single"), discovered.map { it.packageName })
        assertTrue(discovered.none { it.packageName == "org.multisigner" })
        assertTrue(platform.prepareProviderSelection())
        assertEquals("org.single", platform.speechProviderPackage())
    }

    /** Replacing a saved dictation provider with a differently signed package fails closed and clears it. */
    @Test
    fun resignedSavedProviderFailsClosedAndClearsSavedPreference() {
        val first = context.installTestRecognitionService(packageName = "org.first", signature = sig(1))
        context.installTestRecognitionService(packageName = "org.second", signature = sig(2))
        val preferences = ConversationDictationPreferences(context)
        preferences.setRecognitionServiceOverride(first.componentName)
        assertTrue(platform.prepareProviderSelection())
        assertEquals("org.first", platform.speechProviderPackage())

        context.reinstallSignedPackage("org.first", 8L, Signature(byteArrayOf(7, 7, 7)))
        assertFalse(platform.recognitionAvailable())
        assertFalse(platform.prepareProviderSelection())
        assertNull(preferences.current().providerSelection)
    }

    /**
     * An upgraded install with a pre-digest saved third-party provider keeps that provider,
     * pins its installed signing certificate, and does not switch to Android's system recognizer.
     */
    @Test
    fun legacySavedThirdPartyProviderStaysSelectedAndPinsSignerOnUpgrade() {
        val providerA = context.installTestRecognitionService(packageName = "org.alpha", signature = sig(1))
        val providerB = context.installTestRecognitionService(packageName = "org.beta", signature = sig(2))
        val expectedSignerA = checkNotNull(context.packageManager.speechProviderInstallation("org.alpha")?.signer)
        Settings.Secure.putString(
            context.contentResolver,
            VOICE_RECOGNITION_SERVICE_SETTING,
            providerB.componentName.flattenToString(),
        )
        val componentA = providerA.componentName.flattenToString()
        val preDigestJson =
            """{"package":"org.alpha","version":7,"appName":"Alpha","engineName":"Alpha","service":"$componentA"}"""
        context
            .getSharedPreferences("whitenoise.composer_dictation", Context.MODE_PRIVATE)
            .edit()
            .putString("providerSelection", preDigestJson)
            .commit()

        assertTrue(platform.prepareProviderSelection())
        assertEquals("org.alpha", platform.speechProviderPackage())
        assertEquals(expectedSignerA, platform.speechProviderSignerSha256())
        val persisted = ConversationDictationPreferences(context).current().providerSelection
        assertEquals("org.alpha", persisted?.packageName)
        assertEquals(expectedSignerA, persisted?.signerSha256)

        context.reinstallSignedPackage("org.alpha", 8L, sig(9))
        assertFalse(platform.recognitionAvailable())
        assertTrue(platform.prepareProviderSelection())
        assertEquals("org.beta", platform.speechProviderPackage())
        assertNull(ConversationDictationPreferences(context).current().providerSelection)
    }

    private fun sig(byte: Int) = Signature(byteArrayOf(byte.toByte(), byte.toByte(), byte.toByte()))
}
