package dev.ipf.whitenoise.android.ui.devices

import dev.ipf.marmotkit.DeviceLinkEmojiFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.LinkedDeviceFfi
import dev.ipf.marmotkit.LinkedDeviceStatusFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.state.DeviceLinkChoices
import dev.ipf.whitenoise.android.state.DeviceLinkNative
import dev.ipf.whitenoise.android.state.LinkedDeviceRoster
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.state.LinkedDeviceRow

/** 12 November 2026 12:00 UTC, so the same calendar day renders in every nearby time zone. */
internal const val FIXTURE_LINKED_AT = 1_794_484_800L

/** A roster row with only the fields a test cares about set away from their defaults. */
@Suppress("LongParameterList") // Mirrors the row so each test names what it varies.
internal fun fixtureDevice(
    slot: String,
    label: String = "",
    isThisDevice: Boolean = false,
    client: String = "White Noise",
    platform: String = "Android",
    status: LinkedDeviceStatusFfi = LinkedDeviceStatusFfi.ACTIVE,
    lastActiveAtSeconds: Long? = null,
    inactive: Boolean = false,
    removalPending: Boolean = false,
    linkedByLabel: String? = null,
) = LinkedDeviceRow(
    slotIdHex = slot,
    isThisDevice = isThisDevice,
    label = label,
    client = client,
    platform = platform,
    linkedAtSeconds = FIXTURE_LINKED_AT,
    status = status,
    lastActiveAtSeconds = lastActiveAtSeconds,
    inactive = inactive,
    removalPending = removalPending,
    linkedByLabel = linkedByLabel,
)

/** This device, three siblings of different platforms and states, and one pending removal. */
internal fun fixtureRoster() =
    LinkedDeviceRoster(
        thisDevice = fixtureDevice("self", label = "Pixel", isThisDevice = true),
        others =
            listOf(
                fixtureDevice("tablet", label = "Tablet", lastActiveAtSeconds = FIXTURE_LINKED_AT + 3_600),
                fixtureDevice("laptop", label = "Laptop", platform = "macOS"),
                fixtureDevice("desk", platform = "Desktop", status = LinkedDeviceStatusFfi.INACTIVE, inactive = true),
            ),
        removing = listOf(fixtureDevice("old", label = "Old phone", removalPending = true)),
    )

/** A loaded state showing [fixtureRoster]. */
internal fun fixtureRosterState() = LinkedDeviceRosterState(roster = fixtureRoster())

/** Seven emoji with their descriptions, as MDK supplies a comparison code. */
internal fun fixtureCode(): List<DeviceLinkEmojiFfi> =
    listOf(
        "🦊" to "fox",
        "🌵" to "cactus",
        "🚲" to "bicycle",
        "🎈" to "balloon",
        "🍋" to "lemon",
        "⚓" to "anchor",
        "🔔" to "bell",
    ).map { (emoji, description) -> DeviceLinkEmojiFfi(emoji, description) }

/** MDK's seven longest emoji names, which test the code's cells at large text sizes. */
internal fun longestNameCode(): List<DeviceLinkEmojiFfi> =
    listOf(
        "\uD83C\uDF53" to "Strawberry",
        "\uD83D\uDCA1" to "Light Bulb",
        "\uD83C\uDFA7" to "Headphones",
        "\uD83D\uDC4D" to "Thumbs Up",
        "\u260E\uFE0F" to "Telephone",
        "\uD83D\uDCCE" to "Paperclip",
        "\u231B" to "Hourglass",
    ).map { (emoji, description) -> DeviceLinkEmojiFfi(emoji, description) }

/** An unrecognized sign-in waiting for an answer in [slot]. */
internal fun signIn(
    slot: String,
    beforeThisDevice: Boolean = false,
) = UnrecognizedSignInFfi(
    slotIdHex = slot,
    client = "White Noise",
    appearedAt = FIXTURE_LINKED_AT.toULong(),
    lastSeenAt = FIXTURE_LINKED_AT.toULong() + 3_600u,
    beforeThisDevice = beforeThisDevice,
    signedIn = true,
    state = UnrecognizedSignInStateFfi.PROMPT,
    linkedBySlotIdHex = null,
    previouslyLinkedHere = false,
    otherPqKey = false,
)

/** MDK's description of one of the account's devices, for a native fake's roster. */
internal fun ffiLinkedDevice(
    slot: String,
    isThisDevice: Boolean,
) = LinkedDeviceFfi(
    slotIdHex = slot,
    isThisDevice = isThisDevice,
    label = if (isThisDevice) "Pixel" else "Tablet",
    client = "White Noise",
    platform = "Android",
    linkedAt = 1u,
    linkedBySlotIdHex = null,
    status = LinkedDeviceStatusFfi.ACTIVE,
    addToAllChats = true,
    bringHistory = true,
    keepWhileInactive = false,
    lastActiveAt = null,
    inactive = false,
    removalPending = false,
)

/**
 * A linking native that answers every read and command with the [snapshot] a test sets, and counts starts. While
 * [readFailure] is set, every link read fails with it.
 */
internal class ScriptedDeviceLinkNative : DeviceLinkNative {
    var startCalls = 0
    var snapshot = DeviceLinkSnapshotFfi(null, emptyList(), emptyList(), false)
    var devices = listOf(ffiLinkedDevice("self", isThisDevice = true))
    var readFailure: Throwable? = null

    /** Reads the scripted [snapshot], or fails with [readFailure] while it is set. */
    override suspend fun deviceLinkSnapshot(accountRef: String) = readFailure?.let { throw it } ?: snapshot

    /** Reads the scripted roster. */
    override suspend fun linkedDevices(accountRef: String) = devices

    /** Counts the start, then answers with [snapshot]. */
    override suspend fun startDeviceLink(accountRef: String): DeviceLinkSnapshotFfi {
        startCalls++
        return snapshot
    }

    /** Confirms nothing and answers with [snapshot]. */
    override suspend fun confirmDeviceLinkMatch(accountRef: String) = snapshot

    /** Reports nothing and answers with [snapshot]. */
    override suspend fun reportDeviceLinkMismatch(accountRef: String) = snapshot

    /** Leaves [snapshot] as the test set it, so a test decides what a cancel leaves behind. */
    override suspend fun cancelDeviceLink(accountRef: String) = snapshot

    /** Approves nothing and answers with [snapshot]. */
    override suspend fun linkDevice(
        accountRef: String,
        promptId: String,
        choices: DeviceLinkChoices,
    ) = snapshot

    /** Declines nothing and answers with [snapshot]. */
    override suspend fun declineDeviceLink(
        accountRef: String,
        promptId: String,
    ) = snapshot

    /** Reports nothing and answers with [snapshot]. */
    override suspend fun reportDeviceLinkPromptMismatch(
        accountRef: String,
        promptId: String,
    ) = snapshot

    /** Dismisses nothing and answers with [snapshot]. */
    override suspend fun dismissDeviceGroupMoveSibling(
        accountRef: String,
        moveId: String,
        slotIdHex: String,
    ) = snapshot
}
