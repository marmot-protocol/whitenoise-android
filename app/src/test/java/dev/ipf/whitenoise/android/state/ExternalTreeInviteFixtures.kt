package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ExternalTreeInviteAcceptOutcomeFfi
import dev.ipf.marmotkit.ExternalTreeInviteHostFfi
import dev.ipf.marmotkit.PendingExternalTreeInviteFfi

/** Shared native-free inputs for consent holder regression tests. */
internal object ExternalTreeInviteFixtures {
    /** Creates a native-free owner whose callbacks expose the tested account, action and lifetime boundaries. */
    fun owner(
        read: suspend () -> List<PendingExternalTreeInviteFfi>,
        accept: suspend (String, String) -> ExternalTreeInviteAcceptOutcomeFfi = { _, _ ->
            ExternalTreeInviteAcceptOutcomeFfi.AlreadyProcessed
        },
        decline: suspend (String, String) -> Boolean = { _, _ -> true },
        report: (ExternalTreeInviteAction, Throwable) -> Unit = { _, _ -> },
        accountSelection: () -> Long = { 0L },
        ownsAccount: () -> Boolean = { true },
    ) = PendingExternalTreeInvites(
        accountRef = ACCOUNT,
        readInvites = { read() },
        acceptInvite = accept,
        declineInvite = decline,
        accountSelection = accountSelection,
        ownsAccount = ownsAccount,
        reportFailure = report,
    )

    const val ACCOUNT = "alice"
    val INVITE =
        PendingExternalTreeInviteFfi(
            deliveryIdHex = "a".repeat(64),
            transportSenderHex = "b".repeat(64),
            unverifiedGroupIdHex = "c".repeat(64),
            unverifiedGroupName = "Book club",
            unverifiedGroupDescription = null,
            externalHosts =
                listOf(ExternalTreeInviteHostFfi(ascii = "blossom.example", unicode = "blossom.example")),
            blobSize = 2_000_000u,
            receivedAt = 1_790_000_000uL,
            availableUntil = 1_790_600_000uL,
        )
    val SECOND = INVITE.copy(deliveryIdHex = "d".repeat(64), transportSenderHex = null, unverifiedGroupName = null)
}
