package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

private const val POLL_MS = 5L

/** Longer than the app's 1.5 s refill delay. */
private const val SETTLED_MS = 2_500L

/** A refill waits up to one read gap, and one more when its read is discarded; the rest is for reading and settling. */
internal const val SETTLE_TIMEOUT_MS = 2 * SHORTCUT_CHANGE_READ_GAP_MS + SETTLED_MS + 5_000L

/** Covers the held foreground sample that ends just before the first settle. */
private const val SETTLE_LOOKBACK_MS = 6_000L

/** Records the full reads and the catch-up of one inactive account; everything else goes to the native runtime. */
internal class RuntimeProbe(
    private val native: Marmot,
    private val target: String,
) : MarmotInterface by native {
    val reads = CopyOnWriteArrayList<FullRead>()
    val holdRead = AtomicReference<HeldRead?>()
    val catchUp = AtomicReference<CatchUpProbe?>()

    /** Whether the target is already the account on screen, which separates its own reads from the switch's. */
    @Volatile var targetIsActive: () -> Boolean = { false }

    override suspend fun presentedChatList(
        accountRef: String,
        includeArchived: Boolean,
    ) = if (accountRef == target && includeArchived) {
        val read = FullRead(SystemClock.elapsedRealtime(), targetIsActive())
        reads.add(read)
        native.presentedChatList(accountRef, includeArchived).also { result ->
            holdRead.getAndSet(null)?.let { held ->
                check(held.versionAtReturn.complete(held.invalidationVersion()))
                check(held.read.complete(read))
                held.release.await()
            }
            read.content = result.rows.hashCode()
            check(read.rows.complete(result.rows.size))
        }
    } else {
        native.presentedChatList(accountRef, includeArchived)
    }

    override suspend fun catchUpAccounts() = observeCatchUp(catchUp.get())

    /** Holds the native catch-up for the probe and records its start and return. */
    private suspend fun observeCatchUp(probe: CatchUpProbe?) =
        if (probe == null) {
            native.catchUpAccounts()
        } else {
            val start = traceLines(probe.cursor, "op=sync_catch_up", "phase=account_catch_up_start").single()
            assertEquals("foreground", traceValue(start, "trigger"))
            check(probe.startMarker.complete(start))
            val entered = SystemClock.elapsedRealtime()
            delay(probe.holdMs)
            val nativeStart = SystemClock.elapsedRealtime()
            native.catchUpAccounts().also {
                check(probe.times.complete(CatchUpTimes(entered, nativeStart, SystemClock.elapsedRealtime())))
            }
        }
}

/** One read of the whole chat list, including archived chats. */
internal class FullRead(
    val startMs: Long,
    val targetWasActive: Boolean,
) {
    val rows = CompletableDeferred<Int>()

    /** Hash of the returned rows, set before [rows] completes, so two reads can be compared. */
    @Volatile var content = 0
}

/** Records why the inactive account's prepared list was dropped and waits until no refill is left to run. */
internal class RefillWatch(
    private val app: WhiteNoiseAppState,
    private val runtime: RuntimeProbe,
    private val target: String,
) {
    private val notes = CopyOnWriteArrayList<Pair<Long, String>>()

    @Volatile private var lastInvalidationMs = SystemClock.elapsedRealtime()

    /** Notes each change of the target's cache version and unread value. */
    suspend fun followCache() {
        var version = app.shortcutSwitchWarmCache.invalidationVersion(target)
        var unread = app.accountUnreadStore.values[target]
        while (currentCoroutineContext().isActive) {
            val newUnread = app.accountUnreadStore.values[target]
            if (newUnread != unread) note("unread:${brief(unread)}>${brief(newUnread)}")
            unread = newUnread
            val newVersion = app.shortcutSwitchWarmCache.invalidationVersion(target)
            if (newVersion != version) {
                lastInvalidationMs = SystemClock.elapsedRealtime()
                note("dropped:$version>$newVersion")
            }
            version = newVersion
            delay(POLL_MS)
        }
    }

    /** Notes each runtime event by type only. */
    suspend fun followEvents(native: Marmot) {
        val events = native.subscribeEvents()
        try {
            while (currentCoroutineContext().isActive) {
                val event = events.next() ?: break
                note("event:${event.javaClass.simpleName}")
            }
        } finally {
            events.destroy()
        }
    }

    /**
     * Waits for work left over from the foreground catch-up. A drop queues its refill 1.5 s later, or once the
     * account's read gap has passed. The cache is settled once it is filled and [SETTLED_MS] have passed without
     * another drop or an unfinished read.
     */
    suspend fun awaitSettled(): String {
        val began = SystemClock.elapsedRealtime()
        val readsBefore = runtime.reads.size
        val settled =
            withTimeoutOrNull(SETTLE_TIMEOUT_MS) {
                while (!isSettled(began)) delay(50L)
                true
            }
        check(settled == true) { "Refill did not settle: ${since(began - SETTLE_LOOKBACK_MS)}" }
        val waited = SystemClock.elapsedRealtime() - began
        val lateReads = runtime.reads.size - readsBefore
        return "waited_ms=$waited late_reads=$lateReads log=${since(began - SETTLE_LOOKBACK_MS)}"
    }

    /** Whether the cache is filled and nothing has dropped it for longer than the refill delay. */
    private fun isSettled(began: Long): Boolean =
        app.shortcutSwitchWarmCache.sizeForTest() == 1 &&
            SystemClock.elapsedRealtime() - maxOf(lastInvalidationMs, began) >= SETTLED_MS &&
            runtime.reads.all { it.rows.isCompleted }

    /** Notes and reads from [startMs] on, in ms relative to it, with a changed-content flag for each read. */
    fun since(startMs: Long): String {
        val reads = runtime.reads.toList()
        val readNotes =
            reads.mapIndexed { index, read ->
                val previous = reads.getOrNull(index - 1)
                val done = read.rows.isCompleted
                read.startMs to "read:done=$done,same_rows=${done && previous?.content == read.content}"
            }
        return (notes + readNotes)
            .filter { it.first >= startMs }
            .sortedBy { it.first }
            .joinToString("|") { (at, text) -> "+${at - startMs}:$text" }
            .replace(' ', '_')
            .ifEmpty { "none" }
    }

    /** Adds [text] with the current time. */
    private fun note(text: String) {
        notes += SystemClock.elapsedRealtime() to text
    }

    /** Unread count, freshness and manual mark of [value]. */
    private fun brief(value: AccountUnreadValue?): String {
        if (value == null) return "none"
        return "${value.unreadCount}/${value.freshness}/${value.hasManualUnread}"
    }
}

/** Time to the first frame of one switch and the full reads made after it. */
internal data class SwitchSample(
    val elapsedMs: Long,
    val readsAfterSwitch: Int,
)

/** Parks one finished read until the test has outdated it. */
internal class HeldRead(
    val invalidationVersion: () -> Long,
) {
    val read = CompletableDeferred<FullRead>()
    val release = CompletableDeferred<Unit>()
    val versionAtReturn = CompletableDeferred<Long>()
}

/** Holds one foreground catch-up for [holdMs] and collects its times. */
internal class CatchUpProbe(
    val cursor: Int,
    val holdMs: Long,
) {
    val startMarker = CompletableDeferred<String>()
    val times = CompletableDeferred<CatchUpTimes>()
}

/** When the catch-up was requested, reached the native runtime and returned. */
internal data class CatchUpTimes(
    val entered: Long,
    val nativeStart: Long,
    val returned: Long,
)

/** The two seeded accounts and the chat they share. */
internal data class FixtureChat(
    val active: AccountSummaryFfi,
    val inactive: AccountSummaryFfi,
    val group: String,
) {
    val accounts = listOf(active, inactive)
}

/** Performance lines after [cursor] that contain every one of [fields]. */
internal fun traceLines(
    cursor: Int,
    vararg fields: String,
): List<String> =
    PerformanceDiagnostics.exportLines().drop(cursor).filter { row ->
        val tokens = row.split(' ')
        fields.all { it in tokens }
    }

/** Value of [key] in one performance line. */
internal fun traceValue(
    row: String,
    key: String,
): String = row.split(' ').single { it.startsWith("$key=") }.substringAfter('=')
