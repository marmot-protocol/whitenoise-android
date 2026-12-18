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
    fun clearBinding() = Nip55.clearAllSignerPackages(context)

    @After
    fun clearBindingAfter() = Nip55.clearAllSignerPackages(context)

    @Test
    fun savedPinMatchesIndependentPackageManagerDigestAndIsStable() {
        val expected = independentPin(ownPackage)
        assertTrue("Expected a non-empty signing certificate pin", expected.isNotEmpty())

        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_A, ownPackage))
        assertEquals(ownPackage, Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertEquals(expected, Nip55.savedSignerCertificate(context, ACCOUNT_A))

        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_A, ownPackage))
        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_A, ownPackage))
        assertEquals(expected, Nip55.savedSignerCertificate(context, ACCOUNT_A))
        assertTrue(Nip55.launchMatchesPinnedSigner(context, ACCOUNT_A, ownPackage, signingIn = false))
    }

    @Test
    fun separateAccountsKeepIndependentRealCertificatePins() {
        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_A, ownPackage))
        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_B, PLATFORM_PACKAGE))

        assertEquals(ownPackage, Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertEquals(PLATFORM_PACKAGE, Nip55.savedSignerPackage(context, ACCOUNT_B))
        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_A, ownPackage))
        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_A, PLATFORM_PACKAGE))
        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_B, PLATFORM_PACKAGE))
        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_B, ownPackage))
        assertFalse(Nip55.launchMatchesPinnedSigner(context, ACCOUNT_A, PLATFORM_PACKAGE, signingIn = false))

        Nip55.clearSignerPackage(context, ACCOUNT_B)
        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_B))
        assertEquals(ownPackage, Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_A, ownPackage))
    }

    @Test
    fun bindingRecordedForAnotherPackagesCertificateIsRefused() {
        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_B, PLATFORM_PACKAGE))
        val platformPin = checkNotNull(Nip55.savedSignerCertificate(context, ACCOUNT_B))
        assertEquals(independentPin(PLATFORM_PACKAGE), platformPin)
        assertNotEquals(independentPin(ownPackage), platformPin)

        // Same package name as the app under test, but pinned to a different certificate.
        context
            .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString("${Nip55.PREFS_KEY_PACKAGE_PREFIX}$ACCOUNT_A", ownPackage)
            .putString("${Nip55.PREFS_KEY_CERTIFICATE_PREFIX}$ACCOUNT_A", platformPin)
            .commit()

        assertFalse(Nip55.launchMatchesPinnedSigner(context, ACCOUNT_A, ownPackage, signingIn = false))
        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_A, ownPackage))
        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertNull(Nip55.savedSignerCertificate(context, ACCOUNT_A))
        assertEquals(PLATFORM_PACKAGE, Nip55.savedSignerPackage(context, ACCOUNT_B))
    }

    @Test
    fun missingPackageFailsClosed() {
        assertFalse(Nip55.saveSignerPackage(context, ACCOUNT_A, MISSING_PACKAGE))
        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertNull(Nip55.savedSignerCertificate(context, ACCOUNT_A))

        context
            .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString("${Nip55.PREFS_KEY_PACKAGE_PREFIX}$ACCOUNT_A", MISSING_PACKAGE)
            .putString("${Nip55.PREFS_KEY_CERTIFICATE_PREFIX}$ACCOUNT_A", independentPin(ownPackage))
            .commit()

        assertFalse(Nip55.launchMatchesPinnedSigner(context, ACCOUNT_A, MISSING_PACKAGE, signingIn = false))
        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_A, MISSING_PACKAGE))
        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_A))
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
        const val ACCOUNT_A = "aa000000000000000000000000000000000000000000000000000000000000aa"
        const val ACCOUNT_B = "bb000000000000000000000000000000000000000000000000000000000000bb"
        const val PLATFORM_PACKAGE = "android"
        const val MISSING_PACKAGE = "dev.ipf.whitenoise.missing.signer"
    }
}
