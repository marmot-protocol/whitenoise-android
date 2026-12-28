package dev.ipf.whitenoise.android.state

import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.io.path.createTempDirectory

// Without a published query limit MDK can hold a new member's live messages behind history it cannot prove.
private const val DEPLOYED_RELAY_LIMIT = 500

/** Creates disposable native runtimes and a real isolated MLS group for the relay scenarios. */
internal suspend fun withAgentGroup(
    groupName: String,
    run: suspend (AgentRelayGroup) -> Unit,
) {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    MarmotAndroid.initialize(context)
    val root = context.cacheDir.resolve("agent-activity").apply { mkdirs() }
    val fixture = createTempDirectory(root.toPath()).toFile()
    try {
        LoopbackNostrRelay(advertisedMaxLimit = DEPLOYED_RELAY_LIMIT).use { relay ->
            val viewerRuntime = runtime(fixture, "viewer", relay)
            try {
                val agentRuntime = runtime(fixture, "agent", relay)
                try {
                    withTimeout(120_000L) {
                        viewerRuntime.start()
                        agentRuntime.start()
                        val relays = listOf(relay.url)
                        val viewer = viewerRuntime.createIdentity(relays, relays)
                        val agent = agentRuntime.createIdentity(relays, relays)
                        val created =
                            viewerRuntime.createGroup(viewer.label, groupName, listOf(agent.accountIdHex), null)
                        val group = created.requireCreatedGroupId()
                        awaitInvite(agentRuntime, agent.label, group)
                        val viewerStore = File(fixture, "viewer")
                        run(AgentRelayGroup(viewerRuntime, agentRuntime, viewer, agent, group, viewerStore))
                    }
                } finally {
                    agentRuntime.shutdownAndClose()
                }
            } finally {
                viewerRuntime.shutdownAndClose()
            }
        }
    } finally {
        check(fixture.deleteRecursively())
    }
}

internal class AgentRelayGroup(
    val viewerRuntime: Marmot,
    val agentRuntime: Marmot,
    val viewer: AccountSummaryFfi,
    val agent: AccountSummaryFfi,
    val group: String,
    val viewerStore: File,
) {
    /** Binds the production app state to the disposable viewer's native runtime. */
    fun newAppState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = InstrumentationRegistry.getInstrumentation().targetContext,
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accounts = listOf(viewer),
            activeAccountRef = viewer.label,
            accountIdHexResolver = { viewer.accountIdHex },
            initialMarmotRuntime = AppMarmotRuntime(viewerStore.path, viewerRuntime),
        )
}

/** Retries accepting the group invite until it has arrived. */
internal suspend fun awaitInvite(
    native: Marmot,
    account: String,
    group: String,
) {
    while (true) {
        try {
            native.acceptGroupInvite(account, group)
            return
        } catch (_: MarmotKitException) {
            delay(150)
        }
    }
}

/** Creates a MarmotKit runtime in its own directory that allows the loopback relay. */
private suspend fun runtime(
    root: File,
    name: String,
    relay: LoopbackNostrRelay,
): Marmot =
    Marmot.newWithConfiguration(
        File(root, name).path,
        listOf(relay.url),
        MarmotOptions(
            relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
            deployment = marmotDeploymentWhiteNoise(),
        ),
    )
