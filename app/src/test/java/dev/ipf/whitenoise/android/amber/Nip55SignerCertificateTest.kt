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
        Nip55.clearAllSignerPackages(context)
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

    private fun request(accountPubkey: String = ACCOUNT_A) {
        AmberExternalSigner(context, accountPubkey, approvalTimeoutMs = 100)
            .nip44Encrypt("counterparty-pubkey", "plaintext")
    }

    @Test
    fun savingTheSignerRecordsItsCertificateDigest() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)

        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_A, Nip55.AMBER_PACKAGE))

        assertEquals(certificateHash(AMBER_CERT), Nip55.savedSignerCertificate(context, ACCOUNT_A))
    }

    @Test
    fun matchingCertificateKeepsTheSignerUsable() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        Nip55.saveSignerPackage(context, ACCOUNT_A, Nip55.AMBER_PACKAGE)

        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_A, Nip55.AMBER_PACKAGE))
        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, ACCOUNT_A))
    }

    @Test
    fun replacementPackageWithAnotherCertificateIsRefusedBeforeAnyRequest() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        handleScheme(Nip55.AMBER_PACKAGE)
        Nip55.saveSignerPackage(context, ACCOUNT_A, Nip55.AMBER_PACKAGE)
        context.installSigner(Nip55.AMBER_PACKAGE, otherCert)

        assertThrows(MarmotKitException.ExternalSignerUnavailable::class.java) { request() }

        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertNull(Nip55.savedSignerCertificate(context, ACCOUNT_A))
    }

    @Test
    fun unreadableCertificateIsRefused() {
        Nip55.saveSignerPackage(context, ACCOUNT_A, "com.missing.signer")

        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_A, "com.missing.signer"))
        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_A))
    }

    @Test
    fun savedSignerWithoutADigestIsPinnedOnFirstSuccessfulUse() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        context
            .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(Nip55.PREFS_KEY_PACKAGE, Nip55.AMBER_PACKAGE)
            .commit()
        assertNull(Nip55.savedSignerCertificate(context, ACCOUNT_A))

        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_A, Nip55.AMBER_PACKAGE))

        assertEquals(certificateHash(AMBER_CERT), Nip55.savedSignerCertificate(context, ACCOUNT_A))
        context.installSigner(Nip55.AMBER_PACKAGE, otherCert)
        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_A, Nip55.AMBER_PACKAGE))
        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_A))
    }

    @Test
    fun requestThatReadTheSignerBeforeARefusalCannotPinItAgain() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        Nip55.saveSignerPackage(context, ACCOUNT_A, Nip55.AMBER_PACKAGE)
        context.installSigner(Nip55.AMBER_PACKAGE, otherCert)

        // First request refuses and clears; a second one still holding the old package name follows.
        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_A, Nip55.AMBER_PACKAGE))
        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_A, Nip55.AMBER_PACKAGE))

        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertNull(Nip55.savedSignerCertificate(context, ACCOUNT_A))
    }

    @Test
    fun signingInWithAnUnreadableCertificateSavesNothing() {
        assertFalse(Nip55.saveSignerPackage(context, ACCOUNT_A, "com.missing.signer"))

        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertNull(Nip55.savedSignerCertificate(context, ACCOUNT_A))
    }

    @Test
    fun delayedLaunchRechecksThePinnedSigner() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        Nip55.saveSignerPackage(context, ACCOUNT_A, Nip55.AMBER_PACKAGE)
        assertTrue(Nip55.launchMatchesPinnedSigner(context, ACCOUNT_A, Nip55.AMBER_PACKAGE, signingIn = false))

        context.installSigner(Nip55.AMBER_PACKAGE, otherCert)

        assertFalse(Nip55.launchMatchesPinnedSigner(context, ACCOUNT_A, Nip55.AMBER_PACKAGE, signingIn = false))
        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, ACCOUNT_A))
    }

    @Test
    fun pendingRequestCannotLaunchAfterAnotherRequestClearedTheSigner() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        handleScheme(Nip55.AMBER_PACKAGE)
        Nip55.saveSignerPackage(context, ACCOUNT_A, Nip55.AMBER_PACKAGE)
        val pending = Nip55.buildSignEventIntent(Nip55.AMBER_PACKAGE, "{}", "pending", ACCOUNT_A)

        Nip55.clearSignerPackage(context, ACCOUNT_A)

        assertFalse(Nip55.launchMatchesPinnedSigner(context, ACCOUNT_A, Nip55.AMBER_PACKAGE, signingIn = false))
        assertNull(AmberSignerRelay.prepareSignerLaunch(context, "pending-request", pending))
    }

    @Test
    fun launchForSigningInIsNotBlockedByThePin() {
        context.installSigner(Nip55.AMBER_PACKAGE, otherCert)

        assertTrue(Nip55.launchMatchesPinnedSigner(context, null, Nip55.AMBER_PACKAGE, signingIn = true))
    }

    @Test
    fun staleRequestCannotClearANewerSigner() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        Nip55.saveSignerPackage(context, ACCOUNT_A, Nip55.AMBER_PACKAGE)

        Nip55.clearSignerPackage(context, ACCOUNT_A, "com.example.previous")
        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_A, "com.example.previous"))

        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_A, Nip55.AMBER_PACKAGE))
    }

    @Test
    fun multipleSignersMustAllMatch() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT, otherCert)
        Nip55.saveSignerPackage(context, ACCOUNT_A, Nip55.AMBER_PACKAGE)
        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_A, Nip55.AMBER_PACKAGE))

        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)

        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_A, Nip55.AMBER_PACKAGE))
    }

    @Test
    fun separateAccountsKeepIndependentSignersAndPins() {
        val secondSigner = "com.example.second.signer"
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        context.installSigner(secondSigner, otherCert)

        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_A.uppercase(), Nip55.AMBER_PACKAGE))
        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_B, secondSigner))

        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertEquals(secondSigner, Nip55.savedSignerPackage(context, ACCOUNT_B))
        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_A, Nip55.AMBER_PACKAGE))
        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_A, secondSigner))
        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_B, secondSigner))
        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_B, Nip55.AMBER_PACKAGE))
        assertFalse(Nip55.launchMatchesPinnedSigner(context, ACCOUNT_A, secondSigner, signingIn = false))
        assertFalse(Nip55.launchMatchesPinnedSigner(context, ACCOUNT_B, Nip55.AMBER_PACKAGE, signingIn = false))

        Nip55.clearSignerPackage(context, ACCOUNT_B)
        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_B))
        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertTrue(Nip55.verifySignerCertificate(context, ACCOUNT_A, Nip55.AMBER_PACKAGE))
    }

    @Test
    fun savingSecondAccountNeverOverwritesLegacyFallbackForExistingAccount() {
        val secondSigner = "com.example.second.signer"
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        context.installSigner(secondSigner, otherCert)
        context
            .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(Nip55.PREFS_KEY_PACKAGE, Nip55.AMBER_PACKAGE)
            .putString(Nip55.PREFS_KEY_CERTIFICATE, certificateHash(AMBER_CERT))
            .commit()

        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_B, secondSigner))

        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertEquals(secondSigner, Nip55.savedSignerPackage(context, ACCOUNT_B))
        Nip55.migrateLegacySignerBindings(context, listOf(ACCOUNT_A, ACCOUNT_B))
        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertEquals(secondSigner, Nip55.savedSignerPackage(context, ACCOUNT_B))
        val raw = context.getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE).all
        assertFalse(Nip55.PREFS_KEY_PACKAGE in raw)
        assertFalse(Nip55.PREFS_KEY_CERTIFICATE in raw)
    }

    @Test
    fun clearedAccountBindingDoesNotFallBackToSurvivingLegacyEntry() {
        val secondSigner = "com.example.second.signer"
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        context.installSigner(secondSigner, otherCert)
        context
            .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(Nip55.PREFS_KEY_PACKAGE, Nip55.AMBER_PACKAGE)
            .putString(Nip55.PREFS_KEY_CERTIFICATE, certificateHash(AMBER_CERT))
            .commit()
        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_B, secondSigner))

        Nip55.clearSignerPackage(context, ACCOUNT_B)

        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_B))
        assertNull(Nip55.savedSignerCertificate(context, ACCOUNT_B))
        assertFalse(Nip55.verifySignerCertificate(context, ACCOUNT_B, Nip55.AMBER_PACKAGE))
        assertFalse(Nip55.launchMatchesPinnedSigner(context, ACCOUNT_B, Nip55.AMBER_PACKAGE, signingIn = false))
        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, ACCOUNT_A))

        Nip55.migrateLegacySignerBindings(context, listOf(ACCOUNT_A, ACCOUNT_B))
        assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_B))
        val raw = context.getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE).all
        assertFalse(Nip55.PREFS_KEY_PACKAGE in raw)
        assertFalse(Nip55.PREFS_KEY_CERTIFICATE in raw)
        assertFalse("${Nip55.PREFS_KEY_PACKAGE_PREFIX}$ACCOUNT_B" in raw)
    }

    @Test
    fun migratingWithNoAmberAccountsClearsStaleLegacyKeys() {
        context
            .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(Nip55.PREFS_KEY_PACKAGE, Nip55.AMBER_PACKAGE)
            .putString(Nip55.PREFS_KEY_CERTIFICATE, certificateHash(AMBER_CERT))
            .commit()

        Nip55.migrateLegacySignerBindings(context, emptyList())

        val raw = context.getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE).all
        assertFalse(Nip55.PREFS_KEY_PACKAGE in raw)
        assertFalse(Nip55.PREFS_KEY_CERTIFICATE in raw)
        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_A))
    }

    private companion object {
        const val ACCOUNT_A = "aa000000000000000000000000000000000000000000000000000000000000aa"
        const val ACCOUNT_B = "bb000000000000000000000000000000000000000000000000000000000000bb"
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
