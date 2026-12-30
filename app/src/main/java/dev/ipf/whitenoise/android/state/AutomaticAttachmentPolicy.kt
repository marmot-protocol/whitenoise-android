package dev.ipf.whitenoise.android.state

import androidx.work.NetworkType

/**
 * Whether the receiving account is loaded locally, and signed in, when an automatic-download decision is made.
 * [Unknown] means a loaded account list lacks it, and [Unloaded] that no account list has loaded yet.
 */
internal enum class AutomaticPolicyAccount {
    SignedIn,
    SignedOut,
    Unknown,
    Unloaded,
}

/**
 * Why automatic work for one attachment type cannot run right now. Only [Network] and [AccountsUnloaded] can clear
 * without the user acting, so they are the holds durable work waits out instead of finishing. [waits] is that rule.
 */
internal enum class AutomaticAttachmentHold(
    val reason: String,
) {
    Paused("paused"),
    SignedOut("signed_out"),
    UnknownAccount("unknown_account"),
    AccountsUnloaded("accounts_unloaded"),
    Disabled("disabled"),
    Network("network"),
    SystemSaver("system_saver"),
    PendingInvite("pending_invite"),
    GroupUnavailable("group_unavailable"),
    BlockedSender("blocked_sender"),
    BlockStateUnavailable("block_state_unavailable"),
    UntrustedSender("untrusted_sender"),
    TrustPolicyUnavailable("trust_policy_unavailable"),
    ;

    /**
     * Saver and network holds can outlast any retry limit. For automatic work with a known type, a saver
     * or a network constraint other than UNMETERED gets a successor with a fixed five-minute delay.
     * A permission refresh clears that delay as soon as the route is allowed, even on the same network.
     * Unmetered-only network waits rely on the WorkManager constraint and ordinary retry backoff.
     * An unloaded account list also waits so a cold start cannot permanently drop the download.
     */
    val waits: Boolean
        get() = this == Network || this == SystemSaver || this == AccountsUnloaded
}

/**
 * One account's automatic-download inputs at one instant (#3308). [allowedNow] evaluates them exactly as the
 * native permission is evaluated, and the rest derives what receipt scheduling may queue and where it may run.
 */
internal data class AutomaticAttachmentPolicy(
    val account: AutomaticPolicyAccount,
    val paused: Boolean,
    val matrix: MediaAutoDownloadMatrix,
    val networks: Set<MediaAutoDownloadNetwork>,
    val validatedInternet: Boolean,
    val systemSaverRestricted: Boolean = false,
) {
    /** The types the native permission allows on the live network: none unless the account is loaded and signed in. */
    fun allowedNow(): Set<MediaAutoDownloadType> {
        if (account != AutomaticPolicyAccount.SignedIn) return emptySet()
        val permission = matrix.nativePermission(networks, validatedInternet, paused, systemSaverRestricted)
        return buildSet {
            if (permission.images) add(MediaAutoDownloadType.Image)
            if (permission.videos) add(MediaAutoDownloadType.Video)
            if (permission.audio) add(MediaAutoDownloadType.Audio)
            if (permission.files) add(MediaAutoDownloadType.Document)
        }
    }

    /** Why [type] cannot download automatically now, or null when it can. */
    fun hold(type: MediaAutoDownloadType): AutomaticAttachmentHold? =
        accountHold() ?: when {
            !enabledOnAnyNetwork(type) -> AutomaticAttachmentHold.Disabled
            systemSaverRestricted -> AutomaticAttachmentHold.SystemSaver
            type !in allowedNow() -> AutomaticAttachmentHold.Network
            else -> null
        }

    /**
     * A hold that applies to every type, decided before durable work looks its attachment up: a signed-out,
     * removed or paused account, or a policy that enables nothing anywhere.
     */
    fun accountHold(): AutomaticAttachmentHold? =
        when {
            account == AutomaticPolicyAccount.SignedOut -> AutomaticAttachmentHold.SignedOut
            account == AutomaticPolicyAccount.Unknown -> AutomaticAttachmentHold.UnknownAccount
            account == AutomaticPolicyAccount.Unloaded -> AutomaticAttachmentHold.AccountsUnloaded
            paused -> AutomaticAttachmentHold.Paused
            MediaAutoDownloadType.entries.none(::enabledOnAnyNetwork) -> AutomaticAttachmentHold.Disabled
            else -> null
        }

    /**
     * The types a receipt queues durable work for: every type enabled on some network, so work waits in
     * WorkManager for a network its policy allows. While the account is not loaded yet, as on a cold start,
     * every type is queued and the worker decides once the account's own policy is readable.
     */
    fun receiptTypes(): Set<MediaAutoDownloadType> =
        when {
            account == AutomaticPolicyAccount.SignedOut || paused -> emptySet()
            account == AutomaticPolicyAccount.Unknown || account == AutomaticPolicyAccount.Unloaded ->
                MediaAutoDownloadType.entries.toSet()
            else -> MediaAutoDownloadType.entries.filterTo(mutableSetOf(), ::enabledOnAnyNetwork)
        }

    /** Why a receipt queues nothing at all, for a privacy-safe log line. */
    fun receiptSkipReason(): AutomaticAttachmentHold =
        when {
            account == AutomaticPolicyAccount.SignedOut -> AutomaticAttachmentHold.SignedOut
            paused -> AutomaticAttachmentHold.Paused
            else -> AutomaticAttachmentHold.Disabled
        }

    /**
     * Cover every possible allowed route, even when currently on a hotspot. Narrowing to unmetered
     * there would strand a switch to cellular after process death. The worker rechecks the live route
     * before demanding bytes and schedules a bounded recheck while a hotspot remains disallowed.
     */
    fun networkType(type: MediaAutoDownloadType): NetworkType {
        val roaming = matrix.isEnabled(type, MediaAutoDownloadNetwork.Roaming)
        val mobile =
            matrix.isEnabled(type, MediaAutoDownloadNetwork.Mobile) &&
                !matrix.requiresUnmetered(type, MediaAutoDownloadNetwork.Mobile)
        val metered =
            matrix.isEnabled(type, MediaAutoDownloadNetwork.Metered) ||
                mobile ||
                (roaming && !matrix.requiresUnmetered(type, MediaAutoDownloadNetwork.Roaming))
        return when {
            account == AutomaticPolicyAccount.Unknown || account == AutomaticPolicyAccount.Unloaded ->
                NetworkType.CONNECTED
            !metered -> NetworkType.UNMETERED
            roaming -> NetworkType.CONNECTED
            else -> NetworkType.NOT_ROAMING
        }
    }

    /** Whether any network row enables [type]. */
    private fun enabledOnAnyNetwork(type: MediaAutoDownloadType): Boolean {
        val rows = MediaAutoDownloadNetwork.entries
        return rows.any { matrix.isEnabled(type, it) }
    }
}

/**
 * [accountRef]'s automatic-download inputs right now. Receipt scheduling and durable work both decide with
 * this, and [AutomaticAttachmentPolicy.allowedNow] matches the native permission exactly.
 */
internal fun WhiteNoiseAppState.automaticAttachmentPolicy(
    accountRef: String,
    matrix: MediaAutoDownloadMatrix = settings.loadMediaAutoDownloadMatrix(accountRef),
): AutomaticAttachmentPolicy {
    val account = accounts.firstOrNull { it.label == accountRef }
    return AutomaticAttachmentPolicy(
        account =
            when {
                !accountListLoaded -> AutomaticPolicyAccount.Unloaded
                account == null -> AutomaticPolicyAccount.Unknown
                account.signedOut -> AutomaticPolicyAccount.SignedOut
                else -> AutomaticPolicyAccount.SignedIn
            },
        paused = isAutomaticDownloadPausedForAccount(accountRef),
        matrix = matrix,
        networks = activeNetworkTypes(),
        validatedInternet = hasValidatedInternet(),
        systemSaverRestricted = systemSaverRestrictsAutoDownloads,
    )
}
