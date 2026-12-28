@file:Suppress("MatchingDeclarationName") // Registry and its immutable capability entry share one file.

package dev.ipf.whitenoise.android.media

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private const val HANDOFF_PATH_PREFIX = "handoff"
private const val HANDOFF_SEGMENT_COUNT = 3
private const val RELATIVE_HANDOFF_DEPTH = 4
private const val HANDOFF_DIR_SEGMENT_INDEX = 1
private const val HANDOFF_LEASE_SEGMENT_INDEX = 2
private const val TOKEN_BYTES = 32
private const val BYTE_MASK = 0xff
private const val FALLBACK_DISPLAY_NAME = "attachment"
private val TOKEN_HEX_REGEX = Regex("^[0-9a-f]{64}$")
private val LEASE_HEX_REGEX = Regex("^[0-9a-fA-F]{32}$")
private val CONSECUTIVE_DOTS_REGEX = Regex("\\.{2,}")
private val FORBIDDEN_ENCODED_SEQUENCES = listOf("..", "\\", "%2f", "%5c", "%00", "//")

/** Authority for the dedicated non-exported attachment handoff [android.content.ContentProvider]. */
internal fun attachmentHandoffAuthority(context: Context): String = "${context.packageName}.attachment-handoff"

/** Canonical MDK accounts directory under app-private storage that confines all handoff leases. */
@Suppress("MaxLineLength") // Kept as an expression body by ktlint's formatter.
internal fun attachmentHandoffAccountsRoot(context: Context): File = File(File(context.filesDir, MarmotClient.ROOT_DIRECTORY), "accounts")

/** Safe basename from MDK's verified file name, stripping path separators, consecutive dots, and unsafe chars. */
internal fun safeHandoffDisplayName(verifiedFileName: String): String {
    val sanitized = MediaPipeline.safeDisplayName(verifiedFileName, FALLBACK_DISPLAY_NAME)
    val base =
        sanitized
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(CONSECUTIVE_DOTS_REGEX, ".")
            .trim { it == '.' || it.isWhitespace() }
    val invalidName = base.isBlank() || base == "." || base == ".."
    val hasSeparator = '/' in base || '\\' in base
    return if (invalidName || hasSeparator) FALLBACK_DISPLAY_NAME else base
}

/** One active in-memory capability mapping an opaque content URI to an MDK handoff file. */
internal data class RegisteredAttachmentHandoff(
    val token: String,
    val uri: Uri,
    val leaseId: String,
    val accountRef: String,
    val file: File,
    val canonicalFile: File,
    val displayName: String,
    val verifiedMime: String,
    val declaredMediaType: String,
    val byteCount: Long,
    val verification: AttachmentVerificationFfi,
    val groupIdHex: String? = null,
    val messageIdHex: String? = null,
    val sourceMessageIdHex: String? = null,
    val ciphertextSha256: String? = null,
    val attachmentIndex: Int = -1,
)

/** Outcome of validating a provider request against the live in-memory handoff registry. */
internal sealed interface HandoffProviderLookup {
    data class Valid(
        val entry: RegisteredAttachmentHandoff,
    ) : HandoffProviderLookup

    data object NotFound : HandoffProviderLookup

    data class Rejected(
        val reason: String,
    ) : HandoffProviderLookup
}

/** Inputs required to register one validated MDK handoff lease in the provider registry. */
internal data class HandoffRegistrationRequest(
    val authority: String,
    val leaseId: String,
    val accountRef: String,
    val file: File,
    val displayName: String,
    val verifiedMime: String,
    val declaredMediaType: String,
    val byteCount: Long,
    val verification: AttachmentVerificationFfi,
    val groupIdHex: String? = null,
    val messageIdHex: String? = null,
    val sourceMessageIdHex: String? = null,
    val ciphertextSha256: String? = null,
    val attachmentIndex: Int = -1,
    val allowedRoot: File? = null,
)

/**
 * Process-wide in-memory registry mapping opaque random URI tokens strictly to live MDK handoff files.
 * Never persists handoff metadata to disk; cold process restart starts empty so stale URIs fail closed.
 */
internal class AttachmentHandoffRegistry(
    private val random: SecureRandom = SecureRandom(),
) {
    private val entries = ConcurrentHashMap<String, RegisteredAttachmentHandoff>()

    /**
     * Registers [request] under a fresh 256-bit opaque token after verifying the backing file is a real regular
     * file confined beneath [HandoffRegistrationRequest.allowedRoot] when configured.
     */
    @Throws(IOException::class)
    fun register(request: HandoffRegistrationRequest): RegisteredAttachmentHandoff {
        val canonicalFile = validateBackingFile(request.file, request.allowedRoot)
        val safeName = safeHandoffDisplayName(request.displayName)
        val token = nextToken()
        val uri =
            Uri
                .Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(request.authority)
                .appendPath(HANDOFF_PATH_PREFIX)
                .appendPath(token)
                .appendPath(safeName)
                .build()
        val entry =
            RegisteredAttachmentHandoff(
                token = token,
                uri = uri,
                leaseId = request.leaseId,
                accountRef = request.accountRef,
                file = request.file,
                canonicalFile = canonicalFile,
                displayName = safeName,
                verifiedMime = request.verifiedMime,
                declaredMediaType = request.declaredMediaType,
                byteCount = request.byteCount,
                verification = request.verification,
                groupIdHex = request.groupIdHex,
                messageIdHex = request.messageIdHex,
                sourceMessageIdHex = request.sourceMessageIdHex,
                ciphertextSha256 = request.ciphertextSha256,
                attachmentIndex = request.attachmentIndex,
            )
        entries[token] = entry
        return entry
    }

    /** Updates message/hash containment tags on an already-registered token (e.g., pending-send confirmation). */
    fun updateIdentity(
        token: String,
        messageIdHex: String?,
        sourceMessageIdHex: String?,
        ciphertextSha256: String?,
    ): RegisteredAttachmentHandoff? =
        entries.computeIfPresent(token) { _, current ->
            current.copy(
                messageIdHex = messageIdHex,
                sourceMessageIdHex = sourceMessageIdHex,
                ciphertextSha256 = ciphertextSha256,
            )
        }

    /** True while [token] remains live in the registry. */
    fun isRegistered(token: String): Boolean = entries.containsKey(token)

    /** Removes [token] so subsequent provider reads immediately fail closed. */
    fun unregister(token: String): RegisteredAttachmentHandoff? = entries.remove(token)

    /** Removes and returns every live entry in the registry. */
    fun unregisterAll(): List<RegisteredAttachmentHandoff> {
        val removed = mutableListOf<RegisteredAttachmentHandoff>()
        val iterator = entries.keys.iterator()
        while (iterator.hasNext()) {
            val key = iterator.next()
            entries.remove(key)?.let(removed::add)
        }
        return removed
    }

    /** Point-in-time snapshot of live entries for tests and coordinator inspection. */
    fun snapshot(): List<RegisteredAttachmentHandoff> = entries.values.toList()

    /**
     * Validates [uri] structure, authority, query/fragment absence, token membership, exact display name match,
     * and live canonical file integrity before a provider method serves metadata or descriptors.
     */
    @Suppress("ReturnCount")
    fun resolveForProvider(
        authority: String,
        uri: Uri,
        allowedRoot: File? = null,
    ): HandoffProviderLookup {
        val structuralError = validateUriStructure(authority, uri)
        if (structuralError != null) return HandoffProviderLookup.Rejected(structuralError)
        val segments = uri.pathSegments
        val token = segments[1]
        if (!TOKEN_HEX_REGEX.matches(token)) {
            return HandoffProviderLookup.Rejected("malformed handoff token")
        }
        val entry = entries[token] ?: return HandoffProviderLookup.NotFound
        if (segments[2] != entry.displayName) {
            return HandoffProviderLookup.Rejected("mismatched handoff file name")
        }
        return revalidateBackingFile(entry, allowedRoot)
    }

    /** Clears all entries; intended for test isolation. */
    internal fun clearForTesting() {
        entries.clear()
    }

    /** Generates a 256-bit cryptographically random lowercase hex URI capability token. */
    private fun nextToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        return bytes.joinToString(separator = "") { byte -> "%02x".format(Locale.ROOT, byte.toInt() and BYTE_MASK) }
    }

    companion object {
        internal val shared = AttachmentHandoffRegistry()
    }
}

/** Validates scheme, exact authority, empty query/fragment, forbidden path sequences, and segment layout. */
@Suppress("ReturnCount")
private fun validateUriStructure(
    authority: String,
    uri: Uri,
): String? {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return "unsupported scheme"
    if (uri.authority != authority) return "wrong authority"
    if (!uri.encodedQuery.isNullOrEmpty() || !uri.encodedFragment.isNullOrEmpty()) return "unexpected query or fragment"
    val encodedPath = uri.encodedPath ?: return "missing path"
    val lowerPath = encodedPath.lowercase(Locale.ROOT)
    if (FORBIDDEN_ENCODED_SEQUENCES.any { it in lowerPath }) return "forbidden path sequence"
    val segments = uri.pathSegments
    if (segments.size != HANDOFF_SEGMENT_COUNT || segments[0] != HANDOFF_PATH_PREFIX) return "invalid path segments"
    return null
}

/** Validates [file] at registration: regular non-symlink file confined beneath [allowedRoot] when present. */
@Suppress("ThrowsCount")
@Throws(IOException::class)
private fun validateBackingFile(
    file: File,
    allowedRoot: File?,
): File {
    val path = file.toPath()
    if (Files.isSymbolicLink(path)) throw IOException("handoff target must not be a symlink")
    val canonical = file.canonicalFile
    if (!Files.isRegularFile(canonical.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("handoff target is not a regular file")
    }
    if (allowedRoot != null && !isConfinedHandoffPath(file, canonical, allowedRoot)) {
        throw SecurityException("handoff target escapes confined handoff root")
    }
    return canonical
}

/** Re-verifies canonical path, symlink absence, regular-file status, and root confinement on provider access. */
@Suppress("ReturnCount")
private fun revalidateBackingFile(
    entry: RegisteredAttachmentHandoff,
    allowedRoot: File?,
): HandoffProviderLookup {
    val filePath = entry.file.toPath()
    if (Files.isSymbolicLink(filePath)) return HandoffProviderLookup.Rejected("handoff file became symlink")
    val liveCanonical = runCatching { entry.file.canonicalFile }.getOrNull() ?: return HandoffProviderLookup.NotFound
    if (liveCanonical != entry.canonicalFile) return HandoffProviderLookup.Rejected("canonical path mismatch")
    if (!Files.isRegularFile(liveCanonical.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        return HandoffProviderLookup.NotFound
    }
    if (allowedRoot != null && !isConfinedHandoffPath(entry.file, liveCanonical, allowedRoot)) {
        return HandoffProviderLookup.Rejected("handoff path outside confined root")
    }
    return HandoffProviderLookup.Valid(entry)
}

/**
 * Verifies [canonicalFile] sits strictly at `<allowedRoot>/<accountDir>/handoff/<32-hex-lease>/<fileName>` with
 * no symbolic links along the path between [allowedRoot] and [rawFile].
 */
@Suppress("ReturnCount")
internal fun isConfinedHandoffPath(
    rawFile: File,
    canonicalFile: File,
    allowedRoot: File,
): Boolean {
    val canonicalRoot = runCatching { allowedRoot.canonicalFile.toPath() }.getOrNull() ?: return false
    val canonicalPath = canonicalFile.toPath()
    if (!canonicalPath.startsWith(canonicalRoot)) return false
    val relative = canonicalRoot.relativize(canonicalPath)
    if (relative.nameCount != RELATIVE_HANDOFF_DEPTH) return false
    if (relative.getName(HANDOFF_DIR_SEGMENT_INDEX).toString() != HANDOFF_PATH_PREFIX) return false
    val leaseSegment = relative.getName(HANDOFF_LEASE_SEGMENT_INDEX).toString()
    if (!LEASE_HEX_REGEX.matches(leaseSegment)) return false
    return hasNoSymlinkBetween(allowedRoot, canonicalRoot, rawFile.toPath(), relative)
}

/**
 * Normalizes [rawTarget] against [allowedRoot]/[canonicalRoot], requires its raw relative path to equal the
 * canonical [relative] path, and walks every raw path segment ensuring no ancestor or leaf is a symbolic link.
 */
@Suppress("ReturnCount")
private fun hasNoSymlinkBetween(
    allowedRoot: File,
    canonicalRoot: Path,
    rawTarget: Path,
    relative: Path,
): Boolean {
    if (Files.isSymbolicLink(rawTarget)) return false
    for (index in 0 until rawTarget.nameCount) {
        val segment = rawTarget.getName(index).toString()
        if (segment == "." || segment == "..") return false
    }
    val rawNormalized = rawTarget.toAbsolutePath().normalize()
    val rawRoot = allowedRoot.toPath().toAbsolutePath().normalize()
    val matchedRoot =
        when {
            rawNormalized.startsWith(rawRoot) -> rawRoot
            rawNormalized.startsWith(canonicalRoot) -> canonicalRoot
            else -> return false
        }
    val rawRelative = matchedRoot.relativize(rawNormalized)
    if (rawRelative != relative) return false
    var current = matchedRoot
    for (index in 0 until rawRelative.nameCount) {
        current = current.resolve(rawRelative.getName(index))
        if (Files.isSymbolicLink(current)) return false
    }
    return true
}
