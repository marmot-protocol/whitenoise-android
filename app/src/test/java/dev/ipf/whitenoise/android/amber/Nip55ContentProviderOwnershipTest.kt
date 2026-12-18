package dev.ipf.whitenoise.android.amber

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies NIP-55 ContentProvider authority ownership, enabled, and exported checks across
 * supported Android API levels before any ContentResolver query is issued.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36])
class Nip55ContentProviderOwnershipTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        ShadowContentResolver.reset()
    }

    /** A provider owned by the signer package, enabled, and exported answers ContentResolver queries. */
    @Test
    fun signerOwnedEnabledExportedProviderSucceeds() {
        val provider = CountingValueProvider("ciphertext")
        context.installSigner(
            SIGNER_PACKAGE,
            AMBER_CERT,
            providers = arrayOf(testProviderInfo(SIGNER_PACKAGE, AUTHORITY, enabled = true, exported = true)),
        )
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)

        val outcome =
            Nip55.queryViaContentResolver(
                context,
                SignerOp.Nip44Encrypt,
                SIGNER_PACKAGE,
                arrayOf("plaintext", "counterparty", "account"),
            )

        assertEquals(ContentRowOutcome.Value("ciphertext"), outcome)
        assertEquals(1, provider.queryCount.get())
    }

    /** An authority registered to a different package is never queried by ContentResolver. */
    @Test
    fun foreignOwnedProviderAuthorityIsRejectedWithoutQueryingContentResolver() {
        val provider = CountingValueProvider("spoofed")
        context.installSigner(SIGNER_PACKAGE, AMBER_CERT)
        context.installSigner(
            "com.evil.squatter",
            byteArrayOf(9, 9, 9),
            providers = arrayOf(testProviderInfo("com.evil.squatter", AUTHORITY, enabled = true, exported = true)),
        )
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)

        val outcome =
            Nip55.queryViaContentResolver(
                context,
                SignerOp.Nip44Encrypt,
                SIGNER_PACKAGE,
                arrayOf("plaintext", "counterparty", "account"),
            )

        assertTrue(outcome is ContentRowOutcome.Unavailable)
        assertEquals("foreign-owned provider must never be queried", 0, provider.queryCount.get())
    }

    /** A disabled provider declared by the signer package is rejected without querying ContentResolver. */
    @Test
    fun disabledProviderIsRejectedWithoutQueryingContentResolver() {
        val provider = CountingValueProvider("disabled")
        context.installSigner(
            SIGNER_PACKAGE,
            AMBER_CERT,
            providers = arrayOf(testProviderInfo(SIGNER_PACKAGE, AUTHORITY, enabled = false, exported = true)),
        )
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)

        val outcome =
            Nip55.queryViaContentResolver(
                context,
                SignerOp.Nip44Encrypt,
                SIGNER_PACKAGE,
                arrayOf("plaintext", "counterparty", "account"),
            )

        assertTrue(outcome is ContentRowOutcome.Unavailable)
        assertEquals("disabled provider must never be queried", 0, provider.queryCount.get())
    }

    /** An unexported provider declared by the signer package is rejected without querying ContentResolver. */
    @Test
    fun unexportedProviderIsRejectedWithoutQueryingContentResolver() {
        val provider = CountingValueProvider("private")
        context.installSigner(
            SIGNER_PACKAGE,
            AMBER_CERT,
            providers = arrayOf(testProviderInfo(SIGNER_PACKAGE, AUTHORITY, enabled = true, exported = false)),
        )
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)

        val outcome =
            Nip55.queryViaContentResolver(
                context,
                SignerOp.Nip44Encrypt,
                SIGNER_PACKAGE,
                arrayOf("plaintext", "counterparty", "account"),
            )

        assertTrue(outcome is ContentRowOutcome.Unavailable)
        assertEquals("unexported provider must never be queried", 0, provider.queryCount.get())
    }

    /** An unresolved authority returns Unavailable without issuing a ContentResolver query. */
    @Test
    fun unresolvedProviderAuthorityReturnsUnavailableWithoutQueryingContentResolver() {
        val provider = CountingValueProvider("unregistered")
        context.installSigner(SIGNER_PACKAGE, AMBER_CERT)
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)

        val outcome =
            Nip55.queryViaContentResolver(
                context,
                SignerOp.Nip44Encrypt,
                SIGNER_PACKAGE,
                arrayOf("plaintext", "counterparty", "account"),
            )

        assertTrue(outcome is ContentRowOutcome.Unavailable)
        assertEquals("unresolved provider must never be queried", 0, provider.queryCount.get())
    }

    private class CountingValueProvider(
        private val value: String,
    ) : ContentProvider() {
        val queryCount = AtomicInteger()

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            queryCount.incrementAndGet()
            return MatrixCursor(arrayOf(Nip55.COLUMN_RESULT)).apply {
                addRow(arrayOf(value))
            }
        }

        override fun getType(uri: Uri): String? = null

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }

    private companion object {
        const val SIGNER_PACKAGE = "com.example.signer"
        const val AUTHORITY = "$SIGNER_PACKAGE.NIP44_ENCRYPT"
    }
}
