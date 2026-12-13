package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.ContactsFileCodec
import dev.ipf.whitenoise.android.core.ContactsFileFormat
import dev.ipf.whitenoise.android.core.ContactsFileRow
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.NPUB_PREFIX
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

private const val HEX_PUBKEY_LENGTH = 64
private const val MAX_RAW_KEY_LENGTH = 512
private const val MAX_CONSECUTIVE_IMPORT_FAILURES = 3
private val HEX_64_PATTERN = Regex("^[0-9a-f]{$HEX_PUBKEY_LENGTH}$")
private val BECH32_PUBKEY_PREFIXES = listOf("npub1", "nprofile1")
private val REJECTED_KEY_PREFIXES = listOf("nsec1", "ncryptsec1", "note1", "nevent1", "naddr1")

/** Snapshot of the account confirmed to own a contacts import or export operation. */
internal data class ContactsImportAccount(
    val accountRef: String,
    val accountIdHex: String,
    val displayName: String,
    val shortNpub: String,
)

/** MDK-backed operations injected for planning and applying a contacts import batch. */
internal data class ContactsImportOperations(
    val resolveAccountIdHex: suspend (String) -> String?,
    val encodeNpub: suspend (String) -> String?,
    val loadCurrentFollowHexes: suspend () -> Set<String>,
    val followUser: suspend (String) -> Unit,
)

/** A validated, deduplicated contact ready to be followed for the reviewed account. */
internal data class ContactsImportCandidate(
    val accountIdHex: String,
    val npub: String,
    val informationalLabel: String? = null,
)

/** Summary presented in the confirmation dialog before any follow mutation runs. */
internal data class ContactsImportPlan(
    val format: ContactsFileFormat,
    val account: ContactsImportAccount,
    val newFollows: List<ContactsImportCandidate>,
    val duplicateCount: Int,
    val invalidCount: Int,
)

/** Live progress reported while applying approved follows sequentially. */
internal data class ContactsImportProgress(
    val completedCount: Int,
    val totalCount: Int,
)

/** Result of executing or retrying an approved contacts import batch. */
internal sealed interface ContactsImportRunOutcome {
    data class Completed(
        val addedCount: Int,
        val skippedAlreadyFollowedCount: Int,
    ) : ContactsImportRunOutcome

    data class Partial(
        val completedHexes: Set<String>,
        val addedCount: Int,
        val remainingCandidates: List<ContactsImportCandidate>,
        val lastError: Throwable?,
    ) : ContactsImportRunOutcome

    data class Aborted(
        val addedCount: Int,
    ) : ContactsImportRunOutcome
}

/**
 * Normalizes a raw CSV/JSON public-key field before canonical resolution through MDK.
 *
 * Accepts 64-character hex pubkeys, `npub1...`, and `nprofile1...` (optionally prefixed with `nostr:` or `@`).
 * Explicitly rejects secret keys (`nsec1`/`ncryptsec1`) and non-profile Nostr entities so they are never forwarded.
 */
internal fun normalizeContactPublicKeyCandidate(raw: String?): String? {
    val stripped = stripPublicKeyPrefix(raw)
    val lower = stripped?.lowercase(Locale.ROOT)
    val uniformCase = stripped == lower || stripped == stripped?.uppercase(Locale.ROOT)
    return when {
        stripped == null || lower == null -> null
        REJECTED_KEY_PREFIXES.any(lower::startsWith) -> null
        HEX_64_PATTERN.matches(lower) -> lower
        BECH32_PUBKEY_PREFIXES.any(lower::startsWith) && uniformCase -> lower
        else -> null
    }
}

private fun stripPublicKeyPrefix(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    val validChars =
        trimmed.isNotEmpty() &&
            trimmed.length <= MAX_RAW_KEY_LENGTH &&
            trimmed.none { it.isWhitespace() || it.isISOControl() }
    val stripped =
        if (!validChars) {
            ""
        } else if (trimmed.startsWith("nostr:", ignoreCase = true)) {
            trimmed.substring("nostr:".length)
        } else if (trimmed.startsWith("@")) {
            trimmed.substring(1)
        } else {
            trimmed
        }
    return stripped.takeIf(String::isNotEmpty)
}

/**
 * Resolves and classifies parsed contacts rows against [existingFollowHexes] and [account].
 *
 * Canonical hex keys are deduplicated across every spelling (`npub`, `nprofile`, `nostr:`, uppercase/lowercase hex).
 * Incoming names, nicknames, and block flags remain informational preview labels and are never persisted.
 */
internal suspend fun planContactsImport(
    format: ContactsFileFormat,
    account: ContactsImportAccount,
    rows: List<ContactsFileRow>,
    existingFollowHexes: Set<String>,
    operations: ContactsImportOperations,
): ContactsImportPlan {
    val normalizedOwnHex = account.accountIdHex.trim().lowercase(Locale.ROOT)
    val normalizedExisting = normalizeHexSet(existingFollowHexes)
    val seenHexes = HashSet<String>()
    val newFollows = ArrayList<ContactsImportCandidate>()
    var duplicateCount = 0
    var invalidCount = 0
    for (row in rows) {
        currentCoroutineContext().ensureActive()
        val canonicalHex = resolveCanonicalContactHex(row.rawKey, operations.resolveAccountIdHex)
        when {
            canonicalHex == null || canonicalHex == normalizedOwnHex -> invalidCount++
            canonicalHex in normalizedExisting || canonicalHex in seenHexes -> duplicateCount++
            else -> {
                val npub = operations.encodeNpub(canonicalHex)?.trim()?.takeIf { it.startsWith(NPUB_PREFIX) }
                if (npub == null) {
                    invalidCount++
                } else {
                    seenHexes.add(canonicalHex)
                    newFollows +=
                        ContactsImportCandidate(
                            accountIdHex = canonicalHex,
                            npub = npub,
                            informationalLabel = row.informationalName ?: row.informationalNickname,
                        )
                }
            }
        }
    }
    return ContactsImportPlan(
        format = format,
        account = account.copy(accountIdHex = normalizedOwnHex),
        newFollows = newFollows,
        duplicateCount = duplicateCount,
        invalidCount = invalidCount,
    )
}

/**
 * Applies [candidates] sequentially through MDK's [ContactsImportOperations.followUser], stopping immediately if
 * [isCurrent] turns false. Re-reads live follows before starting so retries add only missing follows.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun runContactsImport(
    candidates: List<ContactsImportCandidate>,
    operations: ContactsImportOperations,
    isCurrent: () -> Boolean,
    alreadyCompletedHexes: Set<String> = emptySet(),
    onProgress: (ContactsImportProgress) -> Unit = {},
    maxConsecutiveFailures: Int = MAX_CONSECUTIVE_IMPORT_FAILURES,
): ContactsImportRunOutcome {
    val liveFollowsResult = if (isCurrent()) readLiveFollowsResult(operations.loadCurrentFollowHexes) else null
    val liveFollows = liveFollowsResult?.getOrNull()
    val completed = alreadyCompletedHexes.map { it.lowercase(Locale.ROOT) }.toMutableSet()
    return when {
        liveFollowsResult == null || !isCurrent() -> ContactsImportRunOutcome.Aborted(addedCount = 0)
        liveFollows == null ->
            ContactsImportRunOutcome.Partial(
                completedHexes = completed.toSet(),
                addedCount = 0,
                remainingCandidates = candidates,
                lastError = liveFollowsResult.exceptionOrNull(),
            )
        else -> {
            val pending = candidates.filter { it.accountIdHex !in completed && it.accountIdHex !in liveFollows }
            val skippedAlready = candidates.size - pending.size
            if (pending.isEmpty()) {
                ContactsImportRunOutcome.Completed(addedCount = 0, skippedAlreadyFollowedCount = skippedAlready)
            } else {
                executeFollowLoop(
                    pending = pending,
                    completed = completed,
                    skippedAlready = skippedAlready,
                    operations = operations,
                    isCurrent = isCurrent,
                    onProgress = onProgress,
                    maxConsecutiveFailures = maxConsecutiveFailures,
                )
            }
        }
    }
}

@Suppress("TooGenericExceptionCaught", "LongParameterList")
private suspend fun executeFollowLoop(
    pending: List<ContactsImportCandidate>,
    completed: MutableSet<String>,
    skippedAlready: Int,
    operations: ContactsImportOperations,
    isCurrent: () -> Boolean,
    onProgress: (ContactsImportProgress) -> Unit,
    maxConsecutiveFailures: Int,
): ContactsImportRunOutcome {
    var addedCount = 0
    var consecutiveFailures = 0
    var lastError: Throwable? = null
    val failed = ArrayList<ContactsImportCandidate>()
    var nextIndex = 0
    onProgress(ContactsImportProgress(completedCount = 0, totalCount = pending.size))
    while (nextIndex < pending.size) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return ContactsImportRunOutcome.Aborted(addedCount = addedCount)
        val candidate = pending[nextIndex++]
        try {
            operations.followUser(candidate.npub)
            completed.add(candidate.accountIdHex)
            addedCount++
            consecutiveFailures = 0
            onProgress(ContactsImportProgress(completedCount = addedCount, totalCount = pending.size))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failed.add(candidate)
            lastError = error
            if (++consecutiveFailures >= maxConsecutiveFailures) break
        }
    }
    val remaining = failed + pending.subList(nextIndex, pending.size)
    return if (remaining.isEmpty()) {
        ContactsImportRunOutcome.Completed(addedCount = addedCount, skippedAlreadyFollowedCount = skippedAlready)
    } else {
        ContactsImportRunOutcome.Partial(completed.toSet(), addedCount, remaining, lastError)
    }
}

/** Encodes an account's MDK follow list into Linux-compatible CSV or JSON with no private contact details. */
internal suspend fun buildContactsExportPayload(
    format: ContactsFileFormat,
    followHexes: List<String>,
    ownAccountIdHex: String?,
    encodeNpub: suspend (String) -> String?,
): Pair<String, Int> {
    val ownLower = ownAccountIdHex?.trim()?.lowercase(Locale.ROOT)
    val distinctHexes =
        followHexes
            .asSequence()
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { HEX_64_PATTERN.matches(it) && it != ownLower }
            .distinct()
            .toList()
    val npubs =
        distinctHexes
            .mapNotNull { hex ->
                currentCoroutineContext().ensureActive()
                encodeNpub(hex)?.trim()?.takeIf { it.startsWith(NPUB_PREFIX) }
            }.distinct()
            .sorted()
    val text =
        when (format) {
            ContactsFileFormat.Csv -> ContactsFileCodec.encodeCsv(npubs)
            ContactsFileFormat.Json -> ContactsFileCodec.encodeJson(npubs)
        }
    return text to npubs.size
}

/** Builds the MDK-backed [ContactsImportOperations] bound strictly to [accountRef] and [runtimeGeneration]. */
internal fun WhiteNoiseAppState.contactsImportOperations(
    accountRef: String,
    runtimeGeneration: Int,
): ContactsImportOperations =
    ContactsImportOperations(
        resolveAccountIdHex = { raw -> runCatchingCancellable { marmotIo { accountIdHex(raw) } }.getOrNull() },
        encodeNpub = { hex -> runCatchingCancellable { marmotIo { npub(hex) } }.getOrNull() },
        loadCurrentFollowHexes = { marmotIo { accountFollows(accountRef) }.toSet() },
        followUser = { userRef ->
            withContext(Dispatchers.Main.immediate) {
                val current =
                    activeAccountRef == accountRef &&
                        this@contactsImportOperations.runtimeGeneration == runtimeGeneration &&
                        !signOutInProgress &&
                        !wipeInProgress
                if (!current) throw CancellationException("Active account changed during contacts import")
                setProfileFollowing(userRef, following = true)
            }
        },
    )

/** Builds a safe display label for the account confirmed in the contacts import dialog. */
internal fun contactsImportAccountSummary(
    displayName: String,
    shortNpub: String,
): String {
    val trimmedName = displayName.trim()
    val trimmedNpub = shortNpub.trim()
    return when {
        trimmedName.isNotEmpty() && trimmedNpub.isNotEmpty() && !trimmedName.equals(trimmedNpub, ignoreCase = true) ->
            "$trimmedName ($trimmedNpub)"
        trimmedName.isNotEmpty() -> trimmedName
        trimmedNpub.isNotEmpty() -> trimmedNpub
        else -> IdentityFormatter.short("")
    }
}

private suspend fun resolveCanonicalContactHex(
    rawKey: String?,
    resolveAccountIdHex: suspend (String) -> String?,
): String? =
    normalizeContactPublicKeyCandidate(rawKey)
        ?.let { resolveAccountIdHex(it) }
        ?.trim()
        ?.lowercase(Locale.ROOT)
        ?.takeIf(HEX_64_PATTERN::matches)

private fun normalizeHexSet(hexes: Set<String>): Set<String> =
    hexes
        .asSequence()
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter(HEX_64_PATTERN::matches)
        .toSet()

@Suppress("TooGenericExceptionCaught")
private suspend fun readLiveFollowsResult(load: suspend () -> Set<String>): Result<Set<String>> =
    try {
        Result.success(normalizeHexSet(load()))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }
