package dev.ipf.whitenoise.android.translation

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36])
class TranslationEngineLaunchTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** An installed engine opens for language packs on every route, even a version White Noise rejects. */
    @Test
    fun installedAppOpensEvenWithoutACompatibleTranslationService() {
        installLauncher()
        for (route in OfflineTranslatorRoute.entries) {
            assertTrue(openOfflineTranslator(context, route))

            val started = shadowOf(context as Application).nextStartedActivity
            assertEquals(Intent.ACTION_MAIN, started.action)
            assertEquals(OFFLINE_TRANSLATOR_PACKAGE, started.component?.packageName)
            assertTrue((started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
            assertNull(started.data)
            assertNull(started.extras)
        }
        assertTrue(offlineTranslatorInstalled(context))
    }

    /** The default install action opens the verified listing in the Zapstore app. */
    @Test
    fun absentTranslatorPrefersTheReviewedZapstoreListing() {
        ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a", "armeabi-v7a"))
        assertFalse(offlineTranslatorInstalled(context))
        val started = mutableListOf<Intent>()

        assertTrue(openOfflineTranslator(context) { started += it })

        val intent = started.single()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("dev.zapstore.app", intent.`package`)
        assertEquals(ZAPSTORE_LISTING, intent.dataString)
        assertTrue((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertNull(intent.extras)
    }

    @Test
    fun arm32OnlyDeviceOpensTheReleaseWithItsCompatibleApk() {
        ShadowBuild.setSupportedAbis(arrayOf("armeabi-v7a"))
        val started = mutableListOf<Intent>()

        assertTrue(openOfflineTranslator(context) { started += it })

        val intent = started.single()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(GITHUB_RELEASE, intent.dataString)
        assertNull(intent.`package`)
        assertNull(intent.extras)
    }

    /** Only a release that discovery would accept can make Zapstore the preferred route. */
    @Test
    fun zapstoreRouteRequiresThePinnedSignerAndMinimumVersion() {
        val rejected =
            listOf(
                ReviewedStoreRelease("0.8.2", OFFLINE_TRANSLATOR_SIGNER, "arm64-v8a"),
                ReviewedStoreRelease("dev", OFFLINE_TRANSLATOR_SIGNER, "arm64-v8a"),
                ReviewedStoreRelease("0.8.10", "00".repeat(32), "arm64-v8a"),
            )
        for (release in rejected) {
            assertEquals(OfflineTranslatorRoute.GITHUB_RELEASE, offlineTranslatorRoute(arrayOf("arm64-v8a"), release))
        }
    }

    /** Without the Zapstore app the listing opens in a browser, then the release; no handler at all is reported. */
    @Test
    fun missingZapstoreAppOrBrowserFallsBackWithoutCrashing() {
        val attempts = mutableListOf<Intent>()
        val withoutStore = { intent: Intent ->
            attempts += intent
            if (intent.`package` != null) throw ActivityNotFoundException()
        }
        assertTrue(openOfflineTranslator(context, OfflineTranslatorRoute.ZAPSTORE, withoutStore))
        assertEquals(listOf("dev.zapstore.app", null), attempts.map { it.`package` })
        assertEquals(listOf(ZAPSTORE_LISTING, ZAPSTORE_LISTING), attempts.map { it.dataString })
        assertTrue(attempts.all { (it.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0 })

        attempts.clear()
        val nothing = { intent: Intent ->
            attempts += intent
            throw ActivityNotFoundException()
        }
        assertFalse(openOfflineTranslator(context, OfflineTranslatorRoute.ZAPSTORE, nothing))
        assertEquals(listOf(ZAPSTORE_LISTING, ZAPSTORE_LISTING, GITHUB_RELEASE), attempts.map { it.dataString })
        assertTrue(attempts.all { (it.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0 })
        assertFalse(openOfflineTranslator(context, OfflineTranslatorRoute.GITHUB_RELEASE, nothing))
    }

    /** Every outbound intent on every route names only a public page or package, with no message payload. */
    @Test
    fun outboundIntentsCarryNoMessageTextOrTranslationArguments() {
        val attempts = mutableListOf<Intent>()
        for (route in OfflineTranslatorRoute.entries) {
            openOfflineTranslator(context, route) {
                attempts += it
                throw ActivityNotFoundException()
            }
        }
        assertEquals(4, attempts.size)
        for (intent in attempts) {
            assertTrue((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
            assertNull(intent.extras)
            assertNull(intent.clipData)
            assertNull(intent.type)
            assertTrue(intent.dataString.orEmpty().startsWith("https://"))
            assertNull(intent.data?.query)
        }
    }

    /** A wrongly signed package occupying `dev.davidv.translator` is neither treated as installed nor launched. */
    @Test
    fun wrongSignerPackageIsNotInstalledAndRefusesDirectLaunch() {
        installLauncher(Signature(byteArrayOf(9, 9, 9)))
        ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"))

        assertFalse(offlineTranslatorInstalled(context))

        val started = mutableListOf<Intent>()
        assertTrue(openOfflineTranslator(context, OfflineTranslatorRoute.ZAPSTORE) { started += it })
        assertEquals(1, started.size)
        val launched = started.single()
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals(ZAPSTORE_LISTING, launched.dataString)
        assertFalse(launched.`package` == OFFLINE_TRANSLATOR_PACKAGE)
        assertFalse(launched.component?.packageName == OFFLINE_TRANSLATOR_PACKAGE)

        val blockedAttempts = mutableListOf<Intent>()
        assertFalse(
            openOfflineTranslator(context, OfflineTranslatorRoute.GITHUB_RELEASE) {
                blockedAttempts += it
                throw ActivityNotFoundException()
            },
        )
        assertTrue(
            blockedAttempts.none {
                it.`package` == OFFLINE_TRANSLATOR_PACKAGE ||
                    it.component?.packageName == OFFLINE_TRANSLATOR_PACKAGE
            },
        )
    }

    /** Unsigned or multi-signer packages occupying `dev.davidv.translator` fail closed in acquisition helpers. */
    @Test
    fun unsignedOrMultiSignerPackageIsRejectedByAcquisitionHelpers() {
        installLauncher()
        assertTrue(offlineTranslatorInstalled(context))

        installLauncher(signatures = emptyArray())
        assertFalse(offlineTranslatorInstalled(context))
        val unsignedAttempts = mutableListOf<Intent>()
        assertTrue(openOfflineTranslator(context, OfflineTranslatorRoute.GITHUB_RELEASE) { unsignedAttempts += it })
        assertEquals(GITHUB_RELEASE, unsignedAttempts.single().dataString)

        installLauncher(publisherSignature(), Signature(byteArrayOf(1, 2, 3)))
        assertFalse(offlineTranslatorInstalled(context))
        val multiSignerAttempts = mutableListOf<Intent>()
        assertTrue(openOfflineTranslator(context, OfflineTranslatorRoute.GITHUB_RELEASE) { multiSignerAttempts += it })
        assertEquals(GITHUB_RELEASE, multiSignerAttempts.single().dataString)
    }

    @Test
    fun perfectSelectionNeverOpensTheOtherEngineAndChecksItsOwnSigner() {
        installLauncher()
        val preferences = TranslationPreferences(context)
        preferences.selectProvider(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
        val launches = mutableListOf<Intent>()
        val start: (Intent) -> Unit = { launches += it }

        assertFalse(offlineTranslatorInstalled(context))
        assertTrue(openOfflineTranslator(context, startActivity = start))
        assertEquals(PERFECT_TRANSLATOR_RELEASE_URL, launches.removeAt(0).dataString)

        installLauncher(Signature(byteArrayOf(9, 9, 9)), packageName = PERFECT_TRANSLATOR_PACKAGE)
        assertFalse(offlineTranslatorInstalled(context))
        assertTrue(openOfflineTranslator(context, startActivity = start))
        assertEquals(PERFECT_TRANSLATOR_RELEASE_URL, launches.removeAt(0).dataString)

        installLauncher(publisherSignature("perfect-translator-public.crt"), packageName = PERFECT_TRANSLATOR_PACKAGE)
        assertTrue(offlineTranslatorInstalled(context))
        assertTrue(openOfflineTranslator(context, startActivity = start))
        val launch = launches.single()
        assertEquals(PERFECT_TRANSLATOR_PACKAGE, launch.component?.packageName)
        assertNull(launch.extras)
        assertNull(launch.data)
    }

    /** Registers a launcher activity for an engine release White Noise cannot translate with. */
    private fun installLauncher(
        vararg signatures: Signature = arrayOf(publisherSignature()),
        packageName: String = OFFLINE_TRANSLATOR_PACKAGE,
    ) {
        val application =
            ApplicationInfo().apply {
                this.packageName = packageName
                enabled = true
            }
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                this.packageName = packageName
                versionName = "unsupported"
                applicationInfo = application
                if (signatures.isNotEmpty()) {
                    signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(*signatures)) }
                }
            },
        )
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName),
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        this.packageName = packageName
                        name = "$packageName.MainActivity"
                        enabled = true
                        exported = true
                        applicationInfo = application
                    }
            },
        )
    }

    private companion object {
        // Literal destinations, so an edited production constant cannot silently move either route.
        const val GITHUB_RELEASE = "https://github.com/DavidVentura/offline-translator/releases/tag/v0.8.7"
        const val ZAPSTORE_LISTING =
            "https://zapstore.dev/apps/" +
                "naddr1qq2kgetk9ejxzanfv3mzuarjv9h8xmrpw3hhyqgcwaehxw309aex2mrp0yh85ctswd6x7un99" +
                "ejx2aszyz8t5vkhgh85y2uywr2yafjyc2cjz0mwd0c37wpu2qkgzkkmnfvgcqcyqqq8uzcdudkdh"
    }
}
