package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The sign-out clear fence [AppContactDetails] applies to private contact names, notes and pictures. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en")
class AppContactDetailsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var preferences: SharedPreferences
    private lateinit var pictureRoot: File
    private val host = RecordingHost()
    private lateinit var details: AppContactDetails

    /** Each case starts from empty private storage, with the account signed in and not being cleared. */
    @Before
    fun setUp() {
        preferences = context.getSharedPreferences("app-contact-details-test", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        pictureRoot = File(context.noBackupFilesDir, "app-contact-details-test").apply { deleteRecursively() }
        details =
            AppContactDetails(
                context,
                preferences,
                ContactPictureStore(preferences, pictureRoot),
                NotificationContactRowPictures(),
                host,
            )
    }

    /** A nickname or note landing during the sign-out clear would resurrect the account's private contact data. */
    @Test
    fun nicknameAndNotesWritesAreRejectedWhileTheAccountIsBeingCleared() {
        host.clearing += ACCOUNT
        val revision = details.contactNicknameRevision

        details.setContactNickname(CONTACT, "Bob")
        details.setContactNotes(CONTACT, "met at the meetup")

        assertNull(details.contactNicknameFor(ACCOUNT, CONTACT))
        assertNull(details.contactNotes(CONTACT))
        assertEquals(revision, details.contactNicknameRevision)
        assertEquals(emptyList<String>(), host.nicknameRefreshes)

        host.clearing.clear()
        details.setContactNickname(CONTACT, "Bob")
        details.setContactNotes(CONTACT, "met at the meetup")

        assertEquals("Bob", details.contactNicknameFor(ACCOUNT, CONTACT))
        assertEquals("met at the meetup", details.contactNotes(CONTACT))
        assertEquals(listOf(CONTACT), host.nicknameRefreshes)
    }

    /** While the clear runs, surfaces fall back to the public picture instead of the account's private one. */
    @Test
    fun privatePictureIsWithheldWhileTheAccountIsBeingCleared() {
        val store = ContactPictureStore(preferences, pictureRoot)
        store.save(ACCOUNT, CONTACT, "", "", ContactPictureChange.Replace(contactPicturePng(Color.RED))) { true }
        assertNotNull(details.contactAvatarSource(CONTACT, ACCOUNT))

        host.clearing += ACCOUNT

        assertNull(details.contactAvatarSource(CONTACT, ACCOUNT))
    }

    /** Supplies one signed-in account and records the notification refreshes a nickname write requests. */
    private inner class RecordingHost : AppContactDetailsHost {
        val clearing = mutableSetOf<String>()
        val nicknameRefreshes = mutableListOf<String>()
        private val idleScope = CoroutineScope(Job().apply { cancel() })
        override val activeAccountRef: String = ACCOUNT
        override val accounts = listOf(AccountSummaryFfi(ACCOUNT, ACCOUNT_ID, true, false, false, true, false))
        override val appLockScreenVisible = false
        override val signOutInProgress = false
        override val wipeInProgress = false
        override val mutationsScope: CoroutineScope = idleScope
        override val chatsController: ChatsController? = null
        override val profiles by lazy { profilePresentations(accounts, idleScope) }

        /** Reports the accounts the test marks as mid-clear. */
        override fun isContactRefBeingCleared(accountRef: String): Boolean = accountRef in clearing

        /** Records which contact's notification sender lines were asked to refresh. */
        override fun refreshNotificationNickname(
            accountRef: String,
            accountIdHex: String,
        ) {
            nicknameRefreshes += accountIdHex
        }

        /** No native read is reached by these cases. */
        override suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T = error("not used by these cases")
    }

    private companion object {
        const val ACCOUNT = "alice"
        val ACCOUNT_ID = "a".repeat(64)
        val CONTACT = "c".repeat(64)

        /** A profile cache with no readers whose background requests never start. */
        fun profilePresentations(
            accounts: List<AccountSummaryFfi>,
            idleScope: CoroutineScope,
        ) = AppProfilePresentations(
            appContext = ApplicationProvider.getApplicationContext(),
            registry = ScopedCacheRegistry(),
            marmotIoDispatcher = Dispatchers.IO,
            accountIdHexResolver = null,
            profileReader = null,
            profileDisplayNameReader = null,
            npubPresentationReader = null,
            profileRefreshRequest = null,
            host =
                object : AppProfilePresentationHost {
                    override val accounts = accounts
                    override val activeAccountRef: String = ACCOUNT
                    override val profileScope = idleScope
                    override val profileCacheLifetime = StalenessGuard()

                    /** No native client exists in these cases. */
                    override fun marmot(): MarmotInterface = error("not used by these cases")

                    /** No native read is reached by these cases. */
                    override suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T {
                        error("not used by these cases")
                    }

                    /** No traced native read is reached by these cases. */
                    override suspend fun <T> marmotIo(
                        traceSection: String,
                        block: suspend MarmotInterface.() -> T,
                    ): T = error("not used by these cases")

                    /** Profile reads never start on the idle scope. */
                    override fun beginHostPerformance(operation: HostPerformanceOperationFfi): HostPerformanceAttempt {
                        error("not used by these cases")
                    }

                    /** Presentation changes are outside these cases. */
                    override fun onProfilePresentationChanged(
                        accountIdHex: String,
                        presentation: ProfilePresentation,
                    ) = Unit
                },
        )
    }
}
