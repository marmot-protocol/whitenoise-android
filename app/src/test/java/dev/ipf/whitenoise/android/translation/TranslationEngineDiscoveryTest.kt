package dev.ipf.whitenoise.android.translation

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.appModuleFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.security.cert.CertificateFactory

/** Discovery rejects unsupported identities before any message can reach the service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36])
class TranslationEngineDiscoveryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun absentEngineFailsClosedOnBothPackageManagerApiFamilies() {
        assertFailure(TranslationFailure.MISSING_ENGINE)
    }

    /** The publisher's compatible service is discovered at the floor and on newer releases. */
    @Test
    fun compatiblePublisherReleasesRemainAvailableWithTheUiPrivacyWarning() {
        val releases =
            listOf(
                "0.8.3" to 282L,
                "0.8.4" to 292L,
                "0.8.5" to 302L,
                "0.8.6" to 312L,
                "0.8.7" to 322L,
                "0.8.10" to 352L,
                "1.0.0" to 402L,
            )
        for ((version, code) in releases) {
            installEngine(version, code)
            val service = discoverOfflineTranslator(context)
            assertEquals(OFFLINE_TRANSLATOR_PACKAGE, service.component.packageName)
            assertEquals(code, service.identity.version)
            assertEquals(version, service.engineVersion)
        }
    }

    /** The reviewed Zapstore APK must be accepted by installed-package discovery. */
    @Test
    fun reviewedZapstoreReleaseIsAccepted() {
        val release = offlineTranslatorZapstoreRelease
        assertEquals(OFFLINE_TRANSLATOR_SIGNER, release.signer)
        installEngine(release.versionName, 322L)
        assertEquals(release.versionName, discoverOfflineTranslator(context).engineVersion)
    }

    @Test
    fun futureVersionWithAnotherSignerIsRejected() {
        installEngine("0.8.10", 352L, Signature(byteArrayOf(1, 2, 3)))
        assertFailure(TranslationFailure.UNVERIFIED_ENGINE)
    }

    @Test
    fun missingOrUnusableReleaseNameIsRejectedDespiteThePublisherSigner() {
        for (version in listOf(null, "dev", "0.8.2", "0.8.3-rc.1")) {
            installEngine(version, 332L)
            assertFailure(TranslationFailure.INCOMPATIBLE_ENGINE)
        }
    }

    @Test
    fun aNonExportedServiceCannotReceiveText() {
        installEngine("0.8.10", 352L, exported = false)
        assertFailure(TranslationFailure.INCOMPATIBLE_ENGINE)
    }

    @Test
    fun perfectUsesItsOwnSignerComponentAndReleaseFloor() {
        val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
        val signature = publisherSignature("perfect-translator-public.crt")
        installEngine("1.5.7", 15L, signature, provider = provider)
        assertFailure(TranslationFailure.INCOMPATIBLE_ENGINE, provider)
        installEngine("1.5.8", 16L, signature, provider = provider)
        val service = discoverOfflineTranslator(context, provider)
        assertEquals("app.offlinetranslator.service.OfflineTranslationService", service.component.className)
        assertEquals(
            TranslationEngineIdentity(PERFECT_TRANSLATOR_PACKAGE, PERFECT_TRANSLATOR_SIGNER, 16L),
            service.identity,
        )
        assertFailure(TranslationFailure.MISSING_ENGINE)
    }

    @Test
    fun davidSignerAndAnotherServiceInThePerfectPackageAreRejected() {
        val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
        installEngine("1.7.1", 23L, provider = provider)
        assertFailure(TranslationFailure.UNVERIFIED_ENGINE, provider)
        installEngine(
            "1.7.1",
            23L,
            publisherSignature("perfect-translator-public.crt"),
            provider = provider,
            serviceName = "app.offlinetranslator.OtherService",
        )
        assertFailure(TranslationFailure.INCOMPATIBLE_ENGINE, provider)
    }

    private fun assertFailure(
        expected: TranslationFailure,
        provider: TranslationProvider = TranslationProvider.OFFLINE_TRANSLATOR,
    ) {
        val failure = assertThrows(TranslationException::class.java) { discoverOfflineTranslator(context, provider) }
        assertEquals(expected, failure.failure)
    }

    private fun installEngine(
        version: String?,
        code: Long,
        signature: Signature = publisherSignature(),
        exported: Boolean = true,
        provider: TranslationProvider = TranslationProvider.OFFLINE_TRANSLATOR,
        serviceName: String =
            when (provider) {
                TranslationProvider.OFFLINE_TRANSLATOR -> "$OFFLINE_TRANSLATOR_PACKAGE.AidlTranslationService"
                TranslationProvider.PERFECT_OFFLINE_TRANSLATOR ->
                    "$PERFECT_TRANSLATOR_PACKAGE.service.OfflineTranslationService"
            },
    ) {
        val application =
            ApplicationInfo().apply {
                packageName = provider.packageName
                enabled = true
            }
        val packages = shadowOf(context.packageManager)
        val intent = Intent(provider.action).setPackage(provider.packageName)
        packages.installPackage(
            PackageInfo().apply {
                packageName = provider.packageName
                versionName = version
                setLongVersionCode(code)
                applicationInfo = application
                signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
            },
        )
        packages.removeResolveInfosForIntent(intent, provider.packageName)
        packages.addResolveInfoForIntent(
            intent,
            ResolveInfo().apply {
                serviceInfo =
                    ServiceInfo().apply {
                        packageName = provider.packageName
                        name = serviceName
                        enabled = true
                        this.exported = exported
                        applicationInfo = application
                    }
            },
        )
    }
}

/** Use the actual public release certificate from the checked-in fixture. */
internal fun publisherSignature(file: String = "offline-translator-public.crt"): Signature =
    appModuleFile("src/test/resources/translation/$file").inputStream().use {
        Signature(CertificateFactory.getInstance("X.509").generateCertificate(it).encoded)
    }
