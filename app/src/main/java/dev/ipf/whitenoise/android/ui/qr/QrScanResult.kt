package dev.ipf.whitenoise.android.ui.qr

import dev.ipf.whitenoise.android.core.ProfileLink
import dev.ipf.whitenoise.android.core.SensitiveQrKind
import dev.ipf.whitenoise.android.core.SensitiveQrUriGuard

/**
 * Pure scan-result parsing for [QrScannerDialog] callers. Each [QrScanUseCase]
 * maps a raw QR payload to the navigation or error outcome that surface should
 * take. Npub/nprofile payloads are validated by MarmotKit's decoder, injected as [AccountIdHexResolver],
 * so the parser itself stays pure.
 */
enum class QrScanUseCase {
    /** Profile QR sheet and New Message scan-to-chat. */
    ViewProfile,

    /** Contact/group recipient picker. */
    PickRecipient,
}

sealed interface QrScanOutcome {
    data class OpenProfileNpub(
        val npub: String,
    ) : QrScanOutcome

    data class OpenProfileNprofile(
        val nprofile: String,
        val accountIdHex: String,
    ) : QrScanOutcome

    data class FillRecipientQuery(
        val reference: String,
    ) : QrScanOutcome

    data class BlockedSensitivePayload(
        val kind: SensitiveQrKind,
    ) : QrScanOutcome

    data object Invalid : QrScanOutcome
}

/** Decodes an npub or nprofile reference to its hex account id, or null when it is not a valid one. */
typealias AccountIdHexResolver = (String) -> String?

object QrScanResult {
    private const val NOSTR_URI_PREFIX = "nostr:"
    private val HEX_PUBKEY = Regex("^[0-9a-fA-F]{64}$")

    fun resolve(
        raw: String,
        useCase: QrScanUseCase,
        accountIdHex: AccountIdHexResolver,
    ): QrScanOutcome {
        SensitiveQrUriGuard.classify(raw)?.let { return QrScanOutcome.BlockedSensitivePayload(it) }
        return when (useCase) {
            QrScanUseCase.ViewProfile -> resolveViewProfile(raw, accountIdHex)
            QrScanUseCase.PickRecipient -> resolvePickRecipient(raw, accountIdHex)
        }
    }

    /** Off-main suspending variant for interactive QR scans so uncached bech32 payloads never cross FFI on Main. */
    suspend fun resolveSuspend(
        raw: String,
        useCase: QrScanUseCase,
        accountIdHex: suspend (String) -> String?,
    ): QrScanOutcome {
        SensitiveQrUriGuard.classify(raw)?.let { return QrScanOutcome.BlockedSensitivePayload(it) }
        return when (useCase) {
            QrScanUseCase.ViewProfile -> resolveViewProfileSuspend(raw, accountIdHex)
            QrScanUseCase.PickRecipient -> resolvePickRecipientSuspend(raw, accountIdHex)
        }
    }

    /** Off-main QR profile-view validation for npub links and nprofile entities. */
    private suspend fun resolveViewProfileSuspend(
        raw: String,
        accountIdHex: suspend (String) -> String?,
    ): QrScanOutcome =
        validatedNpubSuspend(raw, accountIdHex)?.let(QrScanOutcome::OpenProfileNpub)
            ?: validatedNprofileSuspend(raw, accountIdHex)?.let { (nprofile, hex) ->
                QrScanOutcome.OpenProfileNprofile(nprofile, hex)
            }
            ?: QrScanOutcome.Invalid

    /** Off-main QR recipient-picker validation for npub, nprofile, and 64-char hex pubkeys. */
    private suspend fun resolvePickRecipientSuspend(
        raw: String,
        accountIdHex: suspend (String) -> String?,
    ): QrScanOutcome =
        validatedNpubSuspend(raw, accountIdHex)?.let(QrScanOutcome::FillRecipientQuery)
            ?: validatedNprofileSuspend(raw, accountIdHex)?.let { (_, hex) ->
                QrScanOutcome.FillRecipientQuery(hex)
            }
            ?: raw
                .trim()
                .takeIf(HEX_PUBKEY::matches)
                ?.lowercase()
                ?.let(QrScanOutcome::FillRecipientQuery)
            ?: QrScanOutcome.Invalid

    /** Validates and lowercases an npub or profile-link QR payload off-main. */
    private suspend fun validatedNpubSuspend(
        raw: String,
        accountIdHex: suspend (String) -> String?,
    ): String? {
        val candidate = ProfileLink.parse(raw)?.npub ?: bech32Candidate(raw, "npub1") ?: return null
        return candidate.takeIf { accountIdHex(candidate) != null }?.lowercase()
    }

    /** Validates and decodes an nprofile QR payload off-main. */
    private suspend fun validatedNprofileSuspend(
        raw: String,
        accountIdHex: suspend (String) -> String?,
    ): Pair<String, String>? =
        bech32Candidate(raw, "nprofile1")?.let { candidate ->
            accountIdHex(candidate)?.let { hex -> candidate.lowercase() to hex }
        }

    private fun resolveViewProfile(
        raw: String,
        accountIdHex: AccountIdHexResolver,
    ): QrScanOutcome {
        validatedNpub(raw, accountIdHex)?.let { return QrScanOutcome.OpenProfileNpub(it) }
        validatedNprofile(raw, accountIdHex)?.let { (nprofile, hex) ->
            return QrScanOutcome.OpenProfileNprofile(nprofile, hex)
        }
        return QrScanOutcome.Invalid
    }

    private fun resolvePickRecipient(
        raw: String,
        accountIdHex: AccountIdHexResolver,
    ): QrScanOutcome {
        validatedNpub(raw, accountIdHex)?.let { return QrScanOutcome.FillRecipientQuery(it) }
        validatedNprofile(raw, accountIdHex)?.let { (_, hex) ->
            return QrScanOutcome.FillRecipientQuery(hex)
        }
        val trimmed = raw.trim()
        if (HEX_PUBKEY.matches(trimmed)) return QrScanOutcome.FillRecipientQuery(trimmed.lowercase())
        return QrScanOutcome.Invalid
    }

    private fun validatedNpub(
        raw: String,
        accountIdHex: AccountIdHexResolver,
    ): String? {
        val candidate = ProfileLink.parse(raw)?.npub ?: bech32Candidate(raw, "npub1") ?: return null
        return candidate.takeIf { accountIdHex(candidate) != null }?.lowercase()
    }

    private fun validatedNprofile(
        raw: String,
        accountIdHex: AccountIdHexResolver,
    ): Pair<String, String>? {
        val candidate = bech32Candidate(raw, "nprofile1") ?: return null
        val hex = accountIdHex(candidate) ?: return null
        return candidate.lowercase() to hex
    }

    private fun bech32Candidate(
        raw: String,
        prefix: String,
    ): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val payload =
            if (trimmed.startsWith(NOSTR_URI_PREFIX, ignoreCase = true)) {
                trimmed.drop(NOSTR_URI_PREFIX.length)
            } else {
                trimmed
            }
        return payload.takeIf { it.startsWith(prefix, ignoreCase = true) }
    }
}
