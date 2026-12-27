package dev.ipf.whitenoise.android.state

import android.content.Context
import android.graphics.Color
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Plain Sign out keeps the person's own choices for the account, as the sign-out sheet promises (#6382), and the
 * key-backup stage, because the key stays on this device (#6379). Only Sign out & wipe and Erase all clear them.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class PlainSignOutKeepsAccountDataTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    /** Nicknames, notes, contact pictures, chat folders and the key-backup stage all survive a plain Sign out. */
    @Test
    fun plainSignOutKeepsContactDetailsFoldersAndTheKeyBackupStage() =
        runMainLooperTest {
            val state = emptyAppState()
            state.installSignOutRuntime()
            val saved =
                state.contactPictureStore.save(
                    ACCOUNT_REF,
                    CONTACT,
                    "Nick",
                    "Met at the meetup",
                    ContactPictureChange.Replace(contactPicturePng(Color.RED)),
                ) { true }
            assertTrue("the fixture must save the contact's private details", saved)
            val folder = checkNotNull(state.chatFolderPreferences.createFolder(ACCOUNT_REF, "Work"))
            state.privateKeyReminders.recordSignUp(ACCOUNT_HEX)

            assertEquals(SignOutCompletion.Complete, state.signOutActiveAccount())

            // Storage decrypted again, past the shared snapshot and read cache, so a skipped republish still fails.
            val stored = StoredContactRecords(context)
            assertEquals("Nick", stored.nickname(ACCOUNT_REF, CONTACT))
            assertEquals("Met at the meetup", stored.notes(ACCOUNT_REF, CONTACT))
            val picture =
                checkNotNull(state.contactPictureStore.reference(ACCOUNT_REF, CONTACT)) { "the picture must stay" }
            assertTrue("the picture record and file must stay", stored.keepsPicture(picture, contactPictureRoot()))
            assertTrue(checkNotNull(state.contactPictureStore.read(picture)).isNotEmpty())
            assertTrue(
                "the account's custom folder must stay",
                ChatFolderPreferences(context).foldersFor(ACCOUNT_REF).any { it.id == folder.id },
            )
            assertEquals(
                "the key is still on this device, so its backup stage must stay",
                PrivateKeyReminderStage.Pending,
                PrivateKeyReminders(state.preferences).stage(ACCOUNT_HEX),
            )
        }

    /** Where the app keeps contact picture files. */
    private fun contactPictureRoot() = context.noBackupFilesDir.resolve("contact-pictures")

    private companion object {
        val CONTACT = "c4".repeat(32)
    }
}
