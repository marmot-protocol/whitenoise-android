package dev.ipf.whitenoise.android.state

import android.util.AtomicFile
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import dev.ipf.whitenoise.android.media.writeAtomically
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Android-owned data to clear only after MDK proves a local group wipe committed. */
internal data class PendingLocalGroupDeleteCleanup(
    val account: String,
    val groupIdHex: String,
    val mediaCacheKeys: List<String>,
    val ciphertextTags: Set<String>,
)

/** Durable pre-delete intent stored via [AtomicFile] so lost native responses still replay cleanup. */
internal class LocalGroupDeleteCleanupJournal(
    private val directory: File,
) {
    @Volatile private var pendingKnown: Boolean? = null

    fun hasPending(): Boolean =
        pendingKnown
            ?: (directory.listFiles()?.isNotEmpty() == true).also { pendingKnown = it }

    fun stage(pending: PendingLocalGroupDeleteCleanup) {
        require(pending.account.isNotBlank() && pending.groupIdHex.isNotBlank())
        check(directory.isDirectory || directory.mkdirs()) { "local delete journal directory unavailable" }
        val file = atomicFile(pending.account, pending.groupIdHex)
        file.writeAtomically(encode(pending).toByteArray(Charsets.UTF_8), sync = true)
        pendingKnown = true
        check(decode(String(file.readFully(), Charsets.UTF_8)) == pending) {
            "local delete journal commit could not be verified"
        }
    }

    /** Every readable intent; an unreadable entry is logged and skipped so replay can finish the rest. */
    fun pending(): List<PendingLocalGroupDeleteCleanup> =
        readEntries(directory.listFiles().orEmpty())
            .mapNotNull { it.getOrNull() }

    /** Group ids [account] still has pending cleanup for; throws if any journal entry cannot be read. */
    fun groupIdsForAccount(account: String): Set<String> {
        val files =
            directory.listFiles() ?: run {
                check(!directory.exists()) { "local delete journal could not be listed" }
                emptyArray()
            }
        return readEntries(files)
            .map { it.getOrThrow() }
            .filter { it.account == account }
            .mapTo(HashSet()) { it.groupIdHex }
    }

    private fun readEntries(files: Array<out File>): List<Result<PendingLocalGroupDeleteCleanup>> =
        files
            .mapNotNull { file ->
                file.name
                    .takeUnless { it.endsWith(".new") }
                    ?.removeSuffix(".bak")
                    ?.takeIf { it.endsWith(FILE_SUFFIX) }
            }.distinct()
            .map { name ->
                runCatching {
                    val decoded = decode(String(AtomicFile(File(directory, name)).readFully(), Charsets.UTF_8))
                    check(fileName(decoded.account, decoded.groupIdHex) == name) {
                        "local delete journal identity mismatch"
                    }
                    decoded
                }.onFailure { appStateDebug(it) { "local delete cleanup journal read failed" } }
            }

    /** Explicit retries must fail closed on a corrupt intent rather than overwrite its cleanup keys. */
    fun find(
        account: String,
        groupIdHex: String,
    ): PendingLocalGroupDeleteCleanup? {
        val file = atomicFile(account, groupIdHex)
        val base = file.baseFile
        if (!base.exists() && !File(base.path + ".bak").exists()) return null
        val pending = decode(String(file.readFully(), Charsets.UTF_8))
        check(pending.account == account && pending.groupIdHex == groupIdHex) {
            "local delete journal identity mismatch"
        }
        return pending
    }

    fun finish(pending: PendingLocalGroupDeleteCleanup) {
        atomicFile(pending.account, pending.groupIdHex).delete()
        pendingKnown = directory.listFiles()?.isNotEmpty() == true
    }

    private fun atomicFile(
        account: String,
        groupIdHex: String,
    ): AtomicFile = AtomicFile(File(directory, fileName(account, groupIdHex)))

    private fun fileName(
        account: String,
        groupIdHex: String,
    ): String = sha256("$account\u0000$groupIdHex".toByteArray(Charsets.UTF_8)).toHex() + FILE_SUFFIX

    private fun encode(pending: PendingLocalGroupDeleteCleanup): String =
        JSONObject()
            .put("version", 1)
            .put("account", pending.account)
            .put("groupIdHex", pending.groupIdHex)
            .put("mediaCacheKeys", JSONArray(pending.mediaCacheKeys))
            .put("ciphertextTags", JSONArray(pending.ciphertextTags.toList()))
            .toString()

    private fun decode(json: String): PendingLocalGroupDeleteCleanup {
        val value = JSONObject(json)
        require(value.getInt("version") == 1) { "unsupported local delete journal version" }
        val account = value.getString("account")
        val groupIdHex = value.getString("groupIdHex")
        require(account.isNotBlank() && groupIdHex.isNotBlank()) { "local delete journal identity missing" }
        val mediaKeys =
            value.getJSONArray("mediaCacheKeys").let { arr -> (0 until arr.length()).map(arr::getString) }
        val tags =
            value.getJSONArray("ciphertextTags").let { arr -> (0 until arr.length()).map(arr::getString).toSet() }
        return PendingLocalGroupDeleteCleanup(account, groupIdHex, mediaKeys, tags)
    }

    private companion object {
        const val FILE_SUFFIX = ".json"
    }
}

/** A failed read is uncertainty, never proof of a committed wipe. */
@Suppress("ReturnCount")
internal suspend fun reconcilePendingLocalGroupDeleteCleanup(
    pending: PendingLocalGroupDeleteCleanup,
    accountReady: () -> Boolean,
    isGroupPresent: suspend () -> Boolean,
    cleanup: suspend (PendingLocalGroupDeleteCleanup) -> Boolean,
    finish: (PendingLocalGroupDeleteCleanup) -> Unit,
): Boolean {
    if (!accountReady()) return false
    val present = runCatchingCancellable { isGroupPresent() }.getOrElse { return false }
    if (!accountReady() || present) return false
    if (!cleanup(pending)) return false
    finish(pending)
    return true
}
