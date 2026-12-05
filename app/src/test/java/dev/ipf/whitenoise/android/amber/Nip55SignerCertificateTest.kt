package dev.ipf.whitenoise.android.amber

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.translation.certificateHash
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Nip55SignerCertificateTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val otherCert = byteArrayOf(9, 9, 9)

    @After
    fun tearDown() {
        Nip55.clearSignerPackage(context)
    }

    private fun handleScheme(packageName: String) {
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse("${Nip55.SCHEME}:")).setPackage(packageName),
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        this.packageName = packageName
                        name = "$packageName.SignerActivity"
                    }
            },
        )
    }

    private fun request() {
        AmberExternalSigner(context, "account-pubkey", approvalTimeoutMs = 100)
            .nip44Encrypt("counterparty-pubkey", "plaintext")
    }

    @Test
    fun savingTheSignerRecordsItsCertificateDigest() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)

        Nip55.saveSignerPackage(context, Nip55.AMBER_PACKAGE)

        assertEquals(certificateHash(AMBER_CERT), Nip55.savedSignerCertificate(context))
    }

    @Test
    fun matchingCertificateKeepsTheSignerUsable() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        Nip55.saveSignerPackage(context, Nip55.AMBER_PACKAGE)

        assertTrue(Nip55.verifySignerCertificate(context, Nip55.AMBER_PACKAGE))
        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context))
    }

    @Test
    fun replacementPackageWithAnotherCertificateIsRefusedBeforeAnyRequest() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        handleScheme(Nip55.AMBER_PACKAGE)
        Nip55.saveSignerPackage(context, Nip55.AMBER_PACKAGE)
        context.installSigner(Nip55.AMBER_PACKAGE, otherCert)

        assertThrows(MarmotKitException.ExternalSignerUnavailable::class.java) { request() }

        assertNull(Nip55.savedSignerPackage(context))
        assertNull(Nip55.savedSignerCertificate(context))
    }

    @Test
    fun unreadableCertificateIsRefused() {
        Nip55.saveSignerPackage(context, "com.missing.signer")

        assertFalse(Nip55.verifySignerCertificate(context, "com.missing.signer"))
        assertNull(Nip55.savedSignerPackage(context))
    }

    @Test
    fun savedSignerWithoutADigestIsPinnedOnFirstSuccessfulUse() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        context
            .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(Nip55.PREFS_KEY_PACKAGE, Nip55.AMBER_PACKAGE)
            .commit()
        assertNull(Nip55.savedSignerCertificate(context))

        assertTrue(Nip55.verifySignerCertificate(context, Nip55.AMBER_PACKAGE))

        assertEquals(certificateHash(AMBER_CERT), Nip55.savedSignerCertificate(context))
        context.installSigner(Nip55.AMBER_PACKAGE, otherCert)
        assertFalse(Nip55.verifySignerCertificate(context, Nip55.AMBER_PACKAGE))
    }

    @Test
    fun requestThatReadTheSignerBeforeARefusalCannotPinItAgain() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        Nip55.saveSignerPackage(context, Nip55.AMBER_PACKAGE)
        context.installSigner(Nip55.AMBER_PACKAGE, otherCert)

        // First request refuses and clears; a second one still holding the old package name follows.
        assertFalse(Nip55.verifySignerCertificate(context, Nip55.AMBER_PACKAGE))
        assertFalse(Nip55.verifySignerCertificate(context, Nip55.AMBER_PACKAGE))

        assertNull(Nip55.savedSignerPackage(context))
        assertNull(Nip55.savedSignerCertificate(context))
    }

    @Test
    fun signingInWithAnUnreadableCertificateSavesNothing() {
        assertFalse(Nip55.saveSignerPackage(context, "com.missing.signer"))

        assertNull(Nip55.savedSignerPackage(context))
        assertNull(Nip55.savedSignerCertificate(context))
    }

    @Test
    fun delayedLaunchRechecksThePinnedSigner() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        Nip55.saveSignerPackage(context, Nip55.AMBER_PACKAGE)
        assertTrue(Nip55.launchMatchesPinnedSigner(context, Nip55.AMBER_PACKAGE, signingIn = false))

        context.installSigner(Nip55.AMBER_PACKAGE, otherCert)

        assertFalse(Nip55.launchMatchesPinnedSigner(context, Nip55.AMBER_PACKAGE, signingIn = false))
        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context))
    }

    @Test
    fun pendingRequestCannotLaunchAfterAnotherRequestClearedTheSigner() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        handleScheme(Nip55.AMBER_PACKAGE)
        Nip55.saveSignerPackage(context, Nip55.AMBER_PACKAGE)
        val pending = Nip55.buildSignEventIntent(Nip55.AMBER_PACKAGE, "{}", "pending", "account")

        Nip55.clearSignerPackage(context)

        assertFalse(Nip55.launchMatchesPinnedSigner(context, Nip55.AMBER_PACKAGE, signingIn = false))
        assertNull(AmberSignerRelay.prepareSignerLaunch(context, "pending-request", pending))
    }

    @Test
    fun launchForSigningInIsNotBlockedByThePin() {
        context.installSigner(Nip55.AMBER_PACKAGE, otherCert)

        assertTrue(Nip55.launchMatchesPinnedSigner(context, Nip55.AMBER_PACKAGE, signingIn = true))
    }

    @Test
    fun staleRequestCannotClearANewerSigner() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        Nip55.saveSignerPackage(context, Nip55.AMBER_PACKAGE)

        Nip55.clearSignerPackage(context, "com.example.previous")
        assertFalse(Nip55.verifySignerCertificate(context, "com.example.previous"))

        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context))
        assertTrue(Nip55.verifySignerCertificate(context, Nip55.AMBER_PACKAGE))
    }

    @Test
    fun multipleSignersMustAllMatch() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT, otherCert)
        Nip55.saveSignerPackage(context, Nip55.AMBER_PACKAGE)
        assertTrue(Nip55.verifySignerCertificate(context, Nip55.AMBER_PACKAGE))

        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)

        assertFalse(Nip55.verifySignerCertificate(context, Nip55.AMBER_PACKAGE))
    }

    private fun certificates(
        current: List<String>,
        lineage: List<String> = current,
        multiple: Boolean = false,
    ) = SignerCertificates(current, lineage, multiple)

    @Test
    fun rotatedSignerKeepsWorkingAndMovesThePin() {
        val rotated = certificates(current = listOf("new"), lineage = listOf("old", "new"))

        assertEquals(SignerCertificateDecision.Pin("new"), decideSignerCertificate("old", rotated))
        assertEquals(SignerCertificateDecision.Trusted, decideSignerCertificate("new", rotated))
    }

    @Test
    fun unrelatedOrMissingCertificatesAreRefused() {
        val installed = certificates(current = listOf("new"), lineage = listOf("old", "new"))

        assertEquals(SignerCertificateDecision.Refuse, decideSignerCertificate("stranger", installed))
        assertEquals(SignerCertificateDecision.Refuse, decideSignerCertificate("old", null))
        assertEquals(SignerCertificateDecision.Refuse, decideSignerCertificate(null, certificates(emptyList())))
        assertEquals(
            SignerCertificateDecision.Refuse,
            decideSignerCertificate("old", certificates(listOf("a", "b"), listOf("a", "b"), multiple = true)),
        )
    }
}
