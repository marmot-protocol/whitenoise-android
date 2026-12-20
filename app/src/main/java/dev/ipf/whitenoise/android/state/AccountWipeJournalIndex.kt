package dev.ipf.whitenoise.android.state

/**
 * In-memory index of hashed wipe-journal filenames currently present on disk for one app-state instance.
 *
 * Fail-closed by construction: before the first directory listing seeds the index, or after any write/delete/list
 * failure invalidates it, [isKnownAbsent] returns false so activation falls back to the synchronized disk read.
 */
internal class AccountWipeJournalIndex {
    private val lock = Any()
    private var seeded = false
    private val activeFileNames = mutableSetOf<String>()

    /**
     * Names this process has written and not yet confirmed deleted. [seed] and [invalidate] leave them alone,
     * because a directory listing taken before a write can seed the index after that write lands.
     */
    private val pendingFileNames = mutableSetOf<String>()

    /** Whether the index has been seeded from a successful directory scan without a subsequent failure. */
    fun isSeeded(): Boolean = synchronized(lock) { seeded }

    /**
     * Returns true only when the directory has been scanned cleanly and no `.json`/`.json.bak` record exists for
     * [account], allowing [clearWipedDrafts] to skip disk I/O and mutex acquisition in O(1).
     */
    fun isKnownAbsent(account: String): Boolean {
        val fileName = accountWipeJournalFileName(account)
        return synchronized(lock) { seeded && fileName !in activeFileNames && fileName !in pendingFileNames }
    }

    /** Seeds the index with the complete set of `.json` record filenames observed in the journal directory. */
    fun seed(fileNames: Collection<String>) {
        synchronized(lock) {
            activeFileNames.clear()
            activeFileNames.addAll(fileNames)
            seeded = true
        }
    }

    /** Marks [fileName] as pending before committing a write so concurrent activations never bypass the journal. */
    fun markPending(fileName: String) {
        synchronized(lock) { pendingFileNames += fileName }
    }

    /** Removes [fileName] only after its base and backup files are confirmed deleted from disk. */
    fun markFinished(fileName: String) {
        synchronized(lock) {
            activeFileNames -= fileName
            pendingFileNames -= fileName
        }
    }

    /** Drops seeded confidence after any unknown disk error so later activations fail closed to a disk read. */
    fun invalidate() {
        synchronized(lock) {
            seeded = false
            activeFileNames.clear()
        }
    }
}

/** Deterministic hashed filename for [account]'s wipe-cleanup journal entry. */
internal fun accountWipeJournalFileName(account: String): String = "${attachmentIdentityDigest(account)}.json"

/** Reports whether [account] has an in-memory activation cleanup fallback whose journal write failed. */
internal fun hasUnrecordedActivationCleanup(account: String): Boolean =
    account in unrecordedAccountWipeRemovals ||
        account in unrecordedWipedEditorCleanups ||
        account in unrecordedSignedOutVoiceCleanups
