package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.onboarding.SignUpProfileDraft
import dev.ipf.whitenoise.android.ui.onboarding.profileMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What sign-up left over is published after the form closed, for the right account and only once (#5935). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SignUpProfileDeliveryTest {
    private val preferences =
        ApplicationProvider
            .getApplicationContext<Context>()
            .getSharedPreferences("sign-up-delivery-test", Context.MODE_PRIVATE)

    /** Without a photo the profile already went out with the account, so only the relay setup is watched. */
    @Test fun aProfileWithoutPhotoIsNotPublishedAgain() =
        runTest {
            val f = Fixture(this, preferences)
            f.start(DRAFT)
            advanceUntilIdle()
            assertEquals(listOf(false), f.waits)
            assertEquals(emptyList<Any>(), f.published)
            assertNull(f.delivery.notice(ALICE.accountIdHex))
        }

    /** The photo waits for relay setup and is then added to the profile. */
    @Test fun thePhotoIsPublishedOnceSetupIsReady() =
        runTest {
            val f = Fixture(this, preferences)
            val ready = CompletableDeferred<Unit>()
            f.setup = { ready.await() }
            f.start(DRAFT.copy(photo = PHOTO))
            runCurrent()
            assertEquals(0, f.uploads)
            assertNull(f.delivery.notice(ALICE.accountIdHex))
            ready.complete(Unit)
            advanceUntilIdle()
            assertEquals(ALICE.label to DRAFT.profileMetadata(PICTURE), f.published.single())
            assertNull(f.delivery.notice(ALICE.accountIdHex))
        }

    /** Text sent again after a resumed creation differs from the account's first profile and is still published. */
    @Test fun textThatDiffersFromTheFirstProfileIsPublished() =
        runTest {
            val f = Fixture(this, preferences)
            f.start(DRAFT, initial = DRAFT.profileMetadata(null).copy(about = "Earlier"))
            advanceUntilIdle()
            val (_, profile) = f.published.single()
            assertEquals("About", profile.about)
        }

    /** A setup that stalled is restarted, first at once and then ever later, also when there is no photo. */
    @Test fun aStalledSetupIsRestartedUntilItFinishes() =
        runTest {
            val f = Fixture(this, preferences)
            f.setup = { if (f.waits.size < 4) throw MarmotKitException.AccountSetupRetryRequired() }
            f.start(DRAFT)
            runCurrent()
            assertEquals(listOf(false, true), f.waits)
            advanceTimeBy(60_001)
            assertEquals(3, f.waits.size)
            advanceTimeBy(5 * 60_001)
            assertEquals(listOf(false, true, true, true), f.waits)
            advanceTimeBy(24 * 60 * 60_000L)
            assertEquals("A finished setup is left alone", 4, f.waits.size)
        }

    /** A failed upload is offered again for its own account; Retry publishes once. */
    @Test fun aFailedUploadIsRetriedForItsOwnAccount() =
        runTest {
            val f = Fixture(this, preferences)
            f.uploadFails = true
            f.start(DRAFT.copy(photo = PHOTO))
            advanceUntilIdle()
            assertEquals(SignUpProfileNotice.Retry, f.delivery.notice(ALICE.accountIdHex))
            assertNull(f.delivery.notice(BOB.accountIdHex))
            f.delivery.retry(BOB.accountIdHex)
            f.uploadFails = false
            f.delivery.retry(ALICE.accountIdHex)
            f.delivery.retry(ALICE.accountIdHex)
            assertNull(f.delivery.notice(ALICE.accountIdHex))
            advanceUntilIdle()
            assertEquals(listOf(ALICE.label), f.published.map { it.first })
            assertEquals(2, f.uploads)
        }

    /** A photo that reached the server is not uploaded again when only publishing failed. */
    @Test fun aFailedPublishKeepsTheUploadedPhoto() =
        runTest {
            val f = Fixture(this, preferences)
            f.publishError = IllegalStateException("relay refused")
            f.start(DRAFT.copy(photo = PHOTO))
            advanceUntilIdle()
            assertEquals(SignUpProfileNotice.Retry, f.delivery.notice(ALICE.accountIdHex))
            f.publishError = null
            f.delivery.retry(ALICE.accountIdHex)
            advanceUntilIdle()
            assertEquals(1, f.uploads)
            val (_, profile) = f.published.single()
            assertEquals(PICTURE, profile.picture)
        }

    /** A call the runtime cancelled is a failure the user can retry, not a silent end. */
    @Test fun aCancelledCallCanBeRetried() =
        runTest {
            val f = Fixture(this, preferences)
            f.publishError = CancellationException("runtime replaced")
            f.start(DRAFT.copy(photo = PHOTO))
            advanceUntilIdle()
            assertEquals(SignUpProfileNotice.Retry, f.delivery.notice(ALICE.accountIdHex))
        }

    /** Profile edits made while the photo was on its way are kept. */
    @Test fun aNewerProfileEditIsNotOverwritten() =
        runTest {
            val f = Fixture(this, preferences)
            f.current = DRAFT.profileMetadata(null).copy(about = "Edited", nip05 = "alice@example.com")
            f.start(DRAFT.copy(photo = PHOTO))
            advanceUntilIdle()
            val sent = f.published.single().second
            assertEquals(listOf("Edited", "alice@example.com", PICTURE), listOf(sent.about, sent.nip05, sent.picture))
        }

    /** A photo chosen later in the profile wins, and nothing is published over it. */
    @Test fun aNewerPhotoIsNotReplaced() =
        runTest {
            val f = Fixture(this, preferences)
            f.current = DRAFT.profileMetadata("https://images.example/newer.jpg")
            f.start(DRAFT.copy(photo = PHOTO))
            advanceUntilIdle()
            assertEquals(emptyList<Any>(), f.published)
            assertNull(f.delivery.notice(ALICE.accountIdHex))
        }

    /** A photo the user chose or removed in the profile meanwhile ends the sign-up photo, however far that one got. */
    @Test fun aChangedPhotoEndsTheSignUpPhoto() =
        runTest {
            val f = Fixture(this, preferences)
            val uploading = CompletableDeferred<Unit>()
            f.onUpload = { uploading.await() }
            f.start(DRAFT.copy(photo = PHOTO), initial = DRAFT.profileMetadata(null).copy(about = "Earlier"))
            runCurrent()
            assertEquals(1, f.uploads)
            f.delivery.dropPhoto(ALICE.accountIdHex.uppercase())
            uploading.complete(Unit)
            advanceUntilIdle()
            val (_, profile) = f.published.single()
            assertEquals(listOf("About", null), listOf(profile.about, profile.picture))
            assertNull(f.delivery.notice(ALICE.accountIdHex))
        }

    /** A failed photo is no longer offered for Retry once the user changed the photo in the profile. */
    @Test fun aChangedPhotoEndsItsRetry() =
        runTest {
            val f = Fixture(this, preferences)
            f.uploadFails = true
            f.start(DRAFT.copy(photo = PHOTO))
            advanceUntilIdle()
            assertEquals(SignUpProfileNotice.Retry, f.delivery.notice(ALICE.accountIdHex))
            f.delivery.dropPhoto(ALICE.accountIdHex)
            assertNull(f.delivery.notice(ALICE.accountIdHex))
        }

    /** After the account signed out nothing is uploaded, published or offered. */
    @Test fun aSignedOutAccountPublishesNothing() =
        runTest {
            val f = Fixture(this, preferences)
            val ready = CompletableDeferred<Unit>()
            f.setup = { ready.await() }
            f.start(DRAFT.copy(photo = PHOTO))
            runCurrent()
            f.accounts -= ALICE
            ready.complete(Unit)
            advanceUntilIdle()
            assertEquals("the account is gone before anything else forgets it", 0, f.uploads)
            f.delivery.forget(ALICE.accountIdHex)
            assertNull(f.delivery.notice(ALICE.accountIdHex))
        }

    /** A pending photo adds just a boolean to the write, while an already published name adds nothing. */
    @Test fun publicationMarkerContainsNoDraftAndRequiresUnpublishedWork() =
        runTest {
            val edit = preferences.edit()
            val initial = DRAFT.profileMetadata(null)
            assertFalse(SignUpProfileDelivery.recordUnpublished(edit, BOB, DRAFT, initial))
            val withPhoto = DRAFT.copy(photo = PHOTO)
            assertTrue(SignUpProfileDelivery.recordUnpublished(edit, ALICE, withPhoto, initial))
            assertTrue(preferences.all.isEmpty())
            assertTrue(edit.commit())
            assertEquals(listOf(true), preferences.all.values.toList())
            val restarted = Fixture(backgroundScope, preferences).delivery
            assertEquals(SignUpProfileNotice.Lost, restarted.notice(ALICE.accountIdHex))
            assertNull(restarted.notice(BOB.accountIdHex))
        }

    /** A photo lost with the process is reported after a restart, until the user is done with it. */
    @Test fun aPhotoLostWithTheProcessIsReported() =
        runTest {
            val f = Fixture(this, preferences)
            f.setup = { CompletableDeferred<Unit>().await() }
            f.start(DRAFT.copy(photo = PHOTO))
            runCurrent()
            val restarted = Fixture(backgroundScope, preferences).delivery
            assertEquals(SignUpProfileNotice.Lost, restarted.notice(ALICE.accountIdHex.uppercase()))
            assertNull(restarted.notice(BOB.accountIdHex))
            restarted.forget(ALICE.accountIdHex)
            assertNull(Fixture(backgroundScope, preferences).delivery.notice(ALICE.accountIdHex))
            f.stop(this)
        }

    /** Scripts the native calls and records what was sent for which account. */
    private class Fixture(
        scope: CoroutineScope,
        preferences: SharedPreferences,
    ) : SignUpProfileBackend {
        val accounts = mutableSetOf(ALICE, BOB)
        val waits = mutableListOf<Boolean>()
        val published = mutableListOf<Pair<String, UserProfileMetadataFfi>>()
        var setup: suspend () -> Unit = {}
        var current: UserProfileMetadataFfi? = null
        var uploads = 0
        var uploadFails = false
        var onUpload: suspend () -> Unit = {}
        var publishError: Exception? = null
        private val job = kotlinx.coroutines.Job()
        val delivery = SignUpProfileDelivery(CoroutineScope(scope.coroutineContext + job), preferences, this)

        /** Hands over [draft] as a form does. */
        fun start(
            draft: SignUpProfileDraft,
            initial: UserProfileMetadataFfi = DRAFT.profileMetadata(null),
        ) = delivery.start(ALICE, draft, initial)

        /** Ends work that would wait forever, as the process ending does. */
        fun stop(scope: TestScope) {
            job.cancel()
            scope.runCurrent()
        }

        /** Signed-in accounts only. */
        override fun holds(account: AccountSummaryFfi) = account in accounts

        /** Records whether the setup was restarted. */
        override suspend fun awaitSetup(
            account: AccountSummaryFfi,
            restart: Boolean,
        ) {
            waits += restart
            setup()
        }

        /** Counts uploads. */
        override suspend fun upload(
            account: AccountSummaryFfi,
            photo: ImageUploadDraft,
        ): String {
            uploads++
            onUpload()
            check(!uploadFails) { "upload failed" }
            return PICTURE
        }

        /** Changes the scripted cached profile and records a successful publish. */
        override suspend fun updateProfile(
            account: AccountSummaryFfi,
            change: (UserProfileMetadataFfi?) -> UserProfileMetadataFfi?,
        ) {
            val changed = change(current) ?: return
            publishError?.let { throw it }
            published += account.label to changed
        }
    }

    private companion object {
        val ALICE = UiOtherFixtures.account("alice", "aa".repeat(32))
        val BOB = UiOtherFixtures.account("bob", "bb".repeat(32))
        val DRAFT = SignUpProfileDraft("Alice", "About")
        val PHOTO = ImageUploadDraft(byteArrayOf(1, 2, 3), "image/jpeg", null, null, null)
        const val PICTURE = "https://images.example/avatar.jpg"
    }
}
