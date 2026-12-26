package dev.ipf.whitenoise.android.state

import android.app.Application
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.media.editor.EditorAttachmentSession
import dev.ipf.whitenoise.android.media.editor.EditorEncryptedPayloadStore
import dev.ipf.whitenoise.android.media.editor.EditorSessionPhase
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.EditorSourceStageResult
import dev.ipf.whitenoise.android.media.editor.EditorSourceStore
import dev.ipf.whitenoise.android.media.editor.EditorStringStore
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Issue #5965: the photo-editor source key is shared by every account, so a wipe retires it, and every payload it
 * sealed, only once no account's draft still holds a source.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountWipeEditorSourceKeyTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val payloads = ClearCountingPayloads()
    private val sessions = EditorSessionStore(MapEditorStrings())
    private val sources = EditorSourceStore(payloads, MapEditorStrings())

    /** Wiping the last account with photo drafts clears the source payloads and retires their keys. */
    @Test
    fun wipingTheLastAccountWithPhotoSourcesRetiresTheSourceKey() {
        holdSource(WIPED, byteArrayOf(1))

        val result = state().purgeWipedAccountEditorState(WIPED)

        assertTrue(result.complete)
        assertEquals(1, payloads.clears)
    }

    /** Wiping one account keeps the key while another account's draft still holds a source. */
    @Test
    fun wipingAnAccountKeepsTheSourceKeyWhileAnotherAccountHoldsASource() {
        holdSource(WIPED, byteArrayOf(1))
        holdSource(SURVIVING, byteArrayOf(2))

        val result = state().purgeWipedAccountEditorState(WIPED)

        assertTrue(result.complete)
        assertEquals(0, payloads.clears)
        assertEquals(1, payloads.entries.size)
    }

    /** A payload the wipe could not delete leaves the cleanup incomplete, so it is retried. */
    @Test
    fun aFailedClearLeavesTheWipeCleanupIncomplete() {
        holdSource(WIPED, byteArrayOf(1))
        payloads.failClear = true

        val result = state().purgeWipedAccountEditorState(WIPED)

        assertFalse(result.complete)
    }

    /** Stores [bytes] as a source and records a pending editor session of [account] that holds it. */
    private fun holdSource(
        account: String,
        bytes: ByteArray,
    ) {
        val lease = (sources.stageBytes(bytes) as EditorSourceStageResult.Success).lease
        val session =
            EditorAttachmentSession(
                accountRef = account,
                groupIdHex = GROUP,
                attachmentId = "att-$account",
                attachmentDigest = "digest-$account",
                sourceLeaseId = lease.id,
                qualityPreference = "standard",
                recipe = PhotoEditRecipe.Original,
                phase = EditorSessionPhase.Pending,
                updatedAtMs = 1L,
            )
        assertTrue(sessions.savePending(session))
    }

    /** App state whose editor stores are this test's in-memory ones. */
    private fun state(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(account(WIPED), account(SURVIVING)),
            activeAccountRef = WIPED,
        ).also { state ->
            listOf("editorSessionStore" to sessions, "editorSourceStore" to sources).forEach { (name, store) ->
                WhiteNoiseAppState::class.java
                    .getDeclaredField(name)
                    .apply { isAccessible = true }
                    .set(state, store)
            }
        }

    /** A locally signing account summary named [label]. */
    private fun account(label: String): AccountSummaryFfi {
        val id = label.hashCode().toUInt().toString(16)
        return StateRecords.accountSummary(label = label, accountIdHex = id)
    }

    private companion object {
        const val WIPED = "wiped-account"
        const val SURVIVING = "surviving-account"
        const val GROUP = "aa11bb22"
    }
}

/** In-memory [EditorStringStore]. */
private class MapEditorStrings : EditorStringStore {
    private var values = mapOf<String, String>()

    /** Every stored value. */
    override fun readAll(): Map<String, String> = values

    /** Replaces every stored value. */
    override fun replaceAll(values: Map<String, String>): Boolean {
        this.values = values.toMap()
        return true
    }

    /** Removes every stored value. */
    override fun clear() {
        values = emptyMap()
    }
}

/** In-memory payloads that count clears, which retire the source key in the app's store. */
private class ClearCountingPayloads : EditorEncryptedPayloadStore {
    val entries = linkedMapOf<String, ByteArray>()
    var clears = 0
    var failClear = false

    /** Nothing to load. */
    override fun prepare() = Unit

    /** Whether [key] is stored. */
    override fun contains(key: String): Boolean = key in entries

    /** A copy of [key]'s bytes. */
    override fun get(key: String): ByteArray? = entries[key]?.copyOf()

    /** Stores a copy of [bytes]. */
    override fun put(
        key: String,
        bytes: ByteArray,
    ): Boolean {
        entries[key] = bytes.copyOf()
        return true
    }

    /** Removes [key]. */
    override fun remove(key: String): Boolean {
        entries.remove(key)
        return true
    }

    override fun retainOnly(keys: Set<String>): Boolean {
        entries.keys.retainAll(keys)
        return true
    }

    /** Counts a clear, or fails one while [failClear] is set. */
    override fun clear() {
        check(!failClear) { "clear failed" }
        clears += 1
        entries.clear()
    }
}
