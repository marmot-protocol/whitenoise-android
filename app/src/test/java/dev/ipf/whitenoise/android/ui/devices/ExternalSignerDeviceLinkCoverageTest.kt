package dev.ipf.whitenoise.android.ui.devices

import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.SignerOp
import dev.ipf.whitenoise.android.amber.SignerPermission
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.state.stateBAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An account that signs through an external signer app links devices like one whose key is held here (#4114): its
 * link requests are watched and answered, no linking code checks how the account signs, and an Amber login
 * pre-approves the seal every link message is wrapped in.
 */
class ExternalSignerDeviceLinkCoverageTest {
    /** Signed-in Amber and local-key profiles are watched for link requests; read-only and signed-out ones are not. */
    @Test
    fun externalSignerRequestsAreWatchedLikeLocalOnes() {
        val local = stateBAccount("local", "aa".repeat(32))
        val external = stateBAccount("amber", "bb".repeat(32)).copy(localSigning = false, externalSigning = true)
        val readOnly = stateBAccount("read-only", "cc".repeat(32)).copy(localSigning = false)
        val signedOut = external.copy(label = "signed-out", signedOut = true)

        assertEquals(listOf("local", "amber"), deviceLinkWatchedAccounts(listOf(local, external, readOnly, signedOut)))
    }

    /** A new Amber login asks for the kind 13 seal, so link messages need no extra Amber prompt. */
    @Test
    fun amberLoginPreApprovesTheLinkMessageSeal() {
        assertTrue(SignerPermission(SignerOp.SignEvent, SEAL_KIND) in Nip55.LOGIN_PERMISSIONS)
    }

    /** No linking source reads how the account signs to withhold linking. */
    @Test
    fun linkingCodeDoesNotGateOnHowTheAccountSigns() {
        val linking =
            mainSourceFile("ui/devices").listFiles().orEmpty().toList() +
                mainSourceFile("state").listFiles { file -> file.name.startsWith("DeviceLink") }.orEmpty()
        val gated =
            linking
                .filter { it.extension == "kt" }
                .filter { file -> GATES.any { it in file.readText() } }
                .map { it.name }
        assertEquals(emptyList<String>(), gated)
    }

    private companion object {
        const val SEAL_KIND = 13

        // signsExternally only chooses the "your signer app will ask" note, so it is the one allowed reader.
        val GATES = listOf("localSigning", "canLink", "DeviceLinkAvailability")
    }
}
