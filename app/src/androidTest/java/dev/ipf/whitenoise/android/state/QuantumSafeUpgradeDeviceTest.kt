package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.MdkAdoptionDeviceAcceptance
import dev.ipf.whitenoise.android.ui.group.ChatEncryptionStatus
import dev.ipf.whitenoise.android.ui.group.formatMlsRequiredComponent
import dev.ipf.whitenoise.android.ui.group.resolveChatEncryptionStatus
import dev.ipf.whitenoise.android.ui.settings.KeyPackageKind
import dev.ipf.whitenoise.android.ui.settings.buildKeyPackagesPresentation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Verifies real MarmotKit quantum-safe readiness, the encryption status of a freshly created chat,
 * loopback-relay KeyPackage slot deduplication, MLS required-component decoding, and simulated on-device
 * chat upgrade migration
 * (release bindings cannot force ReInit, so [verifyChatUpgradeOnDevice] exercises the Android
 * store/channel/shortcut migration against a real joined group).
 */
@MdkAdoptionDeviceAcceptance
@RunWith(AndroidJUnit4::class)
class QuantumSafeUpgradeDeviceTest {
    /** Confirms `deviceSecurityStatus` publishes an operated `0x0020` slot and deduplicates it from relay inventory. */
    @Test
    fun deviceSecurityStatusPublishesQuantumSafeSlotAndDeduplicatesLoopbackInventory() =
        runBlocking {
            withParticipants { alice, _, relayUrl ->
                val status = awaitQuantumSafeReady(alice.state)
                val pqSlot = status.keyPackageSlots.first { QuantumSafeReadiness.isOperatedQuantumSafe(it.ciphersuite) }
                assertTrue(pqSlot.published)
                assertFalse(pqSlot.accountPqKeyHashHex.isNullOrBlank())
                val pqEventId = requireNotNull(pqSlot.eventIdHex?.takeIf(String::isNotBlank))

                val inventory = alice.native.refreshAccountKeyPackages(alice.account.label, listOf(relayUrl))
                assertTrue(
                    "loopback relay inventory must contain the published PQ key package before checking exclusion",
                    inventory.any { it.record.eventIdHex.equals(pqEventId, ignoreCase = true) },
                )

                val presentation = buildKeyPackagesPresentation(inventory, status)
                assertTrue(presentation.hasCurrentSlots)
                assertEquals(KeyPackageKind.QUANTUM_SAFE, presentation.currentSlots.first().kind)
                assertTrue(presentation.currentSlots.any { it.kind == KeyPackageKind.CLASSICAL })
                assertTrue(
                    presentation.otherPublished.none {
                        it.record.eventIdHex.equals(pqEventId, ignoreCase = true)
                    },
                )
            }
        }

    /**
     * Confirms live MLS state formats cleanly, a chat created between two upgraded accounts reports post-quantum
     * encryption without the ReInit component and shows the badge, and device migration succeeds.
     */
    @Test
    fun liveGroupResolvesMlsComponentsAndSimulatedUpgradeCarriesDeviceState() =
        runBlocking {
            withParticipants { alice, bob, _ ->
                awaitQuantumSafeReady(alice.state)
                awaitQuantumSafeReady(bob.state)

                val bobNpub = requireNotNull(alice.native.npub(bob.account.accountIdHex))
                val group = retryWhileWorkerBusy { alice.state.createProfileChatGroup(bobNpub) }
                bob.acceptWelcome(group)

                val mlsState = alice.native.groupMlsState(alice.account.label, group)
                assertTrue(mlsState.requiredAppComponents.isNotEmpty())
                mlsState.requiredAppComponents.forEach { componentId ->
                    val display = formatMlsRequiredComponent(componentId, unknownLabel = "Unknown")
                    assertTrue(display.hexId.matches(Regex("0x[0-9a-f]{4}")))
                }

                val joined = alice.native.groupDetails(alice.account.label, group).group
                assertEquals(GroupEncryptionStatusFfi.POST_QUANTUM, mlsState.encryptionStatus)
                assertFalse(
                    "a freshly founded chat is quantum-safe without being an upgrade successor",
                    mlsState.requiredAppComponents.contains(GROUP_REINIT_COMPONENT_ID),
                )
                assertEquals(
                    ChatEncryptionStatus.QUANTUM_SAFE,
                    resolveChatEncryptionStatus(joined, isSelfMember = true, mlsState = mlsState),
                )

                verifyChatUpgradeOnDevice(alice.state, joined)
                verifyFirstNotificationAfterChatUpgrade(bob.state, group) {
                    retryWhileWorkerBusy {
                        alice.native.sendText(alice.account.label, group, "quantum-safe upgrade check")
                    }
                }
            }
        }

    /** Polls real native `deviceSecurityStatus` until the operated `0x0020` slot publishes on loopback. */
    private suspend fun awaitQuantumSafeReady(state: WhiteNoiseAppState) =
        withTimeout(READY_TIMEOUT_MS) {
            while (true) {
                val status = state.fetchDeviceSecurityStatus()
                if (status != null && QuantumSafeReadiness.isReady(status)) return@withTimeout status
                delay(POLL_DELAY_MS)
            }
            error("unreachable")
        }

    /** Boots two isolated native accounts against one loopback relay and tears both down cleanly. */
    private suspend fun withParticipants(test: suspend (Participant, Participant, String) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MarmotAndroid.initialize(context)
        val root = File(context.cacheDir, "quantum-safe-${UUID.randomUUID()}")
        check(root.mkdirs())
        try {
            LoopbackNostrRelay().use { relay ->
                withTimeout(TEST_TIMEOUT_MS) {
                    withParticipant(context, File(root, "alice"), relay.url) { alice ->
                        withParticipant(context, File(root, "bob"), relay.url) { bob ->
                            test(alice, bob, relay.url)
                        }
                    }
                }
            }
        } finally {
            check(root.deleteRecursively())
        }
    }

    /** Creates one isolated native account + production [WhiteNoiseAppState] and closes it under [NonCancellable]. */
    private suspend fun withParticipant(
        context: Context,
        root: File,
        relayUrl: String,
        test: suspend (Participant) -> Unit,
    ) {
        val relays = listOf(relayUrl)
        val native =
            Marmot.newWithConfiguration(
                root.path,
                relays,
                MarmotOptions(
                    relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                    deployment = marmotDeploymentWhiteNoise(),
                ),
            )
        val preferenceName = "${root.parentFile?.name}-${root.name}"
        var state: WhiteNoiseAppState? = null
        try {
            native.start()
            val account = native.createIdentity(relays, relays)
            state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore(NoOpDraftPersistence),
                    accounts = listOf(account),
                    activeAccountRef = account.label,
                    accountIdHexResolver = { account.accountIdHex },
                    initialMarmotRuntime = AppMarmotRuntime(root.path, native),
                    preferences = context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE),
                )
            test(Participant(native, account, state))
        } finally {
            withContext(NonCancellable) {
                state?.mutationsScope?.cancel()
                try {
                    native.shutdownAndClose()
                } finally {
                    context.deleteSharedPreferences(preferenceName)
                }
            }
        }
    }

    /** Retries typed worker contention while background catch-up finishes. */
    private suspend fun <T> retryWhileWorkerBusy(block: suspend () -> T): T {
        repeat(BUSY_RETRIES) {
            try {
                return block()
            } catch (busy: MarmotKitException) {
                if (!isTypedMutationContention(busy)) throw busy
                delay(BUSY_RETRY_DELAY_MS)
            }
        }
        return block()
    }

    private inner class Participant(
        val native: Marmot,
        val account: AccountSummaryFfi,
        val state: WhiteNoiseAppState,
    ) {
        /** Waits for the founding Welcome to appear and accepts it. */
        suspend fun acceptWelcome(group: String) {
            withTimeout(WELCOME_TIMEOUT_MS) {
                while (native.chatListRow(account.label, group) == null) delay(POLL_DELAY_MS)
            }
            retryWhileWorkerBusy { native.acceptGroupInvite(account.label, group) }
        }
    }

    private companion object {
        const val TEST_TIMEOUT_MS = 90_000L
        const val READY_TIMEOUT_MS = 30_000L
        const val WELCOME_TIMEOUT_MS = 30_000L
        const val POLL_DELAY_MS = 100L
        const val BUSY_RETRIES = 20
        const val BUSY_RETRY_DELAY_MS = 250L

        /** MLS `GroupReInitOriginV1`, which only an upgrade successor requires. */
        const val GROUP_REINIT_COMPONENT_ID: UShort = 0x8010u
    }
}
