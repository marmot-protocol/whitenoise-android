package dev.ipf.whitenoise.android.ui.medialibrary

import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentPageFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.AttachmentRoleFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.nativeBoundary
import org.junit.Assert.assertTrue

/** Models the native slot/cursor contract without loading JNI or pretending to test SQLite eligibility. */
internal class GroupAttachmentFixture(
    var rows: List<AttachmentEntryFfi>,
    val size: Int = 13,
) : GroupAttachmentReader {
    var additions = 0
    var removals = 0
    var calls = 0
    var failNext = false
    var failVersion = false
    var beforePage: suspend () -> Unit = {}
    var versionCalls = 0
    var beforeVersion: suspend () -> Unit = {}
    val cursors = mutableListOf<FakeAttachmentCursor>()
    val versions = mutableListOf<FakeAttachmentVersion>()

    /** Exposes the scripted history through the app state's usual native dispatcher. */
    fun runtime(): AppMarmotRuntime {
        val unused = nativeBoundary { name, _ -> error("Unexpected attachment fixture call: $name") }
        val runtime =
            object : MarmotInterface by unused {
                /** Reads the next scripted page for the requested cursor. */
                override suspend fun attachmentHistoryPage(
                    account: String,
                    groupIdHex: String,
                    limit: UInt,
                    cursor: AttachmentHistoryCursor?,
                ): AttachmentPageReadFfi = page(cursor)

                /** Snapshots the fixture's current history revision. */
                override suspend fun attachmentHistoryVersion(
                    account: String,
                    groupIdHex: String,
                ): AttachmentHistoryVersion = version()
            }
        return AppMarmotRuntime("attachment-history-test", runtime)
    }

    /** Pages after a native-order slot key; generation changes invalidate every outstanding cursor. */
    override suspend fun page(cursor: AttachmentHistoryCursor?): AttachmentPageReadFfi {
        calls++
        beforePage()
        if (failNext) {
            failNext = false
            error("fixture failure")
        }
        val previous = cursor as? FakeAttachmentCursor
        if (previous != null && previous.generation != removals) return AttachmentPageReadFfi.RestartRequired
        val start = previous?.let { c -> rows.indexOfFirst { it.slotKey() == c.after } + 1 } ?: 0
        val entries = rows.drop(start).take(size)
        val more = start + entries.size < rows.size
        val next =
            if (more) {
                nativeStub(FakeAttachmentCursor::class.java).also {
                    it.after = entries.last().slotKey()
                    it.generation = removals
                    cursors += it
                }
            } else {
                null
            }
        return AttachmentPageReadFfi.Page(AttachmentPageFfi(entries, versionHandle(), next, more))
    }

    /** Independent version reads can fail without advancing the pager's retained baseline. */
    override suspend fun version(): AttachmentHistoryVersion {
        versionCalls++
        beforeVersion()
        if (failVersion) {
            failVersion = false
            error("version failure")
        }
        return versionHandle()
    }

    /** Allocates one independently owned version handle for each result. */
    private fun versionHandle(): FakeAttachmentVersion =
        nativeStub(FakeAttachmentVersion::class.java).also {
            it.additions = additions
            it.removals = removals
            versions += it
        }
}

/** Every cursor and version the fixture handed out was closed exactly once. */
internal fun assertAllHandlesClosed(source: GroupAttachmentFixture) {
    assertTrue(source.cursors.all { it.closes == 1 })
    assertTrue(source.versions.all { it.closes == 1 })
}

/** Opaque test cursor that records deterministic native-handle disposal. */
internal class FakeAttachmentCursor : AttachmentHistoryCursor(NoPointer) {
    var after: Pair<String, UInt>? = null
    var generation = 0
    var closes = 0

    override fun close() {
        closes++
    }
}

/** Opaque test version distinguishing additions from destructive changes. */
internal class FakeAttachmentVersion : AttachmentHistoryVersion(NoPointer) {
    var additions = 0
    var removals = 0
    var closes = 0

    override fun close() {
        closes++
    }

    override fun changeSince(previous: AttachmentHistoryVersion): AttachmentHistoryChangeFfi {
        check(closes == 0)
        val old = previous as FakeAttachmentVersion
        check(old.closes == 0)
        return when {
            removals != old.removals -> AttachmentHistoryChangeFfi.RESTART_REQUIRED
            additions != old.additions -> AttachmentHistoryChangeFfi.ADDITIONS
            else -> AttachmentHistoryChangeFfi.UNCHANGED
        }
    }
}

/** Avoids the generated JNI cleaner entirely, as in other binding-contract fixtures. */
@Suppress("UNCHECKED_CAST")
private fun <T> nativeStub(type: Class<T>): T {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
    return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(field.get(null), type) as T
}

/** Equal timestamps deliberately ensure tests cannot pass through timestamp sorting. */
internal fun historyEntry(
    id: Int,
    index: UInt = 0u,
    category: AttachmentCategoryFfi = AttachmentCategoryFfi.IMAGE,
    role: AttachmentRoleFfi = AttachmentRoleFfi.SHARED,
) = AttachmentEntryFfi(
    "message-$id",
    "source-$id",
    "sender",
    1_700_000_000u,
    1_700_000_000u,
    1u,
    category,
    role,
    MediaAttachmentOutcomeFfi.Accepted(
        index,
        MediaAttachmentReferenceFfi(
            emptyList(),
            "11".repeat(32),
            "22".repeat(32),
            "33".repeat(12),
            "photo-$id.png",
            "image/png",
            EncryptedMediaVersionFfi.V2,
            1u,
            null,
            null,
            null,
        ),
    ),
)
