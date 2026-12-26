package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The chat list's reminder to save the private key (#4279): who is reminded, what retires it, and per account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PrivateKeyRemindersTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences = context.getSharedPreferences("private-key-reminders-test", Context.MODE_PRIVATE)

    /** A Sign up account that holds its key and has a conversation is reminded. */
    @Test
    fun signUpAccountWithAConversationIsReminded() {
        val reminders = PrivateKeyReminders(preferences)
        reminders.recordSignUp(SIGNED_UP)
        assertEquals(PrivateKeyReminderStage.Pending, reminders.stage(SIGNED_UP))
        assertTrue(reminders.shows(account(SIGNED_UP), hasConversations = true))
    }

    /** Imported, Amber and remote-signer accounts never pass through Sign up, so they carry no flag and see nothing. */
    @Test
    fun accountsNotCreatedBySignUpAreNeverReminded() {
        val reminders = PrivateKeyReminders(preferences)
        reminders.recordSignUp(SIGNED_UP)
        assertNull(reminders.stage(IMPORTED))
        assertFalse(reminders.shows(account(IMPORTED), hasConversations = true))
        assertFalse(reminders.shows(account(AMBER, local = false, external = true), hasConversations = true))
        assertFalse(reminders.shows(account(REMOTE, local = false, external = true), hasConversations = true))
        assertFalse(reminders.shows(null, hasConversations = true))
    }

    /** A recorded account that no longer signs with a key held here, or is signed out, is not reminded either. */
    @Test
    fun recordedAccountWithoutItsOwnKeyIsNotReminded() {
        val reminders = PrivateKeyReminders(preferences)
        reminders.recordSignUp(SIGNED_UP)
        assertFalse(reminders.shows(account(SIGNED_UP, local = false, external = true), hasConversations = true))
        assertFalse(reminders.shows(account(SIGNED_UP, local = false), hasConversations = true))
        assertFalse(reminders.shows(account(SIGNED_UP, signedOut = true), hasConversations = true))
    }

    /** Before the first conversation there is nothing yet worth keeping, so the reminder waits. */
    @Test
    fun accountWithoutConversationsIsNotRemindedYet() {
        val reminders = PrivateKeyReminders(preferences)
        reminders.recordSignUp(SIGNED_UP)
        assertFalse(reminders.shows(account(SIGNED_UP), hasConversations = false))
        assertTrue(reminders.shows(account(SIGNED_UP), hasConversations = true))
    }

    /**
     * Older versions stored a clipboard copy and a file export alike as `Saved`, so that stored value cannot prove a
     * durable copy. A wipe treats it as no saved copy, the safer reading for the key, and the reminder stays retired.
     */
    @Test
    fun aSavedStageFromAnOlderVersionStillGetsTheBackupStep() {
        assertTrue(preferences.edit().putString("private_key_reminder.$SIGNED_UP", "Saved").commit())
        val reminders = PrivateKeyReminders(preferences)
        assertTrue("an older saved stage may be a clipboard copy", reminders.noSavedCopyRecorded(account(SIGNED_UP)))
        assertFalse(reminders.shows(account(SIGNED_UP), hasConversations = true))
    }

    /**
     * A clipboard copy retires the reminder but records no saved copy, so a wipe still offers the backup step. A key
     * file then records the saved copy, and a later copy never takes it back (#6379).
     */
    @Test
    fun aClipboardCopyRetiresTheReminderButIsNoSavedCopy() {
        val reminders = PrivateKeyReminders(preferences)
        reminders.recordSignUp(SIGNED_UP)
        reminders.markKeyCopied(SIGNED_UP)
        assertEquals(PrivateKeyReminderStage.Copied, PrivateKeyReminders(preferences).stage(SIGNED_UP))
        assertFalse(reminders.shows(account(SIGNED_UP), hasConversations = true))
        assertTrue(reminders.noSavedCopyRecorded(account(SIGNED_UP)))
        reminders.markKeySaved(SIGNED_UP)
        reminders.markKeyCopied(SIGNED_UP)
        assertEquals(PrivateKeyReminderStage.Saved, reminders.stage(SIGNED_UP))
        assertFalse(reminders.noSavedCopyRecorded(account(SIGNED_UP)))
    }

    /** Not now and a saved key file each retire the reminder, and it stays retired after a restart. */
    @Test
    fun notNowAndSavingTheKeyRetireTheReminderForGood() {
        PrivateKeyReminders(preferences).apply {
            recordSignUp(SIGNED_UP)
            recordSignUp(OTHER)
            dismiss(SIGNED_UP)
            markKeySaved(OTHER)
        }
        val restarted = PrivateKeyReminders(preferences)
        assertEquals(PrivateKeyReminderStage.Dismissed, restarted.stage(SIGNED_UP))
        assertEquals(PrivateKeyReminderStage.Saved, restarted.stage(OTHER))
        assertFalse(restarted.shows(account(SIGNED_UP), hasConversations = true))
        assertFalse(restarted.shows(account(OTHER), hasConversations = true))
    }

    /** A copy or export after Not now records the saved copy, so a later wipe is not warned wrongly (#6379). */
    @Test
    fun savingTheKeyAfterNotNowRecordsTheSavedCopy() {
        PrivateKeyReminders(preferences).apply {
            recordSignUp(SIGNED_UP)
            dismiss(SIGNED_UP)
            markKeySaved(SIGNED_UP)
            // Not now after a save cannot hide the saved copy again.
            dismiss(SIGNED_UP)
        }
        val restarted = PrivateKeyReminders(preferences)
        assertEquals(PrivateKeyReminderStage.Saved, restarted.stage(SIGNED_UP))
        assertFalse(restarted.shows(account(SIGNED_UP), hasConversations = true))
    }

    /**
     * Saving the key of an account Sign up never recorded, such as an imported one, records the saved copy without
     * ever reminding, and Not now on such an account records nothing.
     */
    @Test
    fun savingAnUnrecordedAccountsKeyRecordsTheCopyWithoutAReminder() {
        val reminders = PrivateKeyReminders(preferences)
        reminders.markKeySaved(IMPORTED)
        reminders.dismiss(AMBER)
        assertEquals(PrivateKeyReminderStage.Saved, reminders.stage(IMPORTED))
        assertFalse(reminders.shows(account(IMPORTED), hasConversations = true))
        assertNull(reminders.stage(AMBER))
    }

    /**
     * A wipe gets the backup step for every key stored on this device without a recorded saved copy: pending, put
     * off with Not now, or with no stage at all, which is unknown rather than saved (#6379). A key held by a signer
     * is not stored here, so its wipe has nothing to back up.
     */
    @Test
    fun wipeGetsTheBackupStepForEveryLocalKeyWithoutASavedCopy() {
        val reminders = PrivateKeyReminders(preferences)
        reminders.recordSignUp(SIGNED_UP)
        reminders.recordSignUp(OTHER)
        reminders.dismiss(OTHER)
        assertTrue(reminders.noSavedCopyRecorded(account(SIGNED_UP)))
        assertTrue(reminders.noSavedCopyRecorded(account(OTHER)))
        assertTrue(reminders.noSavedCopyRecorded(account(IMPORTED)))
        reminders.markKeySaved(SIGNED_UP)
        reminders.markKeySaved(OTHER)
        assertFalse(reminders.noSavedCopyRecorded(account(SIGNED_UP)))
        assertFalse(reminders.noSavedCopyRecorded(account(OTHER)))
        assertFalse(reminders.noSavedCopyRecorded(account(AMBER, local = false, external = true)))
        assertFalse(reminders.noSavedCopyRecorded(null))
    }

    /** Each account keeps its own state: Not now or a save on one never hides the other's reminder. */
    @Test
    fun stateIsIsolatedPerAccount() {
        val reminders = PrivateKeyReminders(preferences)
        reminders.recordSignUp(SIGNED_UP)
        reminders.recordSignUp(OTHER)
        reminders.dismiss(SIGNED_UP)
        assertFalse(reminders.shows(account(SIGNED_UP), hasConversations = true))
        assertTrue(reminders.shows(account(OTHER), hasConversations = true))
        reminders.recordSignUp(SIGNED_UP)
        reminders.markKeySaved(OTHER)
        assertTrue(reminders.shows(account(SIGNED_UP), hasConversations = true))
        assertFalse(reminders.shows(account(OTHER), hasConversations = true))
    }

    /** The flag is keyed by the normalized account id, so letter case cannot split or leak an account's state. */
    @Test
    fun accountIdLetterCaseIsNormalized() {
        val reminders = PrivateKeyReminders(preferences)
        reminders.recordSignUp(SIGNED_UP.uppercase())
        assertEquals(PrivateKeyReminderStage.Pending, reminders.stage(SIGNED_UP))
        reminders.dismiss(" $SIGNED_UP ")
        assertEquals(PrivateKeyReminderStage.Dismissed, reminders.stage(SIGNED_UP.uppercase()))
    }

    /** A wipe forgets the account, so signing in again later with the key, by any method, is not reminded. */
    @Test
    fun forgottenAccountIsNotRemindedAfterSigningInAgain() {
        val reminders = PrivateKeyReminders(preferences)
        reminders.recordSignUp(SIGNED_UP)
        reminders.recordSignUp(OTHER)
        reminders.forget(SIGNED_UP)
        assertNull(reminders.stage(SIGNED_UP))
        assertFalse(reminders.shows(account(SIGNED_UP), hasConversations = true))
        assertEquals(PrivateKeyReminderStage.Pending, reminders.stage(OTHER))
    }

    /**
     * Only Sign up records an account, and only a wipe forgets it. Plain sign-out keeps the stage, proven in
     * PlainSignOutKeepsAccountDataTest, and export is in AccountKeysExportDeliveryTest.
     */
    @Test
    fun onlySignUpRecordsAndOnlyWipeForgets() {
        val recorders =
            appMainKotlinFiles()
                .filter { it.readText().contains(".recordSignUp(") }
                .map { it.name }
        assertEquals(listOf("AppProfileSignUp.kt"), recorders)
        val create = stateSource("AppProfileSignUp.kt").functionBody("createOwnedIdentity")
        assertTrue(create.contains("privateKeyReminders.recordSignUp(it.accountIdHex)"))
        val forgetters =
            appMainKotlinFiles()
                .filter { it.readText().contains("privateKeyReminders.forget(") }
                .map { it.name }
        assertEquals(listOf("SignUpProfileDelivery.kt"), forgetters)
        val leftovers = stateSource("SignUpProfileDelivery.kt")
        assertTrue(
            leftovers.functionBody("forgetWipedAccountLeftovers").contains("privateKeyReminders.forget(accountIdHex)"),
        )
        assertFalse(leftovers.functionBody("forgetAccountLeftovers").contains("privateKeyReminders"))
        val wipe = stateSource("AppStateMediaWipe.kt").functionBody("purgeWipedAccountSources")
        assertTrue(wipe.contains("forgetWipedAccountLeftovers(id)"))
    }

    private fun stateSource(name: String) = appModuleFile("$STATE_SOURCES/$name").readText()

    private fun account(
        accountIdHex: String,
        local: Boolean = true,
        external: Boolean = false,
        signedOut: Boolean = false,
    ) = stateBAccount("ref-$accountIdHex", accountIdHex).copy(
        localSigning = local,
        externalSigning = external,
        signedOut = signedOut,
        running = !signedOut,
    )

    private companion object {
        const val STATE_SOURCES = "src/main/java/dev/ipf/whitenoise/android/state"
        val SIGNED_UP = "a1".repeat(32)
        val OTHER = "b2".repeat(32)
        val IMPORTED = "c3".repeat(32)
        val AMBER = "d4".repeat(32)
        val REMOTE = "e5".repeat(32)
    }
}
