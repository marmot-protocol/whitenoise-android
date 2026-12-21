package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MarmotClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Publishes whichever relay lists the account is missing, seeded from the projection's `defaultRelays`. MarmotKit
 * fills that field with the account's own NIP-65 posting relays, not White Noise's defaults.
 */
internal suspend fun WhiteNoiseAppState.publishMissingRelayLists(
    account: String?,
    onPublished: ((RelayListChange) -> Unit)? = null,
): AccountRelayListsFfi? {
    val guard = account?.let { RelayPublicationGuard(this, it) }
    val current = account?.let { loadAccountRelayLists(it) }
    return when {
        account == null -> {
            present(R.string.toast_relay_update_failed, R.string.no_active_account_period)
            null
        }
        current == null -> {
            guard?.runIfCurrent { present(R.string.toast_relay_update_failed, R.string.no_relay_projection) }
            null
        }
        current.complete -> current
        else ->
            publishMissingAccountRelayKinds(current) { kind, plan ->
                val before = onPublished?.let { loadRelayEditAddresses(account, kind)?.relays?.toSet() }
                publishAccountRelays(account, kind, plan, requireNotNull(guard)) { relays ->
                    relayListChange(kind, before, relays.toSet())?.let { onPublished?.invoke(it) }
                }
            }
    }
}

/**
 * Replaces both relay lists with White Noise's defaults in one publication that declares no read or write roles, as
 * account setup does. A default relay the account had marked read-only or write-only comes back with both roles, which
 * the per-list setters would preserve. The projection must be readable, as for any other relay edit, though its
 * `defaultRelays` are the account's own and go unused.
 */
internal suspend fun WhiteNoiseAppState.restoreDefaultAccountRelays(
    account: String?,
    onPublished: ((RelayListChange) -> Unit)? = null,
): AccountRelayListsFfi? {
    val guard = account?.let { RelayPublicationGuard(this, it) }
    val current = account?.let { loadAccountRelayLists(it) }
    return when {
        account == null -> {
            present(R.string.toast_relay_update_failed, R.string.no_active_account_period)
            null
        }
        current == null -> {
            guard?.runIfCurrent { present(R.string.toast_relay_update_failed, R.string.no_relay_projection) }
            null
        }
        else -> {
            val beforeProfile =
                onPublished?.let {
                    runCatchingCancellable { marmotIo { accountNip65Relays(account) } }.getOrNull()?.toSet()
                }
            runCatchingCancellable {
                marmotIo {
                    publishRelayLists(
                        account,
                        whiteNoiseDefaultRelays(RelayListKind.Nip65),
                        MarmotClient.bootstrapRelays,
                        whiteNoiseDefaultRelays(RelayListKind.Inbox),
                    )
                }
            }.onSuccess {
                if (onPublished != null) {
                    relayListChange(
                        RelayListKind.Nip65,
                        beforeProfile,
                        whiteNoiseDefaultRelays(RelayListKind.Nip65).toSet(),
                    )?.let(onPublished)
                    relayListChange(
                        RelayListKind.Inbox,
                        current.inbox.relays.toSet(),
                        whiteNoiseDefaultRelays(RelayListKind.Inbox).toSet(),
                    )?.let(onPublished)
                }
                guard?.runIfCurrent { presentTransient(R.string.toast_relay_list_updated) }
            }.onFailure {
                guard?.runIfCurrent { presentFailure(R.string.toast_relay_update_failed, "RELAY_LIST_UPDATE", it) }
            }.getOrNull()
                ?.let { loadAccountRelayLists(account) }
        }
    }
}

/**
 * Publishes only missing kinds through the caller's validated setter. The all-lists native publisher would
 * overwrite an existing custom list with defaults. The caller owns the account's relay-operation guard.
 */
internal suspend fun publishMissingAccountRelayKinds(
    current: AccountRelayListsFfi,
    publish: suspend (RelayListKind, RelayListEditPlan) -> AccountRelayListsFfi?,
): AccountRelayListsFfi? {
    var updated = current
    val plan = RelayListEditPlan(normalizeRelayUrls(current.defaultRelays))
    for (missing in current.missing.distinct()) {
        if (missing !in updated.missing) continue
        val kind =
            when (missing) {
                MissingRelayListKindFfi.NIP65 -> RelayListKind.Nip65
                MissingRelayListKindFfi.INBOX -> RelayListKind.Inbox
            }
        updated = publish(kind, plan) ?: return null
    }
    return updated
}

suspend fun WhiteNoiseAppState.accountRelayLists(): AccountRelayListsFfi? = activeAccountRef?.let { loadAccountRelayLists(it) }

/** Adds a relay while preserving the other declared addresses for this list. */
internal suspend fun WhiteNoiseAppState.addAccountRelay(
    account: String?,
    kind: RelayListKind,
    relay: String,
    onPublished: (RelayListChange) -> Unit = {},
): AccountRelayListsFfi? = addAccountRelays(account, kind, listOf(relay), onPublished = onPublished)

/** Adds every requested relay in one publication of the selected list. */
internal suspend fun WhiteNoiseAppState.addAccountRelays(
    account: String?,
    kind: RelayListKind,
    relays: List<String>,
    keepExistingInboxRelays: Boolean = false,
    onPublished: (RelayListChange) -> Unit = {},
): AccountRelayListsFfi? {
    val guard = account?.let { RelayPublicationGuard(this, it) }
    val valid = relays.isNotEmpty() && relays.all(::isAcceptableRelayUrl)
    val current = account?.takeIf { valid }?.let { loadRelayEditAddresses(it, kind) }
    val plan =
        current?.let {
            relayListAfterAddition(it.relays, relays, kind)?.copy(
                readOnlyRelays = it.readOnly,
                keepExistingInboxRelays = keepExistingInboxRelays,
            )
        }
    return when {
        !valid -> {
            if (guard != null) {
                guard.runIfCurrent { present(R.string.toast_relay_update_failed, R.string.error_invalid_relay_url) }
            } else {
                present(R.string.toast_relay_update_failed, R.string.error_invalid_relay_url)
            }
            null
        }
        account == null -> {
            present(R.string.toast_relay_update_failed, R.string.no_active_account_period)
            null
        }
        current == null -> {
            guard?.runIfCurrent { present(R.string.toast_relay_update_failed, R.string.no_relay_projection) }
            null
        }
        plan == null -> {
            guard?.runIfCurrent { present(R.string.toast_relay_update_failed, R.string.error_invalid_relay_url) }
            null
        }
        else ->
            publishAccountRelays(account, kind, plan, requireNotNull(guard)) { relays ->
                relayListChange(kind, current.relays.toSet(), relays.toSet())?.let(onPublished)
            }
    }
}

/** Removes a relay without truncating the list to its routing projection. */
internal suspend fun WhiteNoiseAppState.removeAccountRelay(
    account: String?,
    kind: RelayListKind,
    relay: String,
    onPublished: (RelayListChange) -> Unit = {},
): AccountRelayListsFfi? {
    val guard = account?.let { RelayPublicationGuard(this, it) }
    val current = account?.let { loadRelayEditAddresses(it, kind) }
    return when {
        account == null -> {
            present(R.string.toast_relay_update_failed, R.string.no_active_account_period)
            null
        }
        current == null -> {
            guard?.runIfCurrent { present(R.string.toast_relay_update_failed, R.string.no_relay_projection) }
            null
        }
        else ->
            publishAccountRelays(
                account,
                kind,
                relayListAfterRemoval(current.relays, relay).copy(readOnlyRelays = current.readOnly),
                requireNotNull(guard),
            ) { relays ->
                relayListChange(kind, current.relays.toSet(), relays.toSet())?.let(onPublished)
            }
    }
}

/** Validates and publishes one relay-list edit after app-level and MarmotKit policy checks. */
internal suspend fun WhiteNoiseAppState.publishAccountRelays(
    account: String,
    kind: RelayListKind,
    plan: RelayListEditPlan,
    guard: RelayPublicationGuard = RelayPublicationGuard(this, account),
    onPublished: (List<String>) -> Unit = {},
): AccountRelayListsFfi? =
    when (val validation = relayPublishValidation(plan)) {
        is RelayPublishValidation.Rejected -> {
            val detail =
                when (validation.error) {
                    RelayPublishValidationError.Invalid -> R.string.error_invalid_relay_url
                    RelayPublishValidationError.Blocked -> R.string.error_remove_invalid_relay_urls_first
                    RelayPublishValidationError.Unavailable -> R.string.error_couldnt_verify_relay_hosts
                }
            guard.runIfCurrent {
                val message =
                    if (validation.rejectedImports.isEmpty()) {
                        AppText.Resource(detail)
                    } else {
                        AppText.Plain(
                            appContext.getString(detail) + "\n" + validation.rejectedImports.joinToString("\n"),
                        )
                    }
                present(R.string.toast_relay_update_failed, message)
            }
            null
        }

        is RelayPublishValidation.Ready ->
            runCatchingCancellable {
                marmotIo {
                    when (kind) {
                        RelayListKind.Nip65 ->
                            setAccountNip65Relays(account, validation.relays, MarmotClient.bootstrapRelays)
                        RelayListKind.Inbox ->
                            setAccountInboxRelays(account, validation.relays, MarmotClient.bootstrapRelays)
                    }
                }
            }.onSuccess {
                onPublished(validation.relays)
                guard.runIfCurrent { presentTransient(R.string.toast_relay_list_updated) }
            }.onFailure {
                guard.runIfCurrent { presentFailure(R.string.toast_relay_update_failed, "RELAY_LIST_UPDATE", it) }
            }.getOrNull()
    }

internal suspend fun WhiteNoiseAppState.loadAccountRelayLists(account: String): AccountRelayListsFfi? =
    runCatchingCancellable { marmotIo { accountRelayLists(account) } }.getOrNull()

/** Applies MarmotKit's shared relay policy before publishing the replacement. */
private suspend fun WhiteNoiseAppState.relayPublishValidation(plan: RelayListEditPlan): RelayPublishValidation =
    if (plan.relays.isEmpty() || plan.relays.any { !isAcceptableRelayUrl(it) }) {
        RelayPublishValidation.Rejected(RelayPublishValidationError.Invalid)
    } else {
        when (withContext(Dispatchers.IO) { requiredRelaysResolveTimeCheckResult(plan) }) {
            RelayResolveTimeCheckResult.Blocked ->
                RelayPublishValidation.Rejected(RelayPublishValidationError.Blocked)
            RelayResolveTimeCheckResult.Unavailable ->
                RelayPublishValidation.Rejected(RelayPublishValidationError.Unavailable)
            RelayResolveTimeCheckResult.Passed ->
                runCatchingCancellable {
                    marmotIo { classifyRelayEndpoints((plan.importedInboxRelays + plan.relays).distinct()) }
                }.fold(
                    onSuccess = { classified -> validateClassifiedRelayUrls(plan, classified) },
                    onFailure = {
                        RelayPublishValidation.Rejected(RelayPublishValidationError.Unavailable)
                    },
                )
        }
    }

/**
 * Reads the addresses an edit starts from: the full NIP-65 list, so the native setter can preserve
 * read-only roles, or the Inbox list. A NIP-65 read also marks entries outside the posting projection
 * as read-only, and fails when either list is unavailable.
 */
private suspend fun WhiteNoiseAppState.loadRelayEditAddresses(
    account: String,
    kind: RelayListKind,
): RelayEditAddresses? =
    when (kind) {
        RelayListKind.Nip65 -> {
            val declared = runCatchingCancellable { marmotIo { accountNip65Relays(account) } }.getOrNull()
            val posting = loadAccountRelayLists(account)?.nip65?.relays
            if (declared == null || posting == null) {
                null
            } else {
                val readOnly = normalizeRelayUrls(declared).toSet() - normalizeRelayUrls(posting).toSet()
                RelayEditAddresses(declared, readOnly)
            }
        }
        RelayListKind.Inbox -> loadAccountRelayLists(account)?.inbox?.relays?.let { RelayEditAddresses(it) }
    }

fun WhiteNoiseAppState.bootstrapRelayCount(): Int = MarmotClient.bootstrapRelays.size
