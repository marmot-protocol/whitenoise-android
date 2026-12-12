package dev.ipf.whitenoise.android.audio

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
class DictationDiagnosticStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun schemaRetainsFinishTimingDurationsAndDropsUnknownFields() {
        val parsed =
            requireNotNull(
                DictationDiagnosticSchema.parse(
                    "event=finish_timing action=send tap_to_capture_closed_ms=12 tap_to_last_result_ms=640 " +
                        "tap_to_transcript_ready_ms=700 generations_after_tap=2 " +
                        "retries_after_tap=1 settle_wait_ms=50 audio_ms=4300 session=3",
                ),
            )
        assertEquals(
            mapOf(
                "event" to "finish_timing",
                "action" to "send",
                "tap_to_capture_closed_ms" to 12L,
                "tap_to_last_result_ms" to 640L,
                "tap_to_transcript_ready_ms" to 700L,
                "generations_after_tap" to 2L,
                "retries_after_tap" to 1L,
                "settle_wait_ms" to 50L,
                "audio_ms" to 4300L,
                "session" to 3L,
            ),
            parsed.fields,
        )
        assertEquals(0L, parsed.filteredFields)
        assertEquals("paste", event("event=finish_timing action=paste")["action"])
        assertEquals(700L, event("event=finish_timing tap_to_delivered_ms=700")["tap_to_delivered_ms"])
        val dropped =
            requireNotNull(
                DictationDiagnosticSchema.parse(
                    "event=finish_timing action=PRIVATE tap_to_delivered_ms=x transcript=hi",
                ),
            )
        assertEquals(mapOf("event" to "finish_timing"), dropped.fields)
        assertEquals(3L, dropped.filteredFields)
    }

    @Test
    fun schemaDropsContentIdentifiersAndFreeFormValues() {
        val fields =
            event(
                "event=failure_recovery session=2 failure=TimedOut has_text=true " +
                    "transcript=PRIVATE_WORDS account=PRIVATE_ACCOUNT reason=PRIVATE_REASON " +
                    "provider=PRIVATE_PROVIDER type=PRIVATE_CLASS",
            )
        assertEquals("TimedOut", fields["failure"])
        assertEquals(true, fields["has_text"])
        assertEquals("other", fields["type"])
        assertFalse(fields.toString().contains("PRIVATE"))
        assertNull(DictationDiagnosticSchema.fields("event=PRIVATE_EVENT reason=TimedOut"))
        val captureFailure = event("event=caller_audio_closed reason=read=-3")
        assertEquals("read_failed", captureFailure["reason"])
        assertEquals(-3, captureFailure["read_code"])
    }

    @Test
    fun sendOutcomesKeepTheOriginalSession() {
        for (outcome in listOf("durably_accepted", "terminal_failure")) {
            val fields = event("event=send_outcome outcome=$outcome session=7 active_session=8")
            assertEquals(outcome, fields["outcome"])
            assertEquals(7L, fields["session"])
        }
    }

    @Test
    fun emittedRetryAndLifecycleFieldsSurviveTheClosedSchema() {
        val examples =
            mapOf(
                "event=recognizer_restart_scheduled reason=provider_disconnected retry=2" to
                    mapOf("reason" to "provider_disconnected", "retry" to 2L),
                "event=foreground_service_start requested=true" to mapOf("requested" to true),
                "event=retry path=retained_transcript" to mapOf("path" to "retained_transcript"),
                "event=completion_action reason=already_finishing" to mapOf("reason" to "already_finishing"),
                "event=completion_action action=SendOnFinish source=explicit accepted=true" to
                    mapOf("action" to "SendOnFinish", "source" to "explicit", "accepted" to true),
                "event=completion_action action=PasteIntoDraft source=automatic accepted=true" to
                    mapOf("action" to "PasteIntoDraft", "source" to "automatic", "accepted" to true),
                "event=failure_recovery failure=SendBlocked" to mapOf("failure" to "SendBlocked"),
                "event=recovery_owner_release outcome=parked" to mapOf("outcome" to "parked"),
                "event=recovery_owner_release outcome=protected" to mapOf("outcome" to "protected"),
                "event=callback_error failure=NoMatch generation=2" to
                    mapOf("failure" to "NoMatch", "generation" to 2L),
                "event=caller_audio_retry_exhausted attempts=3 action=retain" to
                    mapOf("attempts" to 3L, "action" to "retain"),
                "event=caller_audio_chunk_fed chunk=5 first_sample=120 last_sample=140 " +
                    "replay_parts=1 replay_bytes=320000 new_bytes=93436 bytes=413436" to
                    mapOf(
                        "chunk" to 5L,
                        "first_sample" to 120L,
                        "last_sample" to 140L,
                        "replay_parts" to 1L,
                        "replay_bytes" to 320000L,
                        "new_bytes" to 93436L,
                        "bytes" to 413436L,
                    ),
                "event=caller_audio_silence_acknowledged action=advance" to mapOf("action" to "advance"),
                "event=silence_check_complete silence_ms=1000 speech_seen=false" to
                    mapOf("silence_ms" to 1000L, "speech_seen" to false),
                "event=target_validation source=draft_only" to mapOf("source" to "draft_only"),
                "event=app_record_audio_permission granted=true" to mapOf("granted" to true),
            )
        listOf("result", "permission", "provider_disconnected", "no_speech_advanced", "short_settle_disconnect")
            .forEach { reason ->
                assertSchemaAllows("event=recognizer_restart_scheduled reason=$reason", mapOf("reason" to reason))
            }
        assertEquals("local", event("event=target_validation source=local")["source"])
        examples.forEach(::assertSchemaAllows)
    }

    @Test
    fun finalTailAndFocusDecisionsSurviveTheClosedSchema() {
        mapOf(
            "event=caller_audio_tail_dropped failure=NoMatch reason=silence" to
                mapOf("failure" to "NoMatch", "reason" to "silence"),
            "event=audio_focus_lost_after_finish action=continued" to mapOf("action" to "continued"),
        ).forEach(::assertSchemaAllows)
    }

    @Test
    fun callerAudioProvenanceSurvivesWithoutTranscriptOrProviderIdentity() {
        val parsed =
            requireNotNull(
                DictationDiagnosticSchema.parse(
                    "event=caller_audio_chunk_fed chunk=5 first_sample=120 last_sample=140 " +
                        "replay_parts=1 replay_bytes=320000 new_bytes=93436 bytes=413436 " +
                        "transcript=PRIVATE_WORDS provider=PRIVATE_PROVIDER",
                ),
            )
        assertEquals(2L, parsed.filteredFields)
        assertEquals(1L, parsed.fields["replay_parts"])
        assertEquals(320000L, parsed.fields["replay_bytes"])
        assertEquals(93436L, parsed.fields["new_bytes"])
        assertEquals(413436L, parsed.fields["bytes"])
        assertFalse(parsed.fields.toString().contains("PRIVATE"))
    }

    @Test
    fun filteredAndDroppedCountsResetOnlyAfterSuccessfulClear() {
        DictationDiagnosticRecorder(newStore()).use { recorder ->
            recorder.setEnabled(true)
            recorder.record("event=session_started transcript=PRIVATE")
            recorder.record("event=PRIVATE_UNKNOWN")
            assertFalse(
                recorder
                    .snapshot()
                    .values
                    .joinToString { it.decodeToString() }
                    .contains("PRIVATE"),
            )
            val manifest = manifest(recorder.snapshot())
            assertEquals(1L, manifest.getLong("filtered_fields_in_process"))
            assertEquals(1L, manifest.getLong("dropped_in_process"))
            assertTrue(recorder.clear())
            val cleared = manifest(recorder.snapshot())
            assertEquals(0L, cleared.getLong("filtered_fields_in_process"))
            assertEquals(0L, cleared.getLong("dropped_in_process"))
        }
    }

    @Test
    fun oversizedStoreProducesUnavailableManifestAndCanBeCleared() {
        val directory = folder.newFolder()
        File(directory, "dictation-current.jsonl").writeText("PRIVATE".repeat(40_000))
        DictationDiagnosticRecorder(newStore(directory)).use { recorder ->
            val snapshot = recorder.snapshot()
            assertEquals(setOf("dictation-manifest.json"), snapshot.keys)
            val manifest = snapshot.values.single().decodeToString()
            assertFalse(manifest.contains("PRIVATE"))
            assertEquals("store_failed", JSONObject(manifest).getString("snapshot_failure"))
            assertTrue(recorder.clear())
            assertEquals("bounded_local_history", manifest(recorder.snapshot()).getString("coverage"))
        }
    }

    @Test
    fun partialFirstRecordIsRemovedAndFutureCollectionRecovers() {
        val directory = folder.newFolder()
        val store = newStore(directory)
        listOf("", "{\"time_ms\":").forEach { damaged ->
            File(directory, "dictation-current.jsonl").writeText(damaged)
            store.append(event("event=session_started session=1"))
            val record = JSONObject(store.snapshot(true, 0).getValue("dictation-current.jsonl").decodeToString())
            assertEquals("session_started", record.getString("event"))
        }
        assertEquals(2L, manifest(store.snapshot(true, 0)).getLong("invalid_files_in_process"))
        assertTrue(store.clear())
        assertEquals(0L, manifest(store.snapshot(true, 0)).getLong("invalid_files_in_process"))
    }

    @Test
    fun restartRetainsHistoryAndDistinctProcessCorrelation() {
        val directory = folder.newFolder()
        newStore(directory).append(event("event=session_started session=1"))
        val second = newStore(directory, revision = "abcdef013")
        second.append(event("event=session_finished session=1 outcome=completed"))
        val snapshot = second.snapshot(false, 0)
        val lines =
            snapshot
                .getValue("dictation-current.jsonl")
                .decodeToString()
                .trim()
                .lines()
        assertEquals(2, lines.size)
        assertNotEquals(JSONObject(lines[0]).getString("process"), JSONObject(lines[1]).getString("process"))
        assertEquals("abcdef013", JSONObject(lines[1]).getString("app_revision"))
        assertEquals(false, manifest(snapshot).getBoolean("collection_enabled"))
    }

    @Test
    fun rotationBoundsBytesAndClearRemovesBothFiles() {
        val store = DictationDiagnosticStore(folder.newFolder(), "abcdef012", maxBytes = 500)
        repeat(40) { store.append(event("event=caller_audio_progress bytes=$it")) }
        val snapshot = store.snapshot(true, 3)
        val files = snapshot.filterKeys { it.endsWith(".jsonl") }
        assertEquals(2, files.size)
        assertTrue(files.values.all { it.size <= 500 })
        assertEquals(3, manifest(snapshot).getInt("dropped_in_process"))
        assertTrue(store.clear())
        assertFalse(store.clear())
        assertTrue(store.snapshot(true, 0).keys.none { it.endsWith(".jsonl") })
    }

    @Test
    fun expiredHistoryIsRemovedBeforeExport() {
        val directory = folder.newFolder()
        var now = System.currentTimeMillis()
        val store = DictationDiagnosticStore(directory, "abcdef012", nowMillis = { now }, retentionMillis = 1000)
        store.append(event("event=session_started session=1"))
        now += 2000
        assertTrue(File(directory, "dictation-current.jsonl").setLastModified(now))
        assertTrue(store.snapshot(false, 0).keys.none { it.endsWith(".jsonl") })
    }

    @Test(expected = IOException::class)
    fun exportRejectsSymlinkedDiagnosticFile() {
        val directory = folder.newFolder()
        val external = folder.newFile().apply { writeText("PRIVATE") }
        Files.createSymbolicLink(File(directory, "dictation-current.jsonl").toPath(), external.toPath())
        newStore(directory).snapshot(false, 0)
    }

    @Test
    fun continuedCollectionDoesNotExtendOldRecordsRetention() {
        var now = System.currentTimeMillis()
        val store = DictationDiagnosticStore(folder.newFolder(), "abcdef012", { now }, retentionMillis = 1000)
        store.append(event("event=session_started session=1"))
        now += 500
        store.append(event("event=session_started session=2"))
        now += 600
        store.append(event("event=session_started session=3"))
        val lines =
            store
                .snapshot(true, 0)
                .getValue("dictation-current.jsonl")
                .decodeToString()
                .trim()
                .lines()
        assertEquals(1, lines.size)
        assertEquals(3, JSONObject(lines.single()).getInt("session"))
    }

    @Test
    fun collectionStartsDisabledAndRevocationPreservesExistingHistory() {
        DictationDiagnosticRecorder(newStore()).use { recorder ->
            recorder.record("event=session_started session=1")
            assertTrue(recorder.snapshot().keys.none { it.endsWith(".jsonl") })
            recorder.setEnabled(true)
            recorder.record("event=session_started session=2")
            val recorded = recorder.snapshot().getValue("dictation-current.jsonl").decodeToString()
            recorder.setEnabled(false)
            recorder.record("event=session_started session=3")
            assertEquals(recorded, recorder.snapshot().getValue("dictation-current.jsonl").decodeToString())
            assertTrue(recorder.clear())
        }
    }

    @Test
    fun writerFailureIsCountedInExportWithoutCrashingTheProducer() {
        val store = DictationDiagnosticStore(folder.newFolder(), "abcdef012", maxBytes = 32)
        DictationDiagnosticRecorder(store).use { recorder ->
            recorder.setEnabled(true)
            recorder.record("event=session_started session=1")
            val manifest = manifest(recorder.snapshot())
            assertEquals(1, manifest.getInt("dropped_in_process"))
            assertEquals(0, manifest.getInt("files"))
        }
    }

    @Test
    fun rejectedEventIsCountedWithoutPersistingItsContent() {
        DictationDiagnosticRecorder(newStore()).use { recorder ->
            recorder.setEnabled(true)
            recorder.record("event=PRIVATE_UNKNOWN transcript=PRIVATE_SPEECH")
            val snapshot = recorder.snapshot()
            val manifest = snapshot.getValue("dictation-manifest.json").decodeToString()
            assertEquals(1, JSONObject(manifest).getInt("dropped_in_process"))
            assertTrue(snapshot.keys.none { it.endsWith(".jsonl") })
            assertFalse(manifest.contains("PRIVATE"))
        }
    }

    @Test
    fun saturatedExportReturnsExplicitUnavailableManifest() {
        unavailableSnapshot(queueCapacity = 1, timeoutSeconds = 5, saturate = true, reason = "queue_full")
    }

    @Test
    fun blockedExportReturnsExplicitTimeoutManifest() {
        unavailableSnapshot(queueCapacity = 2, timeoutSeconds = 0, saturate = false, reason = "barrier_timeout")
    }

    private fun unavailableSnapshot(
        queueCapacity: Int,
        timeoutSeconds: Long,
        saturate: Boolean,
        reason: String,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store =
            DictationDiagnosticStore(folder.newFolder(), "abcdef012", nowMillis = {
                entered.countDown()
                release.awaitSignal()
                System.currentTimeMillis()
            })
        DictationDiagnosticRecorder(store, queueCapacity, timeoutSeconds).use { recorder ->
            try {
                recorder.setEnabled(true)
                recorder.record("event=session_started session=1")
                entered.awaitSignal()
                if (saturate) recorder.record("event=session_started session=2")
                val snapshot = recorder.snapshot()
                val manifest = manifest(snapshot)
                assertEquals(setOf("dictation-manifest.json"), snapshot.keys)
                assertEquals("snapshot_unavailable", manifest.getString("coverage"))
                assertEquals(reason, manifest.getString("snapshot_failure"))
                assertEquals(0, manifest.getInt("files"))
            } finally {
                release.countDown()
            }
        }
    }

    private fun newStore(
        directory: File = folder.newFolder(),
        revision: String = "abcdef012",
    ) = DictationDiagnosticStore(directory, revision)

    private fun manifest(snapshot: Map<String, ByteArray>): JSONObject {
        val raw = snapshot.getValue("dictation-manifest.json").decodeToString()
        return JSONObject(raw)
    }

    private fun assertSchemaAllows(
        event: String,
        expected: Map<String, Any>,
    ) {
        val parsed = requireNotNull(DictationDiagnosticSchema.parse(event))
        expected.forEach { (key, value) -> assertEquals(event, value, parsed.fields[key]) }
        assertEquals(event, 0L, parsed.filteredFields)
    }

    private fun event(value: String): Map<String, Any> = requireNotNull(DictationDiagnosticSchema.fields(value))
}
