package dev.ipf.whitenoise.android.state

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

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
    @Volatile private var pendingKnown: Boolean? = null

    fun hasPending(): Boolean = pendingKnown ?: (directory.listFiles()?.isNotEmpty() == true).also { pendingKnown = it }

    @Suppress("TooGenericExceptionCaught") // Preserve AtomicFile's previous version on every write failure.
    fun stage(pending: PendingLocalGroupDeleteCleanup) {
        require(pending.account.isNotBlank() && pending.groupIdHex.isNotBlank())
        check(directory.isDirectory || directory.mkdirs()) { "local delete journal directory unavailable" }
        val file = atomicFile(pending.account, pending.groupIdHex)
        val output = file.startWrite()
        try {
            output.write(encode(pending).toByteArray(Charsets.UTF_8))
            // AtomicFile logs sync/rename errors instead of throwing; do not admit a delete on that basis.
            output.fd.sync()
            file.finishWrite(output)
            pendingKnown = true
            check(decode(String(file.readFully(), Charsets.UTF_8)) == pending) {
                "local delete journal commit could not be verified"
            }
        } catch (failure: Throwable) {
            file.failWrite(output)
            throw failure
        }
    }

    /** Every readable intent; an unreadable entry is logged and skipped so replay can still finish the rest. */
    fun pending(): List<PendingLocalGroupDeleteCleanup> {
        val files = directory.listFiles().orEmpty()
        return readEntries(files).mapNotNull { it.getOrNull() }
    }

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

    /** Drops the intents of every account [removeAccount] accepts, since a departed account can never replay them. */
    fun removeAccounts(removeAccount: (String) -> Boolean) {
        pending().filter { removeAccount(it.account) }.forEach(::finish)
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
    ): String {
        val identity = "$account\u0000$groupIdHex".toByteArray(Charsets.UTF_8)
        val digestBytes = MessageDigest.getInstance("SHA-256").digest(identity)
        val digest = digestBytes.joinToString("") { "%02x".format(it) }
        return "$digest$FILE_SUFFIX"
    }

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

        fun strings(name: String): List<String> =
            value.getJSONArray(name).let { array ->
                (0 until array.length()).map(array::getString)
            }
        val account = value.getString("account")
        val groupIdHex = value.getString("groupIdHex")
        require(account.isNotBlank() && groupIdHex.isNotBlank()) { "local delete journal identity missing" }
        return PendingLocalGroupDeleteCleanup(
            account = account,
            groupIdHex = groupIdHex,
            mediaCacheKeys = strings("mediaCacheKeys"),
            ciphertextTags = strings("ciphertextTags").toSet(),
        )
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
    if (!accountReady()) return false
    if (present) return false
    if (!cleanup(pending)) return false
    finish(pending)
    return true
}
