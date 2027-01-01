package dev.ipf.whitenoise.android.core

import android.content.Context
import dev.ipf.marmotkit.AttachmentAcquisitionModeFfi
import dev.ipf.marmotkit.CursorPersistenceFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnosticStage
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Serializes root ownership while a cold preflight opens, reads, and closes its temporary client. */
internal object MarmotClientRootGate {
    private val mutex = Mutex()

    /** Foreground construction publishes its client before a waiting preflight checks for reuse. */
    suspend fun <T> withLease(block: suspend () -> T): T = mutex.withLock { block() }

    /** Bounded blocking lease for off-main pre-client policy reads with optional cancellation abort hook. */
    fun <T> withBlockingLease(
        timeoutMillis: Long,
        registerAbort: (((() -> Unit)?) -> Unit)? = null,
        block: () -> T,
    ): T? =
        try {
            runBlocking {
                val waiter = coroutineContext.job
                registerAbort?.invoke { waiter.cancel() }
                try {
                    withTimeoutOrNull(timeoutMillis) {
                        withLease { block() }
                    }
                } finally {
                    registerAbort?.invoke(null)
                }
            }
        } catch (_: CancellationException) {
            null
        }
}

class MarmotClient(
    context: Context,
    relayUrls: List<String> = bootstrapRelays,
) {
    init {
        StartupDiagnostics.measure(StartupDiagnosticStage.NATIVE_INITIALIZE) {
            MarmotAndroid.initialize(context.applicationContext)
        }
    }

    val rootPath: String =
        File(context.filesDir, ROOT_DIRECTORY)
            .apply { mkdirs() }
            .absolutePath

    /** The process runtime. MDK opens it with device groups, which the foreground and the cold worker share. */
    @Suppress("MissingUseCall") // AppMarmotRuntime takes ownership of the native client.
    val marmot: Marmot =
        StartupDiagnostics.measure(StartupDiagnosticStage.NATIVE_CONSTRUCT) {
            Marmot.newWithConfiguration(
                rootPath = rootPath,
                relayUrls = relayUrls,
                options =
                    MarmotOptions(
                        deployment = marmotDeploymentWhiteNoise(),
                        clientName = CLIENT_NAME,
                        devicePlatform = "Android",
                        cursorPersistence = CursorPersistenceFfi.ADVANCE,
                        attachmentAcquisitionMode = AttachmentAcquisitionModeFfi.HOST_MANAGED,
                        moderationReportConfig = moderationReportConfig(),
                    ),
            )
        }

    companion object {
        private const val CLIENT_NAME = "whitenoise"

        /** The runtime's directory under `filesDir`; absent on a new install and after Clear storage. */
        const val ROOT_DIRECTORY = "Marmot"

        val bootstrapRelays =
            listOf(
                "wss://relay.us.whitenoise.chat",
                "wss://relay.eu.whitenoise.chat",
            )

        // Existing identities may never have published to our messaging relays.
        val discoveryRelays =
            bootstrapRelays +
                listOf(
                    "wss://purplepag.es",
                    "wss://relay.vertexlab.io",
                    "wss://nos.lol",
                    "wss://relay.ditto.pub",
                    "wss://relay.primal.net",
                )

        /**
         * General-purpose relays added to new accounts' NIP-65 (kind 10002) lists. White Noise
         * relays accept only the event kinds White Noise needs, so other Nostr clients need these
         * to publish and read the account's other events.
         */
        val generalPurposeRelays =
            listOf(
                "wss://nos.lol",
                "wss://relay.primal.net",
                "wss://whitenoise.nostrdev.com",
            )

        /** NIP-65 defaults for new accounts and onboarding relay repairs; the inbox list keeps [bootstrapRelays]. */
        val accountRelays = bootstrapRelays + generalPurposeRelays
    }
}
