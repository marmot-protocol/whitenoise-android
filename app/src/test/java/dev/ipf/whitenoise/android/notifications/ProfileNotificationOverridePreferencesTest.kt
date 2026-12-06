package dev.ipf.whitenoise.android.notifications

import android.content.Context
import dev.ipf.whitenoise.android.GatedPreferenceCommits
import dev.ipf.whitenoise.android.readWithoutWaiting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Persisted routing survives adapter recreation without storing profile data or crossing local accounts. */
@RunWith(RobolectricTestRunner::class)
class ProfileNotificationOverridePreferencesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val alice = "a".repeat(64)
    private val bob = "b".repeat(64)

    /** Thrown memory-first cleanup writes roll back across adapters and preserve the original error for retry. */
    @Test fun thrownAccountCleanupRestoresRoutingAndRemainsRetryable() {
        val preferences = context.getSharedPreferences("throwing-account-cleanup", Context.MODE_PRIVATE)
        val stable = ProfileNotificationOverridePreferences(context, preferences)
        val muted = ProfileNotificationOverride(ProfileNotificationMode.MUTED)
        val custom = ProfileNotificationOverride(ProfileNotificationMode.CUSTOM, ConversationVibrationPattern.DOUBLE)
        stable.set("removed", alice, muted)
        stable.set("removed", bob, custom)
        stable.set("retained", alice, custom)
        val writeFailure = IllegalStateException("Cleanup disk write failed")
        val rollbackFailure = IllegalStateException("Rollback disk write failed")
        var commits = 0
        val failing =
            ProfileNotificationOverridePreferences(
                context,
                object : android.content.SharedPreferences by preferences {
                    override fun edit(): android.content.SharedPreferences.Editor {
                        val editor = preferences.edit()
                        return object : android.content.SharedPreferences.Editor by editor {
                            override fun commit(): Boolean {
                                editor.commit()
                                throw if (commits++ == 0) writeFailure else rollbackFailure
                            }
                        }
                    }
                },
            )
        val revision = failing.state.value

        assertSame(writeFailure, assertThrows(IllegalStateException::class.java) { failing.clearAccount("removed") })
        assertEquals(muted, stable.get("removed", alice))
        assertEquals(custom, failing.get("removed", bob))
        assertEquals(custom, stable.get("retained", alice))
        assertEquals(revision, failing.state.value)
        assertEquals(2, commits)
        assertTrue(stable.clearAccount("removed"))
        assertEquals(ProfileNotificationOverride(), failing.get("removed", alice))
        assertEquals(ProfileNotificationOverride(), stable.get("removed", bob))
        assertEquals(custom, ProfileNotificationOverridePreferences(context, preferences).get("retained", alice))
    }

    /** Failed disk writes mutate SharedPreferences memory first; all adapters must retain the prior mute. */
    @Test fun failedSaveAndCleanupRestoreRoutingAcrossAdapters() {
        val delegate = context.getSharedPreferences("failing-profile-policy", android.content.Context.MODE_PRIVATE)
        val stable = ProfileNotificationOverridePreferences(context, delegate)
        val author = "a".repeat(64)
        stable.set("personal", author, ProfileNotificationOverride(ProfileNotificationMode.MUTED))
        val failing =
            ProfileNotificationOverridePreferences(
                context,
                object : android.content.SharedPreferences by delegate {
                    override fun edit(): android.content.SharedPreferences.Editor = FailingEditor(delegate.edit())
                },
            )
        assertFalse(failing.set("personal", author, ProfileNotificationOverride(ProfileNotificationMode.DEFAULT)))
        assertEquals(ProfileNotificationMode.MUTED, stable.get("personal", author).mode)
        assertEquals(ProfileNotificationMode.MUTED, failing.get("personal", author).mode)
        assertFalse(failing.clearAccount("personal"))
        assertEquals(ProfileNotificationMode.MUTED, stable.get("personal", author).mode)
        assertFalse(failing.set("other", author, ProfileNotificationOverride(ProfileNotificationMode.CUSTOM)))
        assertEquals(ProfileNotificationMode.DEFAULT, stable.get("other", author).mode)
        assertFalse(stable.hasChoice("other", author))
    }

    /** Emulates Android's memory-first commit and an unavailable disk, including failed rollback flushes. */
    private class FailingEditor(
        private val delegate: android.content.SharedPreferences.Editor,
    ) : android.content.SharedPreferences.Editor by delegate {
        override fun putString(
            key: String?,
            value: String?,
        ): android.content.SharedPreferences.Editor {
            delegate.putString(key, value)
            return this
        }

        override fun remove(key: String?): android.content.SharedPreferences.Editor {
            delegate.remove(key)
            return this
        }

        override fun commit(): Boolean {
            delegate.commit()
            return false
        }
    }

    /**
     * A recreated UI/background adapter reads the saved choice without applying it to another author or local
     * identity.
     */
    @Test fun restartAndCrossInstanceReadsPreserveOnlyTheSelectedAuthorAndAccount() {
        val background = ProfileNotificationOverridePreferences(context)
        val ui = ProfileNotificationOverridePreferences(context)
        val custom = ProfileNotificationOverride(ProfileNotificationMode.CUSTOM, ConversationVibrationPattern.DOUBLE)
        assertTrue(ui.set("personal", alice.uppercase(), custom))
        assertEquals(custom, background.get("personal", alice))
        assertEquals(custom, ProfileNotificationOverridePreferences(context).get("personal", alice))
        assertEquals(ProfileNotificationMode.DEFAULT, background.get("personal", bob).mode)
        assertEquals(ProfileNotificationMode.DEFAULT, background.get("work", alice).mode)
    }

    /**
     * Mute/default transitions preserve a chosen waveform; removing an account clears only its own hashed
     * namespace.
     */
    @Test fun muteAndResetKeepDormantWaveformAndAccountCleanupIsPrefixSafe() {
        val store = ProfileNotificationOverridePreferences(context)
        val selected = ProfileNotificationOverride(ProfileNotificationMode.CUSTOM, ConversationVibrationPattern.LONG)
        store.set("personal", alice, selected)
        store.set("personal-extra", alice, selected)
        store.set("personal", bob, selected)
        store.set("personal", alice, selected.copy(mode = ProfileNotificationMode.MUTED))
        assertEquals(ProfileNotificationMode.MUTED, store.get("personal", alice).mode)
        store.set("personal", alice, selected.copy(mode = ProfileNotificationMode.DEFAULT))
        assertEquals(ConversationVibrationPattern.LONG, store.get("personal", alice).vibration)
        assertTrue(store.clearAccount("personal"))
        assertEquals(ProfileNotificationOverride(), store.get("personal", alice))
        assertEquals(ProfileNotificationOverride(), store.get("personal", bob))
        assertEquals(selected, store.get("personal-extra", alice))
    }

    /** Authoritative account retention removes obsolete records while preserving every retained owner's choice. */
    @Test fun retentionRetriesFailedCleanupWithoutTouchingAnotherAccount() {
        val store = ProfileNotificationOverridePreferences(context)
        val choice = ProfileNotificationOverride(ProfileNotificationMode.MUTED)
        store.set("removed", alice, choice)
        store.set("retained", alice, choice)
        assertTrue(store.retainAccounts(listOf("retained")))
        val restarted = ProfileNotificationOverridePreferences(context)
        assertEquals(ProfileNotificationOverride(), restarted.get("removed", alice))
        assertEquals(choice, restarted.get("retained", alice))
    }

    /** A memory-first disk failure restores deleted choices for a later authoritative retry across adapters. */
    @Test fun failedRetentionReportsFailureAndRestoresRetryableChoices() {
        val preferences = context.getSharedPreferences("failed-retention", Context.MODE_PRIVATE)
        val stable = ProfileNotificationOverridePreferences(context, preferences)
        val choice = ProfileNotificationOverride(ProfileNotificationMode.MUTED)
        stable.set("removed", alice, choice)
        stable.set("retained", bob, choice)
        val failed =
            ProfileNotificationOverridePreferences(
                context,
                object : android.content.SharedPreferences by preferences {
                    override fun edit(): android.content.SharedPreferences.Editor = FailingEditor(preferences.edit())
                },
            )
        assertFalse(failed.retainAccounts(listOf("retained")))
        assertEquals(choice, stable.get("removed", alice))
        assertEquals(choice, stable.get("retained", bob))
        assertTrue(stable.retainAccounts(listOf("retained")))
        val restarted = ProfileNotificationOverridePreferences(context, preferences)
        assertEquals(ProfileNotificationOverride(), restarted.get("removed", alice))
        assertEquals(choice, restarted.get("retained", bob))
    }

    /** A newer account snapshot invalidates queued retention before it can prune newly accepted owners. */
    @Test fun supersededAccountSnapshotDoesNotPruneChoices() {
        val store = ProfileNotificationOverridePreferences(context)
        val choice = ProfileNotificationOverride(ProfileNotificationMode.MUTED)
        store.set("new-account", alice, choice)
        assertTrue(store.retainAccounts(emptyList()) { false })
        assertEquals(choice, store.get("new-account", alice))
    }

    /** Invalid public keys and revoked editor owners must not create even an inert preference entry. */
    @Test fun malformedIdentitiesAndExpiredOwnersCannotWrite() {
        val store = ProfileNotificationOverridePreferences(context)
        val mute = ProfileNotificationOverride(ProfileNotificationMode.MUTED)
        listOf("", " ", "a".repeat(63), "$alice ", "npub1someone").forEach {
            assertFalse(store.set("personal", it, mute))
            assertEquals(ProfileNotificationOverride(), store.get("personal", it))
        }
        assertFalse(store.set("personal", alice, mute) { false })
        assertEquals(ProfileNotificationOverride(), store.get("personal", alice))
    }

    /** A read never waits on a commit in flight, and sees the new choice only once that commit succeeds. */
    @Test fun readsSkipABlockedCommitAndSeeItOnlyAfterItSucceeds() {
        val (during, after) = readAroundBlockedSave("blocked-profile-policy-saved", succeeds = true)
        assertEquals(ProfileNotificationMode.MUTED, during.mode)
        assertEquals(ProfileNotificationMode.CUSTOM, after.mode)
    }

    /** A commit that fails after blocking leaves every read on the old choice throughout. */
    @Test fun readsKeepTheOldChoiceWhenABlockedCommitFails() {
        val (during, after) = readAroundBlockedSave("blocked-profile-policy-failed", succeeds = false)
        assertEquals(ProfileNotificationMode.MUTED, during.mode)
        assertEquals(ProfileNotificationMode.MUTED, after.mode)
    }

    /**
     * Mutes [alice], then saves a custom choice through a commit that waits after Android's memory-first write.
     * Returns what a second adapter reads while that commit waits and after it reports [succeeds].
     */
    private fun readAroundBlockedSave(
        name: String,
        succeeds: Boolean,
    ): Pair<ProfileNotificationOverride, ProfileNotificationOverride> {
        val delegate = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        ProfileNotificationOverridePreferences(context, delegate)
            .set("personal", alice, ProfileNotificationOverride(ProfileNotificationMode.MUTED))
        val gate = GatedPreferenceCommits(delegate)
        val writer = ProfileNotificationOverridePreferences(context, gate.preferences)
        val reader = ProfileNotificationOverridePreferences(context, gate.preferences)
        val custom = ProfileNotificationOverride(ProfileNotificationMode.CUSTOM, ConversationVibrationPattern.DOUBLE)
        val save = thread { writer.set("personal", alice, custom) }
        try {
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS))
            val during = readWithoutWaiting { reader.get("personal", alice) }
            gate.finish(succeeds)
            save.join(5_000)
            return during to reader.get("personal", alice)
        } finally {
            gate.finish(succeeds)
            save.join(5_000)
        }
    }

    /** The persisted routing index contains no raw account label or author key. */
    @Test fun persistedKeysContainOnlyBoundedHashes() {
        val key = checkNotNull(ProfileNotificationOverridePreferences.key("private-account", alice))
        assertTrue(key.matches(Regex("[0-9a-f]{64}\\.[0-9a-f]{64}")))
        assertFalse(key.contains("private-account"))
        assertFalse(key.contains(alice))
    }
}
