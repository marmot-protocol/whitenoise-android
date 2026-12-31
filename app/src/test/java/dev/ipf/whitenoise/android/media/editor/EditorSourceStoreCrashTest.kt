package dev.ipf.whitenoise.android.media.editor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ends the process before and after every write the source store makes. The next start reconciles against the leases
 * the saved sessions still use, and must then hold exactly those originals: none lost, and none left without a record,
 * because nothing could find such a file again.
 */
class EditorSourceStoreCrashTest {
    /** A crash at any write while staging an original leaves only the live originals and their records. */
    @Test
    fun aCrashWhileStoringAnOriginalLeavesNothingBehind() {
        crashAtEveryWrite(live = setOf(KEPT)) { store -> store.stageBytes(byteArrayOf(3)) }
    }

    /** A crash at any write while releasing an original leaves only the live originals and their records. */
    @Test
    fun aCrashWhileReleasingAnOriginalLeavesNothingBehind() {
        crashAtEveryWrite(live = setOf(KEPT)) { store -> store.release(DROPPED) }
    }

    /** A crash at any write during reconciliation leaves only the live originals and their records. */
    @Test
    fun aCrashWhileReconcilingLeavesNothingBehind() {
        crashAtEveryWrite(live = setOf(KEPT)) { store -> store.reconcile(setOf(KEPT)) }
    }

    /** A payload write failure cleans up its newly written record and leaves prior leases intact. */
    @Test
    fun aPayloadThatCannotBeStoredLeavesNoRecord() {
        val disk = Disk()
        val store = disk.open()
        disk.refusePayloads = true

        assertEquals(EditorSourceStageResult.Unavailable, store.stageBytes(byteArrayOf(3)))

        assertEquals(setOf(KEPT, DROPPED), disk.records.values.keys)
        assertEquals(setOf(KEPT, DROPPED), disk.payloads.values.keys)
    }

    /** An original the phone could not delete keeps its record, so the cleanup stays owed and the next one finds it. */
    @Test
    fun anOriginalThatCannotBeDeletedKeepsItsRecord() {
        val disk = Disk()
        val store = disk.open()
        disk.refuseDeletes = true

        assertNull(store.reconcile(setOf(KEPT)))
        assertFalse(store.release(DROPPED))
        assertEquals(setOf(KEPT, DROPPED), disk.records.values.keys)

        disk.refuseDeletes = false
        assertEquals(1, disk.open().reconcile(setOf(KEPT)))
        assertEquals(setOf(KEPT), disk.payloads.values.keys)
        assertEquals(setOf(KEPT), disk.records.values.keys)
    }

    /** Runs [change] once per write it makes, ending the process on either side of that write, then restarts. */
    private fun crashAtEveryWrite(
        live: Set<String>,
        change: (EditorSourceStore) -> Unit,
    ) {
        val writes = Disk().also { change(it.open()) }.writes
        assertTrue("the change must write", writes > 0)
        for (write in 1..writes) {
            for (applied in listOf(false, true)) {
                val disk = Disk()
                val store = disk.open()
                disk.crashAt = write
                disk.crashApplied = applied
                assertTrue(runCatching { change(store) }.exceptionOrNull() is ProcessEnded)
                disk.crashAt = 0

                val restarted = disk.open()
                restarted.reconcile(live)

                val at = "crash ${if (applied) "after" else "before"} write $write"
                assertEquals(at, live, disk.payloads.values.keys)
                assertEquals(at, live, disk.records.values.keys)
                assertArrayEquals(at, byteArrayOf(1), restarted.bytes(KEPT))
            }
        }
    }

    /** What survives a process: both stores, holding the [KEPT] and [DROPPED] originals. */
    private class Disk {
        val payloads = InMemoryEditorPayloads()
        val records = InMemoryEditorStrings()
        var writes = 0
        var crashAt = 0
        var crashApplied = false
        var refusePayloads = false
        var refuseDeletes = false

        init {
            val ids = listOf(KEPT, DROPPED).iterator()
            val seed = EditorSourceStore(payloads, records, newId = ids::next)
            seed.stageBytes(byteArrayOf(1))
            seed.stageBytes(byteArrayOf(2))
        }

        /** Opens the store as a new process does. */
        fun open(): EditorSourceStore {
            val store = EditorSourceStore(payloadWrites, recordWrites, newId = { "new" })
            store.prepare()
            return store
        }

        /** Intercepts each write to crash before or after [crashAt]. */
        private fun <T> write(apply: () -> T): T {
            writes += 1
            if (writes != crashAt) return apply()
            if (crashApplied) apply()
            throw ProcessEnded()
        }

        private val payloadWrites =
            object : EditorEncryptedPayloadStore by payloads {
                /** Stores one payload unless [refusePayloads] is set, intercepting crashes. */
                override fun put(
                    key: String,
                    bytes: ByteArray,
                ): Boolean = write { !refusePayloads && payloads.put(key, bytes) }

                /** Removes one payload unless [refuseDeletes] is set, intercepting crashes. */
                override fun remove(key: String): Boolean = write { !refuseDeletes && payloads.remove(key) }
            }

        private val recordWrites =
            object : EditorStringStore by records {
                /** Replaces all lease records, intercepting crashes. */
                override fun replaceAll(values: Map<String, String>): Boolean = write { records.replaceAll(values) }
            }
    }

    /** Stands in for the process ending. */
    private class ProcessEnded : Error()

    private companion object {
        const val KEPT = "kept"
        const val DROPPED = "dropped"
    }
}
