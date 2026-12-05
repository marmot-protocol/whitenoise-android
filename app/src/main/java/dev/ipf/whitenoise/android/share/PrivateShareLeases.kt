package dev.ipf.whitenoise.android.share

import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Durable ownership references; one picker, destination shelf or queued send can release independently. */
internal class PrivateShareLeases(
    private val root: File,
    private val owns: (Uri) -> Boolean,
    private val metadata: (Uri) -> JSONObject?,
    private val delete: (Uri) -> Boolean,
    private val deleteFile: (File) -> Boolean = ::deletePrivateShareFile,
    private val limits: () -> ShareImportLimits = { LEGACY_SHARE_IMPORT_LIMITS },
) {
    /** One recoverable shelf per explicitly selected account/chat. Calls run on I/O. */
    fun saveShelf(
        account: String,
        group: String,
        uris: List<Uri>,
        documentUris: Set<Uri>? = null,
    ) = synchronized(privateShareLock) {
        val shelf = privateShareLeaseFile(root, "shelf", "$account $group")
        val previous = loadShelf(account, group)
        val owned = capPrivateShareShelf(uris, metadata, limits())
        if (owned.isEmpty()) {
            if (shelf.exists() && !shelf.delete()) throw IOException("Cannot release private share shelf")
        } else {
            val json = JSONObject().put("account", account).put("uris", org.json.JSONArray(owned.map(Uri::toString)))
            if (documentUris != null) {
                val ownedDocs = owned.filter { it in documentUris }
                json.put("documentUris", org.json.JSONArray(ownedDocs.map(Uri::toString)))
            }
            writePrivateShareJson(shelf, json)
        }
        previous.filterNot(owned::contains).forEach(::deleteIfUnreferenced)
        owned
    }

    /** A late composer write applies only its actual removals/additions, preserving a newer inbound import. */
    fun changeShelf(
        account: String,
        group: String,
        previous: List<Uri>,
        current: List<Uri>,
        documentUris: Set<Uri>? = null,
    ) = synchronized(privateShareLock) {
        val existing = loadShelfSnapshot(account, group)
        val removed = previous.filterNot(current::contains).toSet()
        val added = current.filterNot(previous::contains)
        val nextUris = existing.uris.filterNot(removed::contains) + added
        val nextDocs =
            if (documentUris == null) {
                existing.documentUris?.filterNot(removed::contains)?.toSet()
            } else {
                val untouched = existing.uris.filterNot { it in removed || it in current }
                val untouchedDocs =
                    existing.documentUris?.filter { it in untouched }
                        ?: classifyImportedShareStreams(
                            untouched,
                            { uri -> metadata(uri)?.optString("mime").orEmpty() },
                        ).documentUris
                (untouchedDocs + current.filter { it in documentUris }).toSet()
            }
        saveShelf(account, group, nextUris, nextDocs)
    }

    /**
     * Reads this account/chat's bounded committed ownership, omitting missing or invalid private sources. Runs on
     * I/O.
     */
    fun loadShelf(
        account: String,
        group: String,
    ): List<Uri> = loadShelfSnapshot(account, group).uris

    /** Reads this account/chat's bounded shelf URIs together with any recorded document-shelf classification. */
    fun loadShelfSnapshot(
        account: String,
        group: String,
    ): PrivateShareShelfSnapshot =
        synchronized(privateShareLock) {
            val json = readPrivateShareJson(privateShareLeaseFile(root, "shelf", "$account $group"))
            val rows = json?.optJSONArray("uris")
            if (json == null || rows == null) {
                return@synchronized PrivateShareShelfSnapshot(emptyList(), null)
            }
            val owned =
                capPrivateShareShelf(
                    List(rows.length().coerceAtMost(MAX_PENDING_SHARE_URIS)) { Uri.parse(rows.optString(it)) },
                    metadata,
                    limits(),
                )
            if (!json.has("documentUris")) return@synchronized PrivateShareShelfSnapshot(owned, null)
            val docRows = json.optJSONArray("documentUris")
            val ownedSet = owned.toSet()
            val docs =
                if (docRows == null) {
                    emptySet()
                } else {
                    (0 until docRows.length().coerceAtMost(MAX_PENDING_SHARE_URIS))
                        .map { Uri.parse(docRows.optString(it)) }
                        .filterTo(HashSet()) { it in ownedSet }
                }
            PrivateShareShelfSnapshot(owned, docs)
        }

    /**
     * Commits independent queued-send ownership before preparation or optimistic admission; storage failures
     * propagate.
     */
    fun holdSend(
        id: String,
        uris: List<Uri>,
        account: String? = null,
    ) = synchronized(privateShareLock) {
        writePrivateShareJson(
            File(root, "send-$id.lease"),
            JSONObject().put("account", account).put("uris", org.json.JSONArray(uris.filter(owns).map(Uri::toString))),
        )
    }

    /** Releases this send's reference once; only sources with no remaining request, shelf or send owner are deleted. */
    fun releaseSend(id: String) =
        synchronized(privateShareLock) {
            val file = File(root, "send-$id.lease")
            val rows = readPrivateShareJson(file)?.optJSONArray("uris")
            file.delete()
            if (rows != null) repeat(rows.length()) { deleteIfUnreferenced(Uri.parse(rows.optString(it))) }
        }

    /** The unresolved picker holds a separate lease until staging commits or cancellation finishes. */
    fun holdRequest(
        requestId: String,
        uris: List<Uri>,
    ) = synchronized(privateShareLock) {
        val owned = uris.filter(owns)
        if (owned.isEmpty()) {
            releaseRequest(requestId)
        } else {
            writePrivateShareJson(
                privateShareLeaseFile(root, "request", requestId),
                JSONObject().put("uris", org.json.JSONArray(owned.map(Uri::toString))),
            )
        }
    }

    /** Drops one picker/import reference without deleting another destination's or queued send's sources. */
    fun releaseRequest(requestId: String) =
        synchronized(privateShareLock) {
            val file = privateShareLeaseFile(root, "request", requestId)
            val uris = readPrivateShareJson(file)?.optJSONArray("uris")
            file.delete()
            if (uris != null) repeat(uris.length()) { deleteIfUnreferenced(Uri.parse(uris.optString(it))) }
        }

    /**
     * Removes superseded unresolved-request leases at serialized intake, preserving independent shelf/send
     * ownership.
     */
    fun releasePendingRequests() =
        synchronized(privateShareLock) {
            val uris =
                root
                    .listFiles()
                    .orEmpty()
                    .filter { it.name.startsWith("request-") && it.extension == "lease" }
                    .flatMap { file ->
                        val rows = readPrivateShareJson(file)?.optJSONArray("uris")
                        file.delete()
                        if (rows == null) emptyList() else List(rows.length()) { Uri.parse(rows.optString(it)) }
                    }
            uris.forEach(::deleteIfUnreferenced)
        }

    /**
     * Wipe only this account's destination/send ownership; shared bytes stay with their other owners. A lease is
     * dropped only after its unshared originals are gone, so a failed deletion keeps their identifiers for a retry.
     * Ownership is known only from a complete scan: a directory that cannot be listed or a lease that cannot be read
     * might name this account or hold one of its originals, so the call then deletes nothing and reports failure.
     * Returns whether every lease of the account and every original no other lease names is gone.
     */
    fun releaseAccount(account: String): Boolean =
        synchronized(privateShareLock) {
            require(account.isNotBlank())
            if (Files.notExists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return@synchronized true
            val listed = root.listFiles() ?: return@synchronized false
            val leases = listed.filter { it.extension == "lease" }.associateWith(::readPrivateShareJson)
            if (leases.containsValue(null)) return@synchronized false
            val released = leases.filterValues { it?.optString("account") == account }
            val others = (leases - released.keys).values.map(::leaseUris)
            val failed =
                released.values.flatMapTo(mutableSetOf(), ::leaseUris).filterTo(mutableSetOf()) { uri ->
                    others.none { uri in it } && !delete(Uri.parse(uri))
                }
            val leasesGone = released.map { (file, json) -> leaseUris(json).none(failed::contains) && deleteFile(file) }
            failed.isEmpty() && leasesGone.all { it }
        }

    /** Deletes a private original only after the locked lease scan proves no durable owner still names it. */
    private fun deleteIfUnreferenced(uri: Uri) {
        val referenced =
            root.listFiles().orEmpty().filter { it.extension == "lease" }.any { file ->
                readPrivateShareJson(file)?.optJSONArray("uris")?.let { rows ->
                    (0 until rows.length()).any { rows.optString(it) == uri.toString() }
                } == true
            }
        if (!referenced) delete(uri)
    }
}

/** The source URIs a lease names, empty when it cannot be read. */
private fun leaseUris(json: JSONObject?): List<String> {
    val rows = json?.optJSONArray("uris") ?: return emptyList()
    return List(rows.length()) { rows.optString(it) }
}
