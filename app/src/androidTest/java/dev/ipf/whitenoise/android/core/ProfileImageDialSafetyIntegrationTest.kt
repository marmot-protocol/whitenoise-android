package dev.ipf.whitenoise.android.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.marmotkit.parseMediaImetaTag
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.state.LoopbackNostrRelay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** The packaged MDK refuses loopback and other unsafe profile-image or media authorities before any dial. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ProfileImageDialSafetyIntegrationTest {
    @Test
    fun packagedMdkRejectsLoopbackProfileImageBeforeDial() =
        withMarmot { marmot, account ->
            val failure =
                runCatching {
                    withTimeout(5_000L) {
                        marmot.downloadProfileImage(
                            account.label,
                            account.accountIdHex,
                            "https://127.0.0.1/avatar.png",
                            1_024uL,
                        )
                    }
                }.exceptionOrNull()
            assertTrue(
                "Expected packaged MDK to reject a loopback profile image as an invalid media reference; got $failure",
                failure is MarmotKitException.InvalidMediaReference,
            )
        }

    @Test
    fun packagedMdkRejectsOtherUnsafeProfileImageAuthoritiesBeforeDial() =
        withMarmot { marmot, account ->
            listOf(
                "http://profiles.example/avatar.png",
                "https://user@profiles.example/avatar.png",
                "https://profiles.example:8443/avatar.png",
                "https://profiles.example/avatar.png#fragment",
            ).forEach { url ->
                val failure =
                    try {
                        withTimeout(5_000L) {
                            marmot.downloadProfileImage(account.label, account.accountIdHex, url, 1_024uL)
                        }
                        null
                    } catch (error: Throwable) {
                        error
                    }

                assertTrue(
                    "Expected packaged MDK to reject $url as an invalid media reference; got $failure",
                    failure is MarmotKitException.InvalidMediaReference,
                )
            }
        }

    @Test
    fun packagedMdkRejectsPeerSuppliedLoopbackMediaLocator() {
        val hash = "01".repeat(32)
        val failure =
            try {
                parseMediaImetaTag(
                    MessageTagFfi(
                        values =
                            listOf(
                                "imeta",
                                "v encrypted-media-v1",
                                "locator blossom-v1 https://127.0.0.1/$hash.bin",
                                "ciphertext_sha256 $hash",
                                "plaintext_sha256 ${"02".repeat(32)}",
                                "nonce ${"03".repeat(12)}",
                                "m image/png",
                                "filename hostile.png",
                            ),
                    ),
                    1uL,
                )
                null
            } catch (error: Throwable) {
                error
            }

        // MarmotKit 0.10.0 reports a per-attachment rejection instead of the old reference error. The
        // safety property is unchanged: a peer-supplied loopback locator never becomes a fetchable
        // attachment, and the malformed-field kind is what the app renders as a rejected slot.
        assertTrue(
            "Expected packaged MDK to reject a peer-supplied loopback media locator; got $failure",
            failure is MarmotKitException.MediaAttachmentRejected,
        )
        assertEquals(
            MediaAttachmentRejectionKindFfi.MALFORMED_FIELD,
            (failure as MarmotKitException.MediaAttachmentRejected).kind,
        )
    }

    /** A blocked picture owner must be refused before even attempting to resolve the URL. */
    @Test
    fun blockedOwnerIsHeldBeforeAnImageRequest() =
        withMarmot { marmot, account ->
            val blocked = "79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
            marmot.blockUser(account.label, blocked)
            val failure =
                runCatching {
                    marmot.downloadProfileImage(account.label, blocked, "https://example.invalid/avatar.png", 1_024uL)
                }.exceptionOrNull()
            assertTrue("Block list must win before dialing", failure is MarmotKitException.HeldForBlockedAccount)
        }

    /** Only the local identity relay is exempted. Public image downloads still use production dial rules. */
    private fun withMarmot(block: suspend (Marmot, AccountSummaryFfi) -> Unit) =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            MarmotAndroid.initialize(context)
            val root = File(context.cacheDir, "profile-image-safety-${UUID.randomUUID()}").apply { mkdirs() }
            try {
                LoopbackNostrRelay().use { relay ->
                    val relays = listOf(relay.url)
                    val options =
                        MarmotOptions(
                            deployment = marmotDeploymentWhiteNoise(),
                            relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK,
                        )
                    Marmot.newWithConfiguration(root.absolutePath, relays, options).use { marmot ->
                        marmot.start()
                        block(marmot, marmot.createIdentity(relays, relays))
                    }
                }
            } finally {
                root.deleteRecursively()
            }
        }
}
