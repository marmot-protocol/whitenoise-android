package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.marmotkit.RelayListFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.SignUpProfileNotice
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signUpProfileDelivery
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.onboarding.SignUpProfileDraft
import dev.ipf.whitenoise.android.ui.onboarding.profileMetadata
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/** Covers the Settings editor through the app-owned native publication adapter. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ProfileEditPublicationTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** A native publish uses the selected relay and presents the metadata the runtime accepted. */
    @Test fun saveShowsAcceptedNativeMetadataAndConfirmation() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val marmot = publicationEngine { requests.add(it.take(4)) }
        val app = profilePortTestState(context, "alice", ACCOUNT, marmot, marmotIoDispatcher = Dispatchers.Unconfined)
        show(app)
        editName()
        composeRule.onNodeWithTag("profile.save").assertIsEnabled().performClick()
        composeRule.waitUntil { app.profileSave.presentation?.pending == false || app.toast != null }
        composeRule.runOnIdle {
            assertNull(app.toast?.diagnosticReport ?: "Unexpected publication error", app.toast)
            val expected = listOf("alice", profilePortTestMetadata("Edited name"), listOf(RELAY), listOf(BOOTSTRAP))
            assertEquals(listOf(expected), requests.toList())
            assertEquals(AppText.Resource(R.string.toast_profile_published), app.transientNotice?.title)
            assertEquals(AppText.Plural(R.plurals.toast_profile_published_detail, 1), app.transientNotice?.detail)
        }
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Accepted name")
    }

    /** A photo published while the editor was open, as sign-up does, stays when the name is saved (#5935). */
    @Test fun savingKeepsAPhotoThatArrivedWhileTheEditorWasOpen() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val latest = profilePortTestMetadata("Alice").copy(name = "alice", picture = "https://images.example/new.jpg")
        val marmot = publicationEngine(latest) { requests.add(it.take(2)) }
        val app = profilePortTestState(context, "alice", ACCOUNT, marmot, marmotIoDispatcher = Dispatchers.Unconfined)
        show(app)
        editName()
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { app.profileSave.presentation?.pending == false || app.toast != null }
        composeRule.runOnIdle {
            assertNull(app.toast?.diagnosticReport ?: "Unexpected publication error", app.toast)
            assertEquals(latest.copy(name = "Edited name", displayName = "Edited name"), requests.single()[1])
        }
    }

    /** Removing the photo also ends the one sign-up still has to publish, so that one can't come back later (#5935). */
    @Test fun removingThePhotoEndsTheSignUpPhoto() {
        val marmot = publicationEngine {}
        val app = profilePortTestState(context, "alice", ACCOUNT, marmot, marmotIoDispatcher = Dispatchers.Unconfined)
        val photo = ImageUploadDraft(byteArrayOf(1), "image/jpeg", null, null, null)
        val account = requireNotNull(app.activeAccount)
        // The fixture serves no relay setup, so this delivery fails and waits for Retry.
        val draft = SignUpProfileDraft("Alice", "", photo)
        app.signUpProfileDelivery.start(account, draft, draft.profileMetadata(picture = null))
        composeRule.waitUntil { app.signUpProfileDelivery.notice(ACCOUNT) == SignUpProfileNotice.Retry }
        val shown = profileEditDraft(profilePortTestMetadata("Alice").copy(picture = "https://images.example/old.jpg"))
        val removed = shown.copy(picture = "")
        composeRule.runOnIdle {
            val intent = requireNotNull(app.profileSave.capture(app.profileSave.owner))
            assertTrue(app.profileSave.submit(intent, shown, removed, removed.metadata(shown), publish = null))
        }
        composeRule.waitUntil { app.profileSave.presentation?.pending == false }
        composeRule.runOnIdle { assertNull(app.signUpProfileDelivery.notice(ACCOUNT)) }
    }

    /** A sign-in can finish before the published profile was found, and its first save must not blank that profile. */
    @Test fun savingBeforeTheProfileIsCachedKeepsThePublishedFields() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val lookups = CopyOnWriteArrayList<List<Any?>>()
        val marmot =
            publicationEngine(refresh = {
                lookups.add(it.take(2))
                published
            }) { requests.add(it.take(2)) }
        val app = profilePortTestState(context, "alice", ACCOUNT, marmot, marmotIoDispatcher = Dispatchers.Unconfined)
        show(app, cached = null, load = { null })
        saveEditedName(app)
        composeRule.runOnIdle {
            assertNull(app.toast?.diagnosticReport ?: "Unexpected publication error", app.toast)
            assertEquals(published.copy(name = "Edited name", displayName = "Edited name"), requests.single()[1])
            assertEquals(ACCOUNT, lookups.single()[0])
            assertEquals(listOf(RELAY), lookups.single()[1])
        }
    }

    /** Another app changed the biography since this phone stored the profile, and only the name is edited here. */
    @Test fun savingOverAnOlderStoredProfileKeepsWhatAnotherAppPublished() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val lookups = CopyOnWriteArrayList<Any?>()
        val marmot =
            publicationEngine(cached = stored, refresh = {
                lookups.add(it[1])
                published
            }) { requests.add(it.take(2)) }
        val app = saveStored(marmot)
        composeRule.runOnIdle {
            assertNull(app.toast?.diagnosticReport ?: "Unexpected publication error", app.toast)
            assertEquals(published.copy(name = "Edited name", displayName = "Edited name"), requests.single()[1])
            assertEquals("Only the account's own relays are asked", listOf(listOf(RELAY)), lookups.toList())
        }
    }

    /** With a long relay list the newest profile can be in the last batch, also after one that gave no answer. */
    @Test fun everyBatchOfTheAccountIsAskedForANewerProfile() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        var lookups = 0
        val marmot =
            publicationEngine(cached = stored, nip65 = manyRelays, refresh = {
                if (++lookups == 1) error("connect relays failed")
                published
            }) { requests.add(it.take(2)) }
        saveStored(marmot)
        composeRule.runOnIdle {
            assertEquals(2, lookups)
            assertEquals(published.about, (requests.single()[1] as UserProfileMetadataFfi).about)
        }
    }

    /** While the account's relays are silent the stored copy may be an old one, so it is not published again. */
    @Test fun silentRelaysOfTheAccountPublishNothingOverAStoredProfile() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val asked = CopyOnWriteArrayList<Any?>()
        val marmot =
            publicationEngine(cached = stored, refresh = {
                asked.addAll(it[1] as List<*>)
                error("connect relays failed")
            }) { requests.add(it.take(2)) }
        val app = saveStored(marmot)
        composeRule.runOnIdle {
            assertEquals(listOf(RELAY), asked.toList())
            assertEquals(emptyList<Any>(), requests.toList())
            assertEquals(AppText.Resource(R.string.toast_couldnt_publish_profile), app.toast?.title)
        }
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().assertTextContains("Edited name")
    }

    /** An account without relays of its own has nowhere better to look, so its stored profile is used as before. */
    @Test fun anAccountWithoutRelaysSavesOverItsStoredProfile() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val marmot =
            publicationEngine(cached = stored, nip65 = emptyList(), refresh = { error("No lookup was expected") }) {
                requests.add(it.take(2))
            }
        saveStored(marmot)
        composeRule.runOnIdle {
            assertEquals(stored.copy(name = "Edited name", displayName = "Edited name"), requests.single()[1])
        }
    }

    /** A switch while the stored profile is refreshed asks no more relays and publishes nothing. */
    @Test fun aSwitchWhileTheStoredProfileIsRefreshedPublishesNothing() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        lateinit var app: WhiteNoiseAppState
        var lookups = 0
        val marmot =
            publicationEngine(cached = stored, nip65 = manyRelays, refresh = {
                lookups++
                app.clearCrossAccountCachesForTest()
                app.switchMediaSessionForTest("bob")
                published
            }) { requests.add(it.take(2)) }
        val bob = UiOtherFixtures.account("bob", "02".repeat(32))
        app = profilePortTestState(context, "alice", ACCOUNT, marmot, listOf(bob), Dispatchers.Unconfined)
        composeRule.runOnIdle { submit(app, ProfileEditDraft(), ProfileEditDraft(displayName = "Edited name")) }
        composeRule.waitUntil { app.profileSave.saves[ACCOUNT]?.pending == false }
        composeRule.runOnIdle {
            val draft = app.profileSave.saves[ACCOUNT]?.draft
            assertEquals("Edited name", draft?.displayName)
            assertEquals(emptyList<Any>(), requests.toList())
            assertEquals(1, lookups)
        }
    }

    /** MarmotKit fails a whole lookup that names one relay it refuses, so that relay is left out of it. */
    @Test fun aRefusedRelayInTheAccountsListDoesNotStopTheSave() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val lookups = CopyOnWriteArrayList<Any?>()
        val marmot =
            publicationEngine(nip65 = listOf(REFUSED, RELAY), refresh = {
                lookups.add(it[1])
                published.takeIf { _ -> RELAY in it[1] as List<*> }
            }) { requests.add(it.take(2)) }
        saveUncached(marmot)
        composeRule.runOnIdle {
            assertEquals(published.copy(name = "Edited name", displayName = "Edited name"), requests.single()[1])
            assertEquals(listOf(listOf(RELAY)), lookups.toList())
        }
    }

    /** An index can hold an older profile than the account's own relays, so its copy never decides what is kept. */
    @Test fun anOlderProfileOnADiscoveryRelayDoesNotReplaceTheAccountsOwn() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val older = published.copy(about = "Older")
        val marmot =
            publicationEngine(refresh = { if (RELAY in it[1] as List<*>) published else older }) {
                requests.add(it.take(2))
            }
        saveUncached(marmot)
        composeRule.runOnIdle {
            assertEquals(published.copy(name = "Edited name", displayName = "Edited name"), requests.single()[1])
        }
    }

    /** The lookup asks the relays sign-in asks, so a profile that only a public index holds is found. */
    @Test fun aProfileOnlyADiscoveryRelayHoldsIsKept() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val index = (MarmotClient.discoveryRelays - MarmotClient.bootstrapRelays.toSet()).first()
        val marmot =
            publicationEngine(nip65 = emptyList(), refresh = { args ->
                published.takeIf { index in args[1] as List<*> }
            }) { requests.add(it.take(2)) }
        saveUncached(marmot)
        composeRule.runOnIdle {
            assertEquals(published.copy(name = "Edited name", displayName = "Edited name"), requests.single()[1])
        }
    }

    /** A long relay list is asked in batches: one without an answer does not end the lookup, a found profile does. */
    @Test fun theLookupGoesOnAfterAFailedBatchAndEndsAtTheProfile() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val lookups = CopyOnWriteArrayList<Any?>()
        val marmot =
            publicationEngine(nip65 = manyRelays, refresh = {
                lookups.add(it[1])
                if (lookups.size == 1) error("connect relays failed")
                published
            }) { requests.add(it.take(2)) }
        saveUncached(marmot)
        composeRule.runOnIdle {
            assertEquals(published.copy(name = "Edited name", displayName = "Edited name"), requests.single()[1])
            assertEquals(listOf(manyRelays.take(BATCH), manyRelays.drop(BATCH)), lookups.toList())
        }
    }

    /** Relays that have no profile do not speak for a batch that never answered, so nothing is published. */
    @Test fun aBatchOfTheAccountWithoutAnAnswerPublishesNothing() = assertNothingPublishedWhenABatchFails(2)

    /** The same holds for the discovery relays, which are the last batch. */
    @Test fun aDiscoveryBatchWithoutAnAnswerPublishesNothing() = assertNothingPublishedWhenABatchFails(3)

    /** Saves while batch [failing] gives no answer and the ones before it have no profile. */
    private fun assertNothingPublishedWhenABatchFails(failing: Int) {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        var lookups = 0
        val marmot =
            publicationEngine(nip65 = manyRelays, refresh = {
                if (++lookups == failing) error("connect relays failed")
                null
            }) { requests.add(it.take(2)) }
        val app = saveUncached(marmot)
        composeRule.runOnIdle {
            assertEquals(failing, lookups)
            assertEquals(emptyList<Any>(), requests.toList())
            assertEquals(AppText.Resource(R.string.toast_couldnt_publish_profile), app.toast?.title)
        }
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().assertTextContains("Edited name")
    }

    /** Discovery relays that answer without a profile do not speak for the account's own, silent ones. */
    @Test fun silentRelaysOfTheAccountPublishNothingWhenDiscoveryRelaysHaveNoProfile() =
        assertNothingPublishedWhenOnlyDiscoveryAnswers(own = listOf(RELAY), answering = MarmotClient.discoveryRelays)

    /** A discovery relay can hold an older profile, which must not replace the one on the account's silent relays. */
    @Test fun silentRelaysOfTheAccountPublishNothingWhenADiscoveryRelayHasAnOlderProfile() =
        assertNothingPublishedWhenOnlyDiscoveryAnswers(
            own = listOf(RELAY),
            answering = MarmotClient.discoveryRelays,
            found = published.copy(about = "Older"),
        )

    /** A discovery relay the account also uses is asked with its own relays, whose silence counts together. */
    @Test fun aSilentDiscoveryRelayTheAccountUsesPublishesNothing() {
        val shared = MarmotClient.discoveryRelays.first()
        assertNothingPublishedWhenOnlyDiscoveryAnswers(listOf(shared, RELAY), MarmotClient.discoveryRelays - shared)
    }

    /** A discovery relay that already answered as one of the account's own is not asked again. */
    @Test fun aDiscoveryRelayTheAccountUsesIsAskedOnce() {
        val asked = CopyOnWriteArrayList<Any?>()
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val marmot =
            publicationEngine(nip65 = MarmotClient.discoveryRelays.take(1), refresh = {
                asked.addAll(it[1] as List<*>)
                null
            }) { requests.add(it.take(2)) }
        saveUncached(marmot)
        composeRule.runOnIdle {
            assertEquals(MarmotClient.discoveryRelays.sorted(), asked.map { it as String }.sorted())
            assertEquals(1, requests.size)
        }
    }

    /** Saves twice with [own] as the account's relays while only [answering] answer, with the profile [found]. */
    private fun assertNothingPublishedWhenOnlyDiscoveryAnswers(
        own: List<String>,
        answering: List<String>,
        found: UserProfileMetadataFfi? = null,
    ) {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val asked = CopyOnWriteArrayList<Any?>()
        val marmot =
            publicationEngine(nip65 = own, refresh = { args ->
                val batch = args[1] as List<*>
                asked.addAll(batch)
                check(batch.any { it in answering }) { "connect relays failed" }
                found
            }) { requests.add(it.take(2)) }
        val app = saveUncached(marmot)
        saveEditedName(app)
        composeRule.runOnIdle {
            assertEquals(own + own, asked.toList())
            assertEquals(emptyList<Any>(), requests.toList())
            assertEquals(AppText.Resource(R.string.toast_couldnt_publish_profile), app.toast?.title)
        }
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().assertTextContains("Edited name")
    }

    /** A switch during one batch ends the lookup: the next is not asked, and the draft waits for its account. */
    @Test fun aSwitchBetweenLookupBatchesAsksNoMore() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        var lookups = 0
        lateinit var app: WhiteNoiseAppState
        val marmot =
            publicationEngine(nip65 = manyRelays, refresh = {
                lookups++
                app.clearCrossAccountCachesForTest()
                app.switchMediaSessionForTest("bob")
                null
            }) { requests.add(it.take(2)) }
        val bob = UiOtherFixtures.account("bob", "02".repeat(32))
        app = profilePortTestState(context, "alice", ACCOUNT, marmot, listOf(bob), Dispatchers.Unconfined)
        composeRule.runOnIdle { submit(app, ProfileEditDraft(), ProfileEditDraft(displayName = "Edited name")) }
        composeRule.waitUntil { app.profileSave.saves[ACCOUNT]?.pending == false }
        composeRule.runOnIdle {
            assertEquals("bob", app.activeAccountRef)
            val kept = app.profileSave.saves[ACCOUNT]?.draft
            assertEquals("Edited name", kept?.displayName)
            assertEquals(1, lookups)
            assertEquals(emptyList<Any>(), requests.toList())
            assertNull(app.toast)
        }
    }

    /** Offline or without an answer, nobody knows what is published, so nothing is replaced and the edit stays. */
    @Test fun aFailedProfileLookupPublishesNothingAndKeepsTheDraft() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val marmot = publicationEngine(refresh = { error("connect relays failed") }) { requests.add(it.take(2)) }
        val app = profilePortTestState(context, "alice", ACCOUNT, marmot, marmotIoDispatcher = Dispatchers.Unconfined)
        show(app, cached = null, load = { null })
        saveEditedName(app)
        composeRule.runOnIdle {
            assertEquals(emptyList<Any>(), requests.toList())
            assertEquals(AppText.Resource(R.string.toast_couldnt_publish_profile), app.toast?.title)
        }
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().assertTextContains("Edited name")
    }

    /** An account that never published a profile has nothing to keep, so its first save goes out as typed. */
    @Test fun anAccountWithoutAPublishedProfileCanSaveItsFirst() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val marmot = publicationEngine { requests.add(it.take(2)) }
        val app = profilePortTestState(context, "alice", ACCOUNT, marmot, marmotIoDispatcher = Dispatchers.Unconfined)
        show(app, cached = null, load = { null })
        saveEditedName(app)
        composeRule.runOnIdle {
            assertNull(app.toast?.diagnosticReport ?: "Unexpected publication error", app.toast)
            assertEquals(profilePortTestMetadata("Edited name", about = ""), requests.single()[1])
        }
    }

    /** The lookup takes time, and a switch meanwhile stops the save before it publishes. */
    @Test fun aSwitchDuringTheProfileLookupPublishesNothing() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        lateinit var app: WhiteNoiseAppState
        val marmot =
            publicationEngine(refresh = {
                app.clearCrossAccountCachesForTest()
                app.switchMediaSessionForTest("bob")
                profilePortTestMetadata("Alice")
            }) { requests.add(it.take(2)) }
        val bob = UiOtherFixtures.account("bob", "02".repeat(32))
        app = profilePortTestState(context, "alice", ACCOUNT, marmot, listOf(bob), Dispatchers.Unconfined)
        composeRule.runOnIdle { submit(app, ProfileEditDraft(), ProfileEditDraft(displayName = "Edited name")) }
        composeRule.waitUntil { app.activeAccountRef == "bob" }
        composeRule.runOnIdle {
            assertEquals(emptyList<Any>(), requests.toList())
            assertNull(app.toast)
        }
    }

    /** Native code keeps the published banner when it gets none, so a removed one is published as empty text. */
    @Test fun removingTheBannerIsPublished() {
        val requests = CopyOnWriteArrayList<List<Any?>>()
        val latest = profilePortTestMetadata("Alice").copy(banner = "https://images.example/banner.jpg")
        val marmot = publicationEngine(latest) { requests.add(it.take(2)) }
        val app = profilePortTestState(context, "alice", ACCOUNT, marmot, marmotIoDispatcher = Dispatchers.Unconfined)
        val shown = profileEditDraft(latest)
        composeRule.runOnIdle { submit(app, shown, shown.copy(banner = "")) }
        composeRule.waitUntil { app.profileSave.presentation?.pending == false }
        composeRule.runOnIdle { assertEquals(latest.copy(banner = ""), requests.single()[1]) }
    }

    /** A switch during Lightning preflight keeps the active profile's edit and reports refusal. */
    @Test fun refusedCurrentAccountSaveShowsFailureWithoutPublishing() {
        val checking = CompletableDeferred<Unit>()
        val resolution = CompletableDeferred<Boolean>()
        val marmot = publicationEngine { error("Refused save reached native") }
        val app = profilePortTestState(context, "alice", ACCOUNT, marmot)
        show(app) {
            checking.complete(Unit)
            resolution.await()
        }
        editName()
        composeRule
            .onNodeWithTag("profile.lightning_field")
            .performScrollTo()
            .performTextReplacement("edited@example.com")
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { checking.isCompleted }
        composeRule.runOnIdle {
            val handoff = app.accountSwitchHandoff
            handoff.finishRequest(handoff.beginRequest("bob"))
        }
        resolution.complete(true)
        composeRule.waitUntil { app.toast != null }
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().assertTextContains("Edited name")
        composeRule.runOnIdle {
            assertEquals(AppText.Resource(R.string.toast_couldnt_publish_profile), app.toast?.title)
            assertNull(app.toast?.detail)
            assertEquals("alice", app.activeAccountRef)
            assertNull(app.profileSave.presentation)
        }
    }

    /** Mounts the real editor with an existing profile and the normal publish path. */
    private fun show(
        app: WhiteNoiseAppState,
        cached: UserProfileMetadataFfi? = profilePortTestMetadata("Alice"),
        load: suspend (String) -> UserProfileMetadataFfi? = { awaitCancellation() },
        resolveLightning: suspend (String) -> Boolean = { true },
    ) {
        composeRule.setUiOtherContent {
            ProfileEditScreen(
                appState = app,
                onBack = {},
                cachedProfile = { cached },
                loadProfile = load,
                resolveAddress = { null },
                resolveLightning = resolveLightning,
            )
        }
    }

    /** Opens the editor and changes only its name. */
    private fun editName() {
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().performTextReplacement("Edited name")
    }

    /** Edits the name, saves it through the editor and waits until the save settles. */
    private fun saveEditedName(app: WhiteNoiseAppState) {
        editName()
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { app.profileSave.presentation?.pending == false }
    }

    /** Saves an edited name over [marmot] on a device that does not hold the profile yet. */
    private fun saveUncached(marmot: MarmotInterface): WhiteNoiseAppState {
        val app = profilePortTestState(context, "alice", ACCOUNT, marmot, marmotIoDispatcher = Dispatchers.Unconfined)
        show(app, cached = null, load = { null })
        saveEditedName(app)
        return app
    }

    /** Saves an edited name over [marmot] on a device that shows the [stored] profile. */
    private fun saveStored(marmot: MarmotInterface): WhiteNoiseAppState {
        val app = profilePortTestState(context, "alice", ACCOUNT, marmot, marmotIoDispatcher = Dispatchers.Unconfined)
        show(app, cached = stored)
        saveEditedName(app)
        return app
    }

    /** Hands [draft] to the native publish path the way the editor does. */
    private fun submit(
        app: WhiteNoiseAppState,
        shown: ProfileEditDraft,
        draft: ProfileEditDraft,
    ) {
        val intent = requireNotNull(app.profileSave.capture(app.profileSave.owner))
        assertTrue(app.profileSave.submit(intent, shown, draft, draft.metadata(shown), publish = null))
    }

    /**
     * Stub only the native calls used by publication and return an authoritative profile. [cached] is what the store
     * holds, [nip65] is the account's published relay list, and [refresh] is what a relay lookup finds and adds to the
     * store. A lookup fails as MarmotKit's does when it names a refused relay or too many.
     */
    private fun publicationEngine(
        cached: UserProfileMetadataFfi? = null,
        nip65: List<String> = listOf(RELAY),
        refresh: (Array<out Any?>) -> UserProfileMetadataFfi? = { null },
        onPublish: (Array<out Any?>) -> Unit,
    ): MarmotInterface {
        var stored = cached
        return Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { _, method, args ->
            when (method.name) {
                "accountRelayLists" ->
                    AccountRelayListsFfi(
                        complete = true,
                        missing = emptyList(),
                        defaultRelays = emptyList(),
                        bootstrapRelays = listOf(BOOTSTRAP),
                        nip65 = RelayListFfi(10_002uL, listOf(RELAY)),
                        inbox = RelayListFfi(10_050uL, listOf(RELAY)),
                    )
                "accountNip65Relays" -> nip65
                "classifyRelayEndpoints" -> (requireNotNull(args)[0] as List<*>).map { classification(it as String) }
                "userProfile" -> stored
                "refreshProfile" -> {
                    val relays = requireNotNull(args)[1] as List<*>
                    check(REFUSED !in relays && relays.size <= BATCH) { "directory fetch: refused" }
                    refresh(args).let { found -> stored = found ?: stored }
                }
                "publishUserProfile" -> {
                    val request = requireNotNull(args)
                    onPublish(request)
                    UiOtherFixtures
                        .publishedProfile(request)
                        .copy(name = "Accepted name", displayName = "Accepted name")
                }
                "toString" -> "ProfilePublicationTestEngine"
                else -> error("Unexpected native call ${method.name}")
            }
        } as MarmotInterface
    }

    /** Reports [REFUSED] as retired and allows every other relay. */
    private fun classification(relay: String) =
        RelayEndpointClassificationFfi(
            relay,
            relay,
            if (relay == REFUSED) RelayEndpointPolicyFfi.RETIRED else RelayEndpointPolicyFfi.ALLOWED,
        )

    private companion object {
        const val ACCOUNT = "0101010101010101010101010101010101010101010101010101010101010101"
        const val RELAY = "wss://profile.example"
        const val BOOTSTRAP = "wss://bootstrap.example"
        const val REFUSED = "wss://retired.example"
        const val BATCH = 16

        /** Enough relays for three lookup batches together with the discovery relays. */
        val manyRelays = (1..30).map { "wss://relay$it.example" }
        val published =
            UserProfileMetadataFfi(
                name = "alice",
                displayName = "Alice",
                about = "Published biography",
                picture = "https://images.example/alice.jpg",
                banner = "https://images.example/banner.jpg",
                nip05 = "alice@example.com",
                lud16 = "alice@wallet.example",
            )

        /** What this phone stored before [published] replaced it in another app. */
        val stored = published.copy(about = "Biography before the change")
    }
}
