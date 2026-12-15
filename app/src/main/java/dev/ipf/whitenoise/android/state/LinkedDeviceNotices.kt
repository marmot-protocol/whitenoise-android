package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import dev.ipf.marmotkit.ChatHistoryImportFfi
import dev.ipf.marmotkit.ChatHistoryImportStateFfi
import dev.ipf.marmotkit.HistoryImportProvenanceFfi
import dev.ipf.marmotkit.LinkChatProgressFfi
import dev.ipf.marmotkit.LinkedDeviceFfi
import dev.ipf.marmotkit.LinkedDeviceStatusFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Remembers which linked-device notices the user put away: the chat list's "Missing older chats?" notice, once per
 * account and linked device slot, so linking this device again brings it back, and a chat's "Ready for linked
 * devices" banner, for [READY_BANNER_COOLDOWN_MS] per account and chat, so an admin who has not turned it on is
 * reminded later. It is presentation state only, and MDK's answers decide whether either notice applies at all.
 */
@Stable
internal class LinkedDeviceNotices(
    private val preferences: SharedPreferences,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val mutationLock = Any()

    // Bumped on every write so composables that read a dismissal are redrawn.
    private var revision by mutableIntStateOf(0)

    /**
     * Advances whenever this device allows linked devices in a chat, so a closed-chat count read elsewhere, which MDK
     * announces no event for, is read again.
     */
    var chatsOpened by mutableIntStateOf(0)
        private set

    /** Records that linked devices were allowed in at least one chat. */
    fun chatsOpened() {
        chatsOpened++
    }

    /** Whether the post-link notice was dismissed for [account] while this device held [slotIdHex]. */
    fun postLinkNoticeDismissed(
        account: String,
        slotIdHex: String,
    ): Boolean {
        revision
        return preferences.getBoolean(postLinkKey(account, slotIdHex), false)
    }

    /** Puts the post-link notice away for good for [account] and this device's [slotIdHex]. */
    fun dismissPostLinkNotice(
        account: String,
        slotIdHex: String,
    ) {
        preferences.edit { putBoolean(postLinkKey(account, slotIdHex), true) }
        revision++
    }

    /** Whether the ready banner for [groupIdHex] was dismissed for [account] less than the cooldown ago. */
    fun readyBannerCoolingDown(
        account: String,
        groupIdHex: String,
    ): Boolean {
        revision
        val until = preferences.getLong(readyKey(account, groupIdHex), 0L)
        return nowMs() < until
    }

    /** Hides the ready banner for [groupIdHex] for [READY_BANNER_COOLDOWN_MS]; Chat details keeps the action. */
    fun dismissReadyBanner(
        account: String,
        groupIdHex: String,
    ) {
        preferences.edit { putLong(readyKey(account, groupIdHex), nowMs() + READY_BANNER_COOLDOWN_MS) }
        revision++
    }

    /** Forgets every dismissal kept for [account], committed synchronously when the account leaves this device. */
    fun forgetAccount(account: String) {
        val target = account.lowercase()
        removeMatchingAccounts(throwOnCommitFailure = false) { it == target }
    }

    /** Durably forgets dismissals for every account [removeAccount] selects. */
    fun removeAccounts(removeAccount: (String) -> Boolean) {
        removeMatchingAccounts(throwOnCommitFailure = true, removeAccount = removeAccount)
    }

    private fun removeMatchingAccounts(
        throwOnCommitFailure: Boolean,
        removeAccount: (String) -> Boolean,
    ) {
        synchronized(mutationLock) {
            val keys =
                preferences.all.keys.filter { key ->
                    val body =
                        when {
                            key.startsWith(POST_LINK_PREFIX) -> key.removePrefix(POST_LINK_PREFIX)
                            key.startsWith(READY_PREFIX) -> key.removePrefix(READY_PREFIX)
                            else -> null
                        }
                    val account = body?.substringBeforeLast(SEPARATOR, "")?.takeIf(String::isNotEmpty)
                    account != null && removeAccount(account)
                }
            if (keys.isEmpty()) return
            val editor = preferences.edit()
            keys.forEach(editor::remove)
            val saved = editor.commit()
            if (!saved) {
                check(!throwOnCommitFailure) { "linked device notice cleanup not saved" }
                return
            }
            revision++
        }
    }

    /** The preference holding the post-link dismissal for [account] and [slotIdHex]. */
    private fun postLinkKey(
        account: String,
        slotIdHex: String,
    ) = POST_LINK_PREFIX + account.lowercase() + SEPARATOR + slotIdHex.lowercase()

    /** The preference holding the time the ready banner for [account] and [groupIdHex] may return. */
    private fun readyKey(
        account: String,
        groupIdHex: String,
    ) = READY_PREFIX + account.lowercase() + SEPARATOR + groupIdHex.lowercase()

    internal companion object {
        const val PREFERENCES_NAME = "whitenoise.linked_device_notices"

        /** How long a dismissed "Ready for linked devices" banner stays away: three days, as on iOS. */
        const val READY_BANNER_COOLDOWN_MS = 3L * 24 * 60 * 60 * 1000
        private const val POST_LINK_PREFIX = "post_link."
        private const val READY_PREFIX = "ready_until."
        private const val SEPARATOR = ":"

        @Volatile
        private var shared: Pair<Context, LinkedDeviceNotices>? = null

        /** The one store for the process, so the chat list, the chat and Settings see the same dismissals. */
        fun shared(context: Context): LinkedDeviceNotices {
            val app = context.applicationContext
            shared?.takeIf { it.first === app }?.second?.let { return it }
            return synchronized(this) {
                shared?.takeIf { it.first === app }?.second
                    ?: LinkedDeviceNotices(
                        app.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
                    ).also { shared = app to it }
            }
        }
    }
}

/** Forgets a wiped [account]'s link requests, linked-device notices, and offer/repair state. */
internal fun WhiteNoiseAppState.forgetDeviceLinkState(
    account: String,
    accountIdHex: String? = null,
) {
    deviceLinkRequests.forgetAccount(account)
    LinkedDeviceNotices.shared(appContext).forgetAccount(account)
    accountIdHex?.let { DeviceLinkOffers.shared(appContext).forgetAccount(it) }
}

/**
 * One of the account's own devices as a roster row shows it. Every field is MDK's; [lastActiveAtSeconds] is when a
 * heartbeat last showed the device running, which is an observation and never a claim that it is online now.
 */
internal data class LinkedDeviceRow(
    val slotIdHex: String,
    val isThisDevice: Boolean,
    val label: String,
    val client: String,
    val platform: String,
    val linkedAtSeconds: Long,
    val status: LinkedDeviceStatusFfi,
    val lastActiveAtSeconds: Long?,
    val inactive: Boolean,
    val removalPending: Boolean,
    val addToAllChats: Boolean = true,
    val bringHistory: Boolean = false,
    val keepWhileInactive: Boolean = false,
    /** The name of the device that linked this one, blank when that device has none, null when MDK names no linker. */
    val linkedByLabel: String? = null,
    val chatProgress: LinkChatProgressFfi? = null,
)

/**
 * The roster grouped for display: this device, the other devices newest link first, and the devices this user
 * removed here whose removal the device group has not taken yet.
 */
internal data class LinkedDeviceRoster(
    val thisDevice: LinkedDeviceRow?,
    val others: List<LinkedDeviceRow>,
    val removing: List<LinkedDeviceRow>,
) {
    /** Whether MDK listed no device at all, which is how an account that has not linked anything reads. */
    val isEmpty: Boolean
        get() = thisDevice == null && others.isEmpty() && removing.isEmpty()

    /** Whether the account has any device besides this one, removal pending or not. */
    val hasOtherDevices: Boolean
        get() = others.isNotEmpty() || removing.isNotEmpty()

    /** The row for [slotIdHex] as the roster now lists it, or null once the roster no longer does. */
    fun device(slotIdHex: String): LinkedDeviceRow? {
        val all = listOfNotNull(thisDevice) + others + removing
        return all.firstOrNull { it.slotIdHex == slotIdHex }
    }
}

/** Groups MDK's roster for display without adding, dropping or reinterpreting a device. */
internal fun linkedDeviceRoster(devices: List<LinkedDeviceFfi>): LinkedDeviceRoster {
    val labels = devices.associate { it.slotIdHex to it.label }
    val rows = devices.map { it.toRow(linkedByLabel = it.linkedBySlotIdHex?.let(labels::get)) }
    val siblings =
        rows
            .filterNot(LinkedDeviceRow::isThisDevice)
            .sortedWith(compareByDescending(LinkedDeviceRow::linkedAtSeconds).thenBy(LinkedDeviceRow::slotIdHex))
    return LinkedDeviceRoster(
        thisDevice = rows.firstOrNull(LinkedDeviceRow::isThisDevice),
        others = siblings.filterNot(LinkedDeviceRow::removalPending),
        removing = siblings.filter(LinkedDeviceRow::removalPending),
    )
}

private fun LinkedDeviceFfi.toRow(linkedByLabel: String?): LinkedDeviceRow =
    LinkedDeviceRow(
        slotIdHex = slotIdHex,
        isThisDevice = isThisDevice,
        label = label,
        client = client,
        platform = platform,
        linkedAtSeconds = linkedAt.toLong(),
        status = status,
        lastActiveAtSeconds = lastActiveAt?.toLong(),
        inactive = inactive,
        removalPending = removalPending,
        addToAllChats = addToAllChats,
        bringHistory = bringHistory,
        keepWhileInactive = keepWhileInactive,
        linkedByLabel = linkedByLabel,
    )

/** A slot shows progress only while it has a consistent count of outstanding chats. */
internal fun LinkChatProgressFfi.isJoiningChats(): Boolean = remaining > 0u && remaining <= total

/** Attach MDK’s current inventory to the matching slot on either end of the link. */
internal fun LinkedDeviceRoster.withChatProgress(progress: List<LinkChatProgressFfi>): LinkedDeviceRoster {
    if (progress.isEmpty()) return this
    val bySlot = progress.filter { it.isJoiningChats() }.associateBy { it.slotIdHex }

    fun row(device: LinkedDeviceRow) = device.copy(chatProgress = bySlot[device.slotIdHex])
    return LinkedDeviceRoster(thisDevice?.let(::row), others.map(::row), removing.map(::row))
}

/**
 * Mirrors MDK's list of chats whose history from another of the account's devices is arriving or has arrived. MDK
 * owns the transfer: this holder keeps no copy of the history, starts no download and has no retry timer. It
 * re-reads the list when MDK says it changed.
 */
@Stable
internal class ChatHistoryImports(
    private val accountRef: String,
    private val readImports: suspend (accountRef: String) -> List<ChatHistoryImportFfi>,
    private val owns: () -> Boolean = { true },
) {
    var byGroup by mutableStateOf<Map<String, ChatHistoryImportStateFfi>>(emptyMap())
        private set

    // Serializes read-and-publish so an older read can never replace a newer one.
    private val reads = Mutex()

    /** MDK's latest state for [groupIdHex], or null when the chat has no history import. */
    fun state(groupIdHex: String): ChatHistoryImportStateFfi? = byGroup[groupIdHex.lowercase()]

    /** Re-reads the list. A failed read keeps what is shown, and a read for a retired account is dropped. */
    suspend fun refresh() {
        reads.withLock {
            val imports = runCatchingCancellable { readImports(accountRef) }.getOrNull() ?: return
            if (owns()) byGroup = imports.associate { it.groupIdHex.lowercase() to it.state }
        }
    }

    /** Reads once, then re-reads whenever MDK reports this account's history imports changed. */
    suspend fun observe(nextEvent: suspend () -> MarmotEventFfi?) {
        refresh()
        runCatchingCancellable {
            while (true) {
                val event = nextEvent() ?: return
                if (event is MarmotEventFfi.ChatHistoryImportsChanged && event.accountLabel == accountRef) refresh()
            }
        }
    }
}

/** How far a chat's history transfer is, while it is still under way. A settled import has no transfer state. */
internal enum class ChatHistoryTransfer {
    Receiving,
    Retrying,
}

/**
 * The transfer under way for MDK's [state], or null when there is none or it has settled. Retrying is MDK's own
 * report that an attempt failed and will be made again; nothing here decides to retry.
 */
internal fun chatHistoryTransfer(state: ChatHistoryImportStateFfi?): ChatHistoryTransfer? =
    when (state) {
        is ChatHistoryImportStateFfi.Receiving ->
            if (state.retrying) ChatHistoryTransfer.Retrying else ChatHistoryTransfer.Receiving
        is ChatHistoryImportStateFfi.Imported, null -> null
    }

/** Where an imported row came from, as the timeline labels it. */
internal sealed interface ImportedHistorySource {
    /** One of the account's devices, by the name MDK now has for it. */
    data class Device(
        val label: String,
    ) : ImportedHistorySource

    /** One of the account's devices whose name MDK does not have: unnamed, no longer linked or not yet read. */
    data object AnotherDevice : ImportedHistorySource

    /** A backup. The archive's identity proves nothing about who wrote a message, so none is shown. */
    data object Backup : ImportedHistorySource
}

/**
 * The source of [record] when it arrived in imported history, or null for a row that arrived live. MDK's typed
 * provenance decides; the device name comes from the chat's current import [state] when it names the same device,
 * so a rename shows without re-reading rows, and otherwise from the row itself.
 */
internal fun importedHistorySource(
    record: TimelineMessageRecordFfi?,
    state: ChatHistoryImportStateFfi?,
): ImportedHistorySource? {
    val provenance = record?.historyImportProvenance
    if (provenance is HistoryImportProvenanceFfi.Backup) return ImportedHistorySource.Backup
    // The typed provenance names the device; the older sibling-only field is the fallback for rows without it.
    val typedSlot = (provenance as? HistoryImportProvenanceFfi.Device)?.deviceSlotIdHex
    val slot = typedSlot ?: record?.importedFrom?.deviceSlotIdHex
    return slot?.let { deviceSource(it, record?.importedFrom?.deviceLabel, state) }
}

/** The label for the device in [slot]: its current name from the chat's import [state], else the row's own. */
private fun deviceSource(
    slot: String,
    rowLabel: String?,
    state: ChatHistoryImportStateFfi?,
): ImportedHistorySource {
    val current = (state as? ChatHistoryImportStateFfi.Imported)?.from?.takeIf { it.deviceSlotIdHex == slot }
    val label = (current?.deviceLabel ?: rowLabel).orEmpty()
    return if (label.isBlank()) ImportedHistorySource.AnotherDevice else ImportedHistorySource.Device(label)
}

/**
 * The label to draw between [older] and [current]: the source of the imported rows that end at [older], when
 * [current] is live or came from somewhere else. Null inside a run from one source and between live rows, so the
 * label marks exactly where imported history gives way.
 */
internal fun importedHistoryBoundary(
    older: TimelineMessageRecordFfi?,
    current: TimelineMessageRecordFfi?,
    state: ChatHistoryImportStateFfi?,
): ImportedHistorySource? {
    val before = importedHistorySource(older, state)
    return before.takeIf { it != importedHistorySource(current, state) }
}
