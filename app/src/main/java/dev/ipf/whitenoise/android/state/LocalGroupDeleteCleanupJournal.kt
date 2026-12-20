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

/**
 * A durable pre-delete intent. It lives beside, not inside, MDK because the referenced caches,
 * draft projection and notifications belong to Android. AtomicFile prevents a process death
 * between the native commit and its lost response from losing the cleanup instructions.
 * This does not guarantee power-loss recovery: the unsynced directory rename can leave cache residue.
 */
internal class LocalGroupDeleteCleanupJournal(
    private val directory: File,
) {
    private val pendingLock = Any()

    @Volatile private var pendingKnown: Boolean? = null

    /** Reports whether pending cleanup entries exist, serializing initial discovery with journal mutations. */
    fun hasPending(): Boolean {
        pendingKnown?.let { return it }
        return synchronized(pendingLock) {
            pendingKnown ?: (directory.listFiles()?.isNotEmpty() == true).also { pendingKnown = it }
        }
    }

    /** Atomically writes and verifies a pending local-delete cleanup intent under [pendingLock]. */
    fun stage(pending: PendingLocalGroupDeleteCleanup) {
        require(pending.account.isNotBlank() && pending.groupIdHex.isNotBlank())
        synchronized(pendingLock) {
            check(directory.isDirectory || directory.mkdirs()) { "local delete journal directory unavailable" }
            val file = atomicFile(pending.account, pending.groupIdHex)
            // AtomicFile logs sync/rename errors instead of throwing; do not admit a delete on that basis.
            file.writeAtomically(encode(pending).toByteArray(Charsets.UTF_8), sync = true) {
                pendingKnown = true
                check(decode(String(file.readFully(), Charsets.UTF_8)) == pending) {
                    "local delete journal commit could not be verified"
                }
            }
        }
    }

    /** Every readable intent; an unreadable entry is logged and skipped so replay can still finish the rest. */
    fun pending(): List<PendingLocalGroupDeleteCleanup> =
        readEntries(directory.listFiles().orEmpty())
            .mapNotNull { it.getOrNull() }

    /**
     * Group ids [account] still has pending cleanup for, so sign-out can delete them before replay is lost. Throws
     * when the journal or any of its entries cannot be read, since that entry's account and group are unknown.
     */
    fun groupIdsForAccount(account: String): Set<String> {
        // One listing serves both the failure check and the read, so a later failed listing cannot pass as empty.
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

    /**
     * Reads each committed journal entry in [files] once, keeping a failure for the caller to skip or propagate. An
     * entry is committed once its base file or `.bak` backup exists; a lone `.new` file is a stage that never
     * committed, so no native delete was admitted for it.
     */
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
        // A .new-only file means stage never committed, so the native delete was never admitted.
        if (!base.exists() && !File(base.path + ".bak").exists()) return null
        val pending = decode(String(file.readFully(), Charsets.UTF_8))
        check(pending.account == account && pending.groupIdHex == groupIdHex) {
            "local delete journal identity mismatch"
        }
        return pending
    }

    /** Deletes a completed cleanup entry and refreshes the cached pending flag under [pendingLock]. */
    fun finish(pending: PendingLocalGroupDeleteCleanup) {
        synchronized(pendingLock) {
            atomicFile(pending.account, pending.groupIdHex).delete()
            pendingKnown = directory.listFiles()?.isNotEmpty() == true
        }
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
@Suppress("ReturnCount") // Each safety gate stops before the Android-owned cleanup mutation.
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
