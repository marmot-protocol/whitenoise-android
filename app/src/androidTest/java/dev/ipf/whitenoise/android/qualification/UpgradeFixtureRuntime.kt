package dev.ipf.whitenoise.android.qualification

import android.content.Context
import dev.ipf.marmotkit.AttachmentAcquisitionModeFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import java.io.File

/**
 * Both published generations use the same deployment; only this isolated fixture permits loopback services.
 * A phase that creates a group while public servers are blocked passes [blobPort] to upload its invite tree there.
 */
internal fun upgradeFixtureRuntime(
    context: Context,
    root: File,
    relay: String,
    blobPort: String? = null,
): Marmot {
    MarmotAndroid.initialize(context)
    val shipped = marmotDeploymentWhiteNoise()
    return Marmot.newWithConfiguration(
        root.absolutePath,
        listOf(relay),
        MarmotOptions(
            deployment =
                blobPort?.let { shipped.copy(newGroupMediaEndpoints = listOf("http://127.0.0.1:$it")) } ?: shipped,
            relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
            attachmentAcquisitionMode = AttachmentAcquisitionModeFfi.HOST_MANAGED,
        ),
    )
}
