package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.io.path.createTempDirectory

/** Publishes an agent item, optionally naming the request that it settles. */
internal suspend fun AgentRelayGroup.publishAgentItem(
    item: String,
    state: String,
    sequence: Int,
    fields: String,
    settledRequest: String? = null,
    threadRoot: String? = null,
    harness: String = "claude-code",
) = agentRuntime.sendCustomEvent(
    agent.label,
    group,
    AgentItemReader.ITEM_KIND,
    buildList {
        add(listOf("v", "1"))
        add(listOf("state", state))
        add(listOf("title", item))
        add(listOf("harness", harness))
        add(listOf("item_id", item))
        add(listOf("session", "model-session"))
        add(listOf("seq", sequence.toString()))
        add(listOf("fields", fields))
        settledRequest?.let { add(listOf("settles", it)) }
        threadRoot?.let {
            for (tag in listOf("E", "e")) add(listOf(tag, it, "", agent.accountIdHex))
            for (tag in listOf("K", "k")) add(listOf(tag, AgentItemReader.ITEM_KIND.toString()))
            for (tag in listOf("P", "p")) add(listOf(tag, agent.accountIdHex))
        }
    },
    "",
)

/** Waits until the native store used by model admission can read the agent's exact item. */
internal suspend fun AgentRelayGroup.awaitReceivedAgentItem(messageId: String) {
    val kinds = listOf(AgentItemReader.ITEM_KIND)
    while (viewerRuntime.messages(viewer.label, group, 10u, kinds).none { it.messageIdHex == messageId }) {
        delay(100L)
    }
}

/** Creates disposable native runtimes and a real isolated MLS group for both relay scenarios. */
internal suspend fun withAgentGroup(
    groupName: String,
    run: suspend (AgentRelayGroup) -> Unit,
) {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    MarmotAndroid.initialize(context)
    val root = context.cacheDir.resolve("agent-activity").apply { mkdirs() }
    val fixture = createTempDirectory(root.toPath()).toFile()
    var canDeleteStore = true
    val outcome =
        runCatching {
            LoopbackNostrRelay().use { relay ->
                runtime(fixture, "viewer", relay).withShutdown({ canDeleteStore = false }) { viewerRuntime ->
                    runtime(fixture, "agent", relay).withShutdown({ canDeleteStore = false }) { agentRuntime ->
                        val deadlineMs = SystemClock.elapsedRealtime() + FIXTURE_TIMEOUT_MS
                        withTimeout(FIXTURE_TIMEOUT_MS) {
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
                            run(
                                AgentRelayGroup(
                                    viewerRuntime = viewerRuntime,
                                    agentRuntime = agentRuntime,
                                    viewer = viewer,
                                    agent = agent,
                                    group = group,
                                    viewerStore = viewerStore,
                                    deadlineMs = deadlineMs,
                                ),
                            )
                        }
                    }
                }
            }
        }
    val deletion =
        runCatching {
            if (canDeleteStore && !fixture.deleteRecursively()) {
                throw AssertionError("Could not delete the closed agent fixture stores")
            }
        }
    outcome.onFailure { primary -> deletion.exceptionOrNull()?.let(primary::addSuppressed) }.getOrThrow()
    deletion.getOrThrow()
}

/** Both runtimes must acknowledge shutdown before their storage can be removed. */
private suspend fun Marmot.withShutdown(
    onCloseFailure: () -> Unit,
    use: suspend (Marmot) -> Unit,
) {
    val outcome = runCatching { use(this) }
    val shutdown = runCatching { withContext(NonCancellable) { shutdownAndClose() } }
    shutdown.onFailure { onCloseFailure() }
    outcome.onFailure { primary -> shutdown.exceptionOrNull()?.let(primary::addSuppressed) }.getOrThrow()
    shutdown.getOrThrow()
}

internal class AgentRelayGroup(
    val viewerRuntime: Marmot,
    val agentRuntime: Marmot,
    val viewer: AccountSummaryFfi,
    val agent: AccountSummaryFfi,
    val group: String,
    val viewerStore: File,
    val deadlineMs: Long,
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
private suspend fun awaitInvite(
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

private const val FIXTURE_TIMEOUT_MS = 120_000L
