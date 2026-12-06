package dev.ipf.whitenoise.android.amber

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/** The signer pin reads real signing certificates from the platform PackageManager and fails closed. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class SignerCertificatePinDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val ownPackage = context.packageName

    @Before
    fun clearBinding() = Nip55.clearSignerPackage(context)

    @After
    fun clearBindingAfter() = Nip55.clearSignerPackage(context)

    @Test
    fun savedPinMatchesIndependentPackageManagerDigestAndIsStable() {
        val expected = independentPin(ownPackage)
        assertTrue("Expected a non-empty signing certificate pin", expected.isNotEmpty())

        assertTrue(Nip55.saveSignerPackage(context, ownPackage))
        assertEquals(ownPackage, Nip55.savedSignerPackage(context))
        assertEquals(expected, Nip55.savedSignerCertificate(context))

        assertTrue(Nip55.verifySignerCertificate(context, ownPackage))
        assertTrue(Nip55.verifySignerCertificate(context, ownPackage))
        assertEquals(expected, Nip55.savedSignerCertificate(context))
        assertTrue(Nip55.launchMatchesPinnedSigner(context, ownPackage, signingIn = false))
    }

    @Test
    fun bindingRecordedForAnotherPackagesCertificateIsRefused() {
        assertTrue(Nip55.saveSignerPackage(context, PLATFORM_PACKAGE))
        val platformPin = checkNotNull(Nip55.savedSignerCertificate(context))
        assertEquals(independentPin(PLATFORM_PACKAGE), platformPin)
        assertNotEquals(independentPin(ownPackage), platformPin)

        // Same package name as the app under test, but pinned to a different certificate.
        context
            .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(Nip55.PREFS_KEY_PACKAGE, ownPackage)
            .putString(Nip55.PREFS_KEY_CERTIFICATE, platformPin)
            .commit()

        assertFalse(Nip55.launchMatchesPinnedSigner(context, ownPackage, signingIn = false))
        assertFalse(Nip55.verifySignerCertificate(context, ownPackage))
        assertNull(Nip55.savedSignerPackage(context))
        assertNull(Nip55.savedSignerCertificate(context))
    }

    @Test
    fun missingPackageFailsClosed() {
        assertFalse(Nip55.saveSignerPackage(context, MISSING_PACKAGE))
        assertNull(Nip55.savedSignerPackage(context))
        assertNull(Nip55.savedSignerCertificate(context))

        context
            .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(Nip55.PREFS_KEY_PACKAGE, MISSING_PACKAGE)
            .putString(Nip55.PREFS_KEY_CERTIFICATE, independentPin(ownPackage))
            .commit()

        assertFalse(Nip55.launchMatchesPinnedSigner(context, MISSING_PACKAGE, signingIn = false))
        assertFalse(Nip55.verifySignerCertificate(context, MISSING_PACKAGE))
        assertNull(Nip55.savedSignerPackage(context))
    }

    /** SHA-256 of each current signer certificate, sorted and comma-joined, read straight from PackageManager. */
    private fun independentPin(packageName: String): String {
        val manager = context.packageManager
        val info =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                manager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }
        val signers = checkNotNull(info.signingInfo).apkContentsSigners
        return signers
            .map { signer ->
                MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()).joinToString("") { "%02x".format(it) }
            }.sorted()
            .joinToString(",")
    }

    private companion object {
        const val PLATFORM_PACKAGE = "android"
        const val MISSING_PACKAGE = "dev.ipf.whitenoise.missing.signer"
    }
}
