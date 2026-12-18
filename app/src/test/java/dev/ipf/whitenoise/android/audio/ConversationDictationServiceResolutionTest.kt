package dev.ipf.whitenoise.android.audio

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.provider.Settings
import android.speech.RecognitionService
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

    private val ServiceInfo.componentName: ComponentName
        get() = ComponentName(packageName, name)

    @Test
    fun emptySystemSelectionUsesTheOneEligibleInstalledService() {
        installService()
        assertTrue(platform.recognitionConfigured())
        assertTrue(platform.recognitionAvailable())
    }

    @Test
    fun android17RecognitionServicePermissionKeepsInAppProviderDiscoverable() {
        val service =
            installService(
                bindingPermission = "android.permission.BIND_RECOGNITION_SERVICE",
            )
        Settings.Secure.putString(context.contentResolver, VOICE_RECOGNITION_SERVICE_SETTING, null)

        assertTrue(platform.prepareProviderSelection())
        assertTrue(platform.recognitionAvailable())
        assertEquals(service.packageName, platform.speechProviderPackage())
    }

    @Test
    fun inventedSpeechBindingPermissionDoesNotOfferAService() {
        installService(bindingPermission = "android.permission.BIND_SPEECH_RECOGNITION_SERVICE")

        assertTrue(discoverConversationDictationProviders(context).isEmpty())
        assertFalse(platform.prepareProviderSelection())
    }

    @Test
    fun unrelatedBindingPermissionDoesNotOfferAService() {
        installService(bindingPermission = "android.permission.BIND_INPUT_METHOD")

        assertTrue(discoverConversationDictationProviders(context).isEmpty())
        assertFalse(platform.prepareProviderSelection())
    }

    @Test
    fun disabledAndPrivateServicesAreNotUsableProviders() {
        installService(name = "Disabled", enabled = false)
        installService(name = "Private", exported = false)
        installService(name = "DisabledApp", appEnabled = false)
        assertFalse(platform.recognitionConfigured())
        assertFalse(platform.recognitionAvailable())
    }

    @Test
    fun staleAndroidSettingFallsThroughToTheSoleInstalledProvider() {
        installService()
        Settings.Secure.putString(
            context.contentResolver,
            VOICE_RECOGNITION_SERVICE_SETTING,
            "org.missing/.Recognition",
        )
        assertTrue(platform.recognitionConfigured())
    }

    @Test
    fun serviceSelectionIsPinnedUntilTheNextSessionPreflight() {
        val component = installService()
        assertTrue(platform.recognitionConfigured())
        component.enabled = false
        installService(name = "Replacement")
        assertFalse(platform.recognitionAvailable())
        assertTrue(platform.recognitionConfigured())
        assertTrue(platform.recognitionAvailable())
    }

    @Test
    fun explicitOverrideChoosesOneOfMultipleInstalledServices() {
        installService(packageName = "org.first")
        val selected = installService(packageName = "org.second")
        ConversationDictationPreferences(context).setRecognitionServiceOverride(selected.componentName)

        assertTrue(platform.recognitionConfigured())
        assertEquals("org.second", platform.speechProviderPackage())
    }

    @Test
    fun removedExplicitOverrideClearsThePreferenceWithoutChoosingAnotherProvider() {
        val selected = installService(packageName = "org.first")
        installService(packageName = "org.second")
        val preferences = ConversationDictationPreferences(context)
        preferences.setRecognitionServiceOverride(selected.componentName)
        selected.enabled = false

        assertFalse(platform.recognitionConfigured())
        assertNull(preferences.current().recognitionServiceOverride)
    }

    @Test
    fun preferenceChangesDoNotReplaceTheProviderPinnedForTheCurrentSession() {
        val first = installService(packageName = "org.first")
        val second = installService(packageName = "org.second")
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
        val first = installService(packageName = "org.first")
        val second = installService(packageName = "org.second")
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
        val first = installService(packageName = "org.first")
        installService(packageName = "org.second")
        val preferences = ConversationDictationPreferences(context)
        preferences.setRecognitionServiceOverride(first.componentName)
        assertTrue(platform.recognitionConfigured())
        val updated = context.packageManager.getPackageInfo("org.first", 0)
        updated.longVersionCode = 8
        shadowOf(context.packageManager).installPackage(updated)
        assertFalse(platform.recognitionAvailable())
        // An ordinary update never swaps the person's chosen provider for another one.
        assertTrue(platform.recognitionConfigured())
        assertEquals("org.first", platform.speechProviderPackage())
        assertEquals(8L, preferences.current().providerSelection?.versionCode)
    }

    @Test
    fun componentDisableOverrideInvalidatesSavedSelection() {
        val first = installService()
        ConversationDictationPreferences(context).setRecognitionServiceOverride(first.componentName)
        context.packageManager.setComponentEnabledSetting(
            first.componentName,
            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            android.content.pm.PackageManager.DONT_KILL_APP,
        )
        assertFalse(platform.prepareProviderSelection())
        assertNull(ConversationDictationPreferences(context).current().providerSelection)
    }

    @Test
    fun packageDisableAndUninstallInvalidatePinnedIdentity() {
        val first = installService()
        assertTrue(platform.prepareProviderSelection())
        context.packageManager.setApplicationEnabledSetting(
            first.packageName,
            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            android.content.pm.PackageManager.DONT_KILL_APP,
        )
        assertFalse(platform.recognitionAvailable())
        context.packageManager.setApplicationEnabledSetting(
            first.packageName,
            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            android.content.pm.PackageManager.DONT_KILL_APP,
        )
        assertTrue(platform.prepareProviderSelection())
        shadowOf(context.packageManager).removePackage(first.packageName)
        assertFalse(platform.recognitionAvailable())
    }

    @Test
    fun testOnlyAndServicesWithoutBindingPermissionAreNotOffered() {
        installService(name = "TestOnly").applicationInfo.flags = ApplicationInfo.FLAG_TEST_ONLY
        installService(name = "NoBindingPermission").permission = null
        assertFalse(platform.prepareProviderSelection())
    }

    @Test
    fun activityOnlySelectionRoutesExplicitlyAndCannotSwitchWhenItDisappears() {
        installService(packageName = "org.window", enabled = false)
        val activity =
            android.content.pm.ActivityInfo().apply {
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
        installService(packageName = "org.replacement")
        assertFalse(platform.recognitionActivityAvailable())
        assertEquals("org.window", platform.speechProviderPackage())
    }

    /** An unverified package occupying `app.offlinespeechtotext` is excluded from discovery choices. */
    @Test
    fun unverifiedOfflineSpeechToTextPackageIsExcludedFromDiscovery() {
        installService(
            packageName = OFFLINE_SPEECH_TO_TEXT_PACKAGE,
            name = "dev.notune.transcribe.VoiceRecognitionService",
            signature = Signature(byteArrayOf(9, 9, 9)),
        )
        installService(packageName = "org.thirdparty", signature = Signature(byteArrayOf(2, 2, 2)))

        val discovered = discoverConversationDictationProviders(context)
        assertEquals(listOf("org.thirdparty"), discovered.map { it.packageName })
        assertTrue(discovered.none { it.packageName == OFFLINE_SPEECH_TO_TEXT_PACKAGE })
        assertTrue(platform.prepareProviderSelection())
        assertEquals("org.thirdparty", platform.speechProviderPackage())
    }

    /** A third-party speech provider signed by multiple keys has no single digest and is excluded from discovery. */
    @Test
    fun multiSignerThirdPartyProviderIsExcludedFromDiscovery() {
        installService(packageName = "org.multisigner")
        val multiSigned =
            context.packageManager.getPackageInfo("org.multisigner", 0).apply {
                signingInfo =
                    SigningInfo().also {
                        shadowOf(it).setSignatures(
                            arrayOf(
                                Signature(byteArrayOf(1, 1, 1)),
                                Signature(byteArrayOf(2, 2, 2)),
                            ),
                        )
                    }
            }
        shadowOf(context.packageManager).installPackage(multiSigned)
        installService(packageName = "org.single", signature = Signature(byteArrayOf(3, 3, 3)))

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
        val first = installService(packageName = "org.first", signature = Signature(byteArrayOf(1, 1, 1)))
        installService(packageName = "org.second", signature = Signature(byteArrayOf(2, 2, 2)))
        val preferences = ConversationDictationPreferences(context)
        preferences.setRecognitionServiceOverride(first.componentName)
        assertTrue(platform.prepareProviderSelection())
        assertEquals("org.first", platform.speechProviderPackage())

        // Reinstall org.first with a different signing key.
        val resigned =
            context.packageManager.getPackageInfo("org.first", 0).apply {
                longVersionCode = 8
                signingInfo =
                    SigningInfo().also {
                        shadowOf(it).setSignatures(arrayOf(Signature(byteArrayOf(7, 7, 7))))
                    }
            }
        shadowOf(context.packageManager).installPackage(resigned)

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
        val providerA = installService(packageName = "org.alpha", signature = Signature(byteArrayOf(1, 1, 1)))
        val providerB = installService(packageName = "org.beta", signature = Signature(byteArrayOf(2, 2, 2)))
        val expectedSignerA = checkNotNull(context.packageManager.speechProviderInstallation("org.alpha")?.signer)
        Settings.Secure.putString(
            context.contentResolver,
            VOICE_RECOGNITION_SERVICE_SETTING,
            providerB.componentName.flattenToString(),
        )
        val preDigestJson =
            """{"package":"org.alpha","version":7,"appName":"Alpha","engineName":"Alpha","service":"${providerA.componentName.flattenToString()}"}"""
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

        // Once pinned on upgrade, a later re-signing of provider A fails closed and clears the preference.
        val resignedA =
            context.packageManager.getPackageInfo("org.alpha", 0).apply {
                longVersionCode = 8
                signingInfo =
                    SigningInfo().also {
                        shadowOf(it).setSignatures(arrayOf(Signature(byteArrayOf(9, 9, 9))))
                    }
            }
        shadowOf(context.packageManager).installPackage(resignedA)
        assertFalse(platform.recognitionAvailable())
        assertTrue(platform.prepareProviderSelection())
        assertEquals("org.beta", platform.speechProviderPackage())
        assertNull(ConversationDictationPreferences(context).current().providerSelection)
    }

    @Suppress("DEPRECATION")
    private fun installService(
        name: String = "Recognition",
        packageName: String = "org.offline",
        enabled: Boolean = true,
        exported: Boolean = true,
        appEnabled: Boolean = true,
        bindingPermission: String? = "android.permission.BIND_RECOGNITION_SERVICE",
        signature: Signature? = Signature(byteArrayOf(1, 2, 3)),
    ): ServiceInfo {
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                this.packageName = packageName
                versionCode = 7
                applicationInfo =
                    ApplicationInfo().apply {
                        this.packageName = packageName
                        this.enabled = appEnabled
                    }
                if (signature != null) {
                    signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
                }
            },
        )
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
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(RecognitionService.SERVICE_INTERFACE),
            ResolveInfo().apply { serviceInfo = service },
        )
        return service
    }
}
