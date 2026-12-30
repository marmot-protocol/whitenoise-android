package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.InviteDeliveryStateFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

/** The kind of a gift-wrapped Welcome, the only event that carries an invitation to its recipient. */
internal const val WELCOME_KIND = 1059

/** The kind of a published KeyPackage. */
internal const val KEY_PACKAGE_KIND = 30443

private const val STATE_TIMEOUT_MS = 90_000L
private const val STATE_POLL_MS = 50L

/**
 * Private native stores for the invitation device tests, all on one loopback relay. Each [open] name is its own
 * device: the same name reopens the same store. Only generated accounts ever live here.
 */
internal class InviteDeliveryDeviceFixture(
    private val context: Context,
    name: String,
) {
    val root = File(context.cacheDir, "$name-${UUID.randomUUID()}")
    private val runtimes = mutableListOf<Marmot>()
    private val preferenceNames = mutableSetOf<String>()

    init {
        MarmotAndroid.initialize(context)
        check(root.mkdirs())
    }

    /** The private store of the device called [device]. */
    fun directory(device: String) = File(root, device)

    /** App preferences only [device] reads, so neither phone sees the other's selected account. */
    fun preferences(device: String): SharedPreferences =
        "${root.name}-$device".let { name ->
            preferenceNames += name
            context.getSharedPreferences(name, Context.MODE_PRIVATE)
        }

    /** Opens the store of [device] without starting it, so an app state can own the start. */
    suspend fun open(
        device: String,
        relay: LoopbackNostrRelay,
    ): Marmot =
        Marmot
            .newWithConfiguration(
                directory(device).path,
                listOf(relay.url),
                MarmotOptions(
                    relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                    deployment = marmotDeploymentWhiteNoise(),
                ),
            ).also { runtimes += it }

    /** Closes [native] now, so its device is offline until it is opened again. */
    suspend fun close(native: Marmot) {
        native.shutdownAndClose()
        runtimes -= native
    }

    /** Closes whatever is still open, then deletes only this fixture's own stores and preferences. */
    suspend fun release() {
        runtimes.forEach { native -> runCatching { native.shutdownAndClose() } }
        runtimes.clear()
        preferenceNames.forEach(context::deleteSharedPreferences)
        check(!root.exists() || root.deleteRecursively()) { "The fixture stores were not deleted" }
    }
}

/** Creates a generated identity whose KeyPackage and inbox live on [relay] alone. */
internal suspend fun Marmot.createFixtureAccount(relay: LoopbackNostrRelay): AccountSummaryFfi =
    listOf(relay.url).let { relays -> createIdentity(relays, relays) }

/** Polls [reached] until it holds, and fails with [state] when it never does, so a timeout names what was seen. */
internal suspend fun awaitInviteState(
    description: String,
    state: suspend () -> Any? = { null },
    reached: suspend () -> Boolean,
) {
    val began = SystemClock.elapsedRealtime()
    val settled =
        withTimeoutOrNull(STATE_TIMEOUT_MS) {
            while (!reached()) delay(STATE_POLL_MS)
            true
        }
    if (settled == null) {
        val waited = SystemClock.elapsedRealtime() - began
        throw AssertionError("$description did not happen in $waited ms, last state: ${state()}")
    }
}

/** Accepts the pending invitation to [group], retrying only MDK's definite refusal while its worker is busy. */
internal suspend fun Marmot.acceptPendingInvite(
    account: AccountSummaryFfi,
    group: String,
) {
    var accepted = false
    awaitInviteState("Accepting the invitation") {
        try {
            acceptGroupInvite(account.label, group)
            accepted = true
        } catch (_: MarmotKitException.AccountWorkerBusy) {
            // Nothing was admitted, so the same request is safe to repeat.
        }
        accepted
    }
}

/** MDK's own delivery state of the invitation [inviter] sent [recipient], or null when it holds no record. */
internal suspend fun Marmot.inviteDeliveryState(
    inviter: AccountSummaryFfi,
    group: String,
    recipient: AccountSummaryFfi,
): InviteDeliveryStateFfi? =
    inviteDeliveries(inviter.label, group)
        .firstOrNull { it.recipientHex.equals(recipient.accountIdHex, ignoreCase = true) }
        ?.state

/** Whether [account] itself holds an unanswered invitation to [group]. */
internal fun Marmot.hasPendingInvite(
    account: AccountSummaryFfi,
    group: String,
): Boolean = chatListRow(account.label, group)?.pendingConfirmation == true

/** The ids of the stored events of [kind] that [account] published. */
internal fun LoopbackNostrRelay.eventIdsBy(
    account: AccountSummaryFfi,
    kind: Int,
): Set<String> =
    recordedEvents(kind)
        .filter { it.getString("pubkey").equals(account.accountIdHex, ignoreCase = true) }
        .mapTo(mutableSetOf()) { it.getString("id") }

/** The ids of the stored gift wraps addressed to [account]. */
internal fun LoopbackNostrRelay.storedGiftWrapsFor(account: AccountSummaryFfi): Set<String> =
    recordedEvents(WELCOME_KIND)
        .filter { event ->
            val tags = event.getJSONArray("tags")
            (0 until tags.length()).map(tags::getJSONArray).any { tag ->
                tag.optString(0) == "p" && tag.optString(1).equals(account.accountIdHex, ignoreCase = true)
            }
        }.mapTo(mutableSetOf()) { it.getString("id") }
