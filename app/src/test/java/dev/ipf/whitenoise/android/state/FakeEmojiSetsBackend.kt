package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.EmojiSetFfi
import dev.ipf.marmotkit.EmojiSetInstallProgressFfi
import dev.ipf.marmotkit.EmojiSetInstallResultFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.UserEmojiListFfi
import kotlinx.coroutines.CompletableDeferred

/** A scripted backend for the emoji set controller: one stored set unless a test lists more. */
internal class FakeEmojiSetsBackend : EmojiSetsBackend {
    var set = emojiSetFixture()
    val install = FakeEmojiSetInstall()
    var removals = 0
    var newInstallCalls = 0
    var beforeCurrent: suspend () -> Unit = {}
    var beforeNewInstall: () -> Unit = {}

    var beforeSets: suspend () -> Unit = {}
    var onDiscover: suspend () -> Boolean = { true }
    var discoverCalls = 0

    /** The local listing when set; otherwise only [set]. */
    var listing: List<EmojiSetFfi>? = null

    /** Stored versions by coordinate that [current] returns instead of [set]. */
    val stored = mutableMapOf<String, EmojiSetFfi?>()

    /** The emoji list read; it can hold or fail one. */
    var onUserList: suspend () -> UserEmojiListFfi = { userEmojiList() }

    /** Allows preview tests to fail relay fetches while offline. */
    var onFetch: suspend (String) -> EmojiSetFfi = { set }

    /** Relay reads in call order, so tests can check discovery runs before the emoji list. */
    val relayReads = mutableListOf<String>()

    /** Snapshots the projection before [beforeSets], so a held read returns what it saw when it started. */
    override suspend fun sets(search: String?): List<EmojiSetFfi> {
        val snapshot = listing ?: listOf(set)
        beforeSets()
        return snapshot
    }

    /** Counts relay syncs; [onDiscover] can hold or fail one. */
    override suspend fun discover(search: String?): Boolean {
        discoverCalls++
        relayReads += "discover"
        return onDiscover()
    }

    /** Records the read, then answers with [onUserList]. */
    override suspend fun userList(): UserEmojiListFfi {
        relayReads += "userList"
        return onUserList()
    }

    override suspend fun fetch(input: String) = onFetch(input)

    /** Allows the metadata read to remain suspended while the screen closes. */
    override suspend fun current(coordinate: String): EmojiSetFfi? {
        beforeCurrent()
        return if (coordinate in stored) stored[coordinate] else set
    }

    override suspend fun cover(set: EmojiSetFfi) = byteArrayOf()

    override suspend fun emojiImage(
        set: EmojiSetFfi,
        shortcode: String,
    ) = byteArrayOf()

    override suspend fun installedEmojiImage(
        set: EmojiSetFfi,
        shortcode: String,
    ) = byteArrayOf()

    /** Exercises disposal before the new handle is attached to its controller. */
    override fun newInstall(): EmojiSetInstall {
        newInstallCalls++
        beforeNewInstall()
        return install
    }

    override suspend fun remove(coordinate: String) {
        removals++
        set = set.copy(installed = null)
    }
}

internal class FakeEmojiSetInstall : EmojiSetInstall {
    var report = EmojiSetInstallProgressFfi(0u, 2u, 0u)
    val attempts = mutableListOf<String>()
    val coordinates = mutableListOf<String>()
    val result = CompletableDeferred<EmojiSetInstallResultFfi>()
    var closed = false
    var cancelCalls = 0

    override suspend fun run(set: EmojiSetFfi): EmojiSetInstallResultFfi {
        attempts += set.eventIdHex
        coordinates += set.coordinate
        return result.await()
    }

    override fun progress() = report

    /** Records native cancellation and releases any pending run with its typed outcome. */
    override fun cancel() {
        cancelCalls++
        result.completeExceptionally(MarmotKitException.EmojiSetInstallCancelled())
    }

    override fun close() {
        closed = true
    }
}

/** An emoji list read with [sets], every relay answering unless [complete] says otherwise. */
internal fun userEmojiList(
    sets: List<EmojiSetFfi> = emptyList(),
    complete: Boolean = true,
    missing: List<String> = emptyList(),
) = UserEmojiListFfi(
    eventIdHex = if (sets.isEmpty() && missing.isEmpty()) null else "list",
    createdAt = null,
    ownEmoji = null,
    sets = sets,
    missingSetCoordinates = missing,
    complete = complete,
)
