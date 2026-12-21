package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.SecretStore
import dev.ipf.marmotkit.marmotDeploymentNeutral
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.io.path.createTempDirectory

@RunWith(AndroidJUnit4::class)
class AgentMessageTargetRelayDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /**
     * Checks both group peers receive exactly the expected native recipient tags for explicit, default, and multi-
     * agent sends.
     */
    @Test(timeout = 180_000L)
    fun explicitAgentMentionsOverrideTheSavedTargetInNativeTags() =
        runBlocking {
            MarmotAndroid.initialize(context)
            val root = createTempDirectory(context.cacheDir.toPath(), "agent-targeting-").toFile()
            val preferences = context.getSharedPreferences(root.name, Context.MODE_PRIVATE)
            try {
                LoopbackNostrRelay().use { relay ->
                    withTimeout(120_000L) {
                        val relays = listOf(relay.url)
                        withParticipant(root.resolve("viewer"), relays) { viewer ->
                            withParticipant(root.resolve("saved-agent"), relays) { saved ->
                                withParticipant(root.resolve("explicit-agent"), relays) { other ->
                                    verifyRecipientTags(viewer, saved, other, preferences)
                                }
                            }
                        }
                    }
                }
            } finally {
                val preferencesCleared = preferences.edit().clear().commit()
                val preferencesRemoved = context.deleteSharedPreferences(root.name)
                val nativeStoresRemoved = root.deleteRecursively()
                check(preferencesCleared && preferencesRemoved && nativeStoresRemoved)
            }
        }

    /** Sends through the mounted app composer and reads each resulting event from both recipients’ native stores. */
    private suspend fun verifyRecipientTags(
        viewer: Participant,
        saved: Participant,
        other: Participant,
        preferences: SharedPreferences,
    ) {
        val savedNpub = requireNotNull(viewer.native.npub(saved.id))
        val otherNpub = requireNotNull(viewer.native.npub(other.id))
        val peers = listOf(saved, other)
        val peerIds = peers.map { it.id }
        val group = viewer.native.createGroup(viewer.label, "Agent targeting", peerIds, null).requireCreatedGroupId()
        peers.forEach { it.awaitInvite(group) }
        val details = viewer.native.groupDetails(viewer.label, group)
        withContext(Dispatchers.Main.immediate) {
            val state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                    accounts = listOf(viewer.account),
                    activeAccountRef = viewer.label,
                    accountIdHexResolver = { viewer.id },
                    initialMarmotRuntime = AppMarmotRuntime(viewer.root.path, viewer.native),
                    preferences = preferences,
                )
            val controller = ConversationController(state, details.group, startOnConstruction = true)
            try {
                state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), viewer.label)
                state.knownAgentAccountsStore.rememberAll(viewer.label, peers.map { it.id })
                state.agentMessageTargetPreferences.updateTarget(viewer.label, group, saved.id)
                while (!controller.canSendMessages || !controller.hasVerifiedRoster()) delay(100L)
                assertEquals(saved.id, state.currentControllerTargetHex(controller))
                val cases =
                    listOf(
                        "@$otherNpub " to listOf(other.id),
                        "" to listOf(saved.id),
                        "@$savedNpub @$otherNpub " to peerIds,
                    )
                for ((prefix, recipients) in cases) {
                    val body = "Routing probe ${UUID.randomUUID()}"
                    assertTrue(state.sendConversationText(controller, prefix + body))
                    withContext(Dispatchers.IO) {
                        val atSaved = saved.awaitPrompt(group, viewer.id, body)
                        val atOther = other.awaitPrompt(group, viewer.id, body)
                        assertEquals(atSaved.messageIdHex, atOther.messageIdHex)
                        for (record in listOf(atSaved, atOther)) {
                            assertRecipientTags(record, recipients, prefix + body)
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    controller.closeLiveSubscriptionsForAccountTeardown(viewer.label)
                    controller.onCleared()
                    state.knownAgentAccountsStore.clearAccount(viewer.label)
                    val scopes = listOf(state.profileScope, state.mutationsScope, state.notificationScope)
                    val jobs = scopes.map { it.coroutineContext.job }
                    jobs.forEach { it.cancel() }
                    jobs.forEach { it.join() }
                }
            }
        }
    }

    /** Reads the native event tags without treating a delivered message as proof of recipient targeting. */
    private fun assertRecipientTags(
        record: AppMessageRecordFfi,
        recipients: List<String>,
        text: String,
    ) {
        val actual =
            record.tags
                .map { it.values }
                .filter { it.firstOrNull() == "p" }
                .map { it[1] }
        assertEquals("Recipients for $text", recipients.sorted(), actual.sorted())
    }

    /** Gives each participant its own native store and closes it even if the relay interaction is canceled. */
    private suspend fun withParticipant(
        root: File,
        relays: List<String>,
        run: suspend (Participant) -> Unit,
    ) {
        val native =
            Marmot.newWithConfiguration(
                root.path,
                relays,
                MarmotOptions(
                    relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK,
                    secretStore = MemorySecretStore(),
                    deployment = marmotDeploymentNeutral(),
                ),
            )
        try {
            native.start()
            run(Participant(root, native, native.createIdentity(relays, relays)))
        } finally {
            withContext(NonCancellable) { native.shutdownAndClose() }
        }
    }

    private class Participant(
        val root: File,
        val native: Marmot,
        val account: AccountSummaryFfi,
    ) {
        val label get() = account.label
        val id get() = account.accountIdHex

        /** Retries acceptance while the asynchronous loopback relay delivers the group invitation. */
        suspend fun awaitInvite(group: String) {
            while (true) {
                try {
                    native.acceptGroupInvite(label, group)
                    return
                } catch (_: MarmotKitException) {
                    delay(150L)
                }
            }
        }

        /** The suffix identifies the message even if routing prepends an unintended mention. */
        suspend fun awaitPrompt(
            group: String,
            sender: String,
            body: String,
        ): AppMessageRecordFfi {
            while (true) {
                native
                    .messages(label, group, null, listOf(MARMOT_CHAT_EVENT_KIND))
                    .singleOrNull { it.sender == sender && it.plaintext.endsWith(body) }
                    ?.let { return it }
                delay(100L)
            }
        }
    }

    /** Keeps generated relay credentials out of the platform keychain. */
    private class MemorySecretStore : SecretStore {
        private val keys = mutableMapOf<Pair<String, String>, String>()

        /** Checks whether this fixture created a key for the account label. */
        @Synchronized
        override fun hasSecretForLabel(label: String): Boolean = keys.keys.any { it.first == label }

        /** Checks whether this fixture created a key for the public account ID. */
        @Synchronized
        override fun hasSecretForAccountId(accountIdHex: String): Boolean = keys.keys.any { it.second == accountIdHex }

        /** Stores the generated key for this fixture account. */
        @Synchronized
        override fun writeSecret(
            label: String,
            accountIdHex: String,
            secretKeyHex: String,
        ) {
            keys[label to accountIdHex] = secretKeyHex
        }

        /** Reads the generated key for the requested account. */
        @Synchronized
        override fun loadSecret(
            label: String,
            accountIdHex: String,
        ): String {
            val key = label to accountIdHex
            return keys[key] ?: throw MarmotKitException.SecretNotFound("Generated relay credential missing")
        }

        /** Drops the key when the fixture removes its account. */
        @Synchronized
        override fun removeSecret(
            label: String,
            accountIdHex: String,
        ) {
            keys.remove(label to accountIdHex)
        }
    }
}
