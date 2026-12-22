package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MarmotDispatchers
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.navigation.ShellNavDisplay
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue

/** Exercises the real profile owner under the read/Edit/Save contract without native publication or network calls. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ProfileEditSaveButtonTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val owner = mutableStateOf(profilePortTestState(app, "alice", ACCOUNT_A))
    private var backs = 0

    /** The standalone Save control continues to respect the authoritative load/submission baseline. */
    @Test fun renderedSaveTracksLoadEditsRevertsAndPublishCompletion() {
        val state = ProfileEditSaveState()
        val loaded = profilePortTestMetadata("Alice")
        val current = mutableStateOf(loaded)
        val busy = mutableStateOf(false)
        state.beginLoad(ACCOUNT_A)
        composeRule.setUiOtherContent {
            ProfileSaveButton(
                enabled = !busy.value && state.canSave(ACCOUNT_A, current.value),
                busy = busy.value,
                onSave = {},
                modifier = Modifier.testTag("standalone.save"),
            )
        }
        // Progress swaps the label, so the button is found by tag.
        val saveButton = composeRule.onNodeWithTag("standalone.save")
        saveButton.assertIsNotEnabled()
        composeRule.runOnIdle { state.completeLoad(ACCOUNT_A, loaded) }
        saveButton.assertIsNotEnabled()
        composeRule.runOnIdle { current.value = loaded.copy(about = "Changed") }
        saveButton.assertIsEnabled()
        composeRule.runOnIdle { current.value = loaded }
        saveButton.assertIsNotEnabled()
        composeRule.runOnIdle { current.value = loaded.copy(picture = "https://example.com/new-picture.jpg") }
        saveButton.assertIsEnabled()
        composeRule.runOnIdle { current.value = loaded.copy(banner = "https://example.com/new-banner.jpg") }
        saveButton.assertIsEnabled()
        val successfulSubmission = current.value
        composeRule.runOnIdle { busy.value = true }
        saveButton.assertIsNotEnabled()
        composeRule.runOnIdle {
            state.completeSave(ACCOUNT_A, successfulSubmission, succeeded = true)
            busy.value = false
        }
        saveButton.assertIsNotEnabled()
        composeRule.runOnIdle { current.value = successfulSubmission.copy(about = "retry") }
        val failedSubmission = current.value
        composeRule.runOnIdle { busy.value = true }
        saveButton.assertIsNotEnabled()
        composeRule.runOnIdle {
            state.completeSave(ACCOUNT_A, failedSubmission, succeeded = false)
            busy.value = false
        }
        saveButton.assertIsEnabled()
        composeRule.runOnIdle {
            busy.value = true
            current.value = failedSubmission.copy(displayName = "Edited while saving", name = "Edited while saving")
        }
        saveButton.assertIsNotEnabled()
        composeRule.runOnIdle {
            state.completeSave(ACCOUNT_A, failedSubmission, succeeded = true)
            busy.value = false
        }
        saveButton.assertIsEnabled()
    }

    /** Initial content is read-only; Back from an edit discards it before a second Back leaves the destination. */
    @Test fun readModeAndEditBackPreserveTheSavedProfile() {
        show()
        composeRule.onNodeWithTag("profile.save").assertDoesNotExist()
        composeRule.onNodeWithTag("profile.name_field").assert(hasSetTextAction().not())
        editName("Draft")
        composeRule.onNodeWithTag("profile.save").assertIsEnabled()
        back()
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().assertTextContains("Alice")
        composeRule.onNodeWithTag("profile.save").assertDoesNotExist()
        assertEquals(0, backs)
        back()
        assertEquals(1, backs)
    }

    /** Back consumes a direct picture-menu request even when profile loading has not enabled the menu yet. */
    @Test fun backBeforePictureActionsAreReadyConsumesDirectEntryRequest() {
        var consumed = 0
        show(cached = null, openPictureActionsOnEntry = true, onPictureActionsOpened = { consumed++ })
        back()
        composeRule.runOnIdle { assertEquals(1, consumed) }
        composeRule.onNodeWithTag("profile.save").assertDoesNotExist()
    }

    /** A cached bare value is not an explicit root claim, even if both addresses display the same way. */
    @Test fun explicitlyClaimingTheLoadedBareDomainEnablesSave() {
        val submitted = LinkedBlockingQueue<UserProfileMetadataFfi>()
        show(cached = profilePortTestMetadata("Alice").copy(nip05 = "example.com"), publish = { submitted.add(it) })
        composeRule.onNodeWithTag("profile.edit").performClick()
        val save = composeRule.onNodeWithTag("profile.save")
        save.assertIsNotEnabled()
        val address = composeRule.onNodeWithTag("profile.address_field")
        address.performScrollTo().performTextReplacement("_@example.com")
        save.assertIsEnabled().performClick()
        composeRule.waitUntil { submitted.isNotEmpty() }
        assertEquals("_@example.com", submitted.remove().nip05)
    }

    /** Changing the biography alone must not claim a root address on behalf of the account. */
    @Test fun savingOnlyTheBioPreservesTheLoadedBareDomain() {
        val submitted = LinkedBlockingQueue<UserProfileMetadataFfi>()
        show(cached = profilePortTestMetadata("Alice").copy(nip05 = "example.com"), publish = { submitted.add(it) })
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.about_field").performScrollTo().performTextReplacement("Updated bio")
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { submitted.isNotEmpty() }
        val saved = submitted.remove()
        assertEquals("Updated bio", saved.about)
        assertEquals("example.com", saved.nip05)
    }

    /** Save immediately shows the submission in read mode and uses the native result as its next baseline. */
    @Test fun successfulSaveUsesOneSnapshotAndReturnsToReadMode() {
        val submitted = LinkedBlockingQueue<UserProfileMetadataFfi>()
        val complete = CompletableDeferred<Boolean>()
        val biography = "Native biography"
        show(
            cached = profilePortTestMetadata("Alice", biography),
            publish = {
                submitted.add(it)
                complete.await()
            },
            publishedMetadata = profilePortTestMetadata("Accepted Bob", biography),
        )
        val about = composeRule.onNodeWithTag("profile.about_field")
        val readHeight = about.fetchSemanticsNode().size.height
        editName("Bob")
        assertTrue("About reserves writing space while editing", about.fetchSemanticsNode().size.height > readHeight)
        composeRule.onNodeWithTag("profile.readiness").assertDoesNotExist()
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { submitted.isNotEmpty() }
        composeRule.onNodeWithTag("profile.save").assertDoesNotExist()
        assertSavingProfile("Bob")
        assertEquals(readHeight, about.fetchSemanticsNode().size.height)
        assertEquals("Bob", submitted.peek().displayName)
        complete.complete(true)
        waitForProfileSaveToSettle()
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Accepted Bob")
        about.performScrollTo().assertTextContains(biography)
        assertEquals(readHeight, about.fetchSemanticsNode().size.height)
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.save").assertIsNotEnabled()
        assertEquals(1, submitted.size)
    }

    /** The live Settings route can be replaced during publication, and a rejected draft can still be retried. */
    @Test fun failedSaveRetainsTheDraftForRetry() {
        val submitted = LinkedBlockingQueue<UserProfileMetadataFfi>()
        val complete = CompletableDeferred<UserProfileMetadataFfi?>()
        val staleRefresh = CompletableDeferred<UserProfileMetadataFfi?>()
        val home = listOf<ShellRoute>(ShellRoute.Settings(detail = null))
        var stack by mutableStateOf(home + ShellRoute.Settings(SettingsDetail.Profile))
        var disposals = 0
        var loads = 0
        composeRule.setUiOtherContent {
            ShellNavDisplay(stack = stack) { route ->
                if (route == ShellRoute.Settings(SettingsDetail.Profile)) {
                    DisposableEffect(Unit) { onDispose { disposals++ } }
                    ProfileEditScreen(
                        appState = owner.value,
                        onBack = { stack = home },
                        cachedProfile = { profilePortTestMetadata("Alice") },
                        loadProfile = { if (++loads == 2) staleRefresh.await() else awaitCancellation() },
                        publishProfile = {
                            submitted.add(it)
                            complete.await()
                        },
                        resolveAddress = { null },
                    )
                } else {
                    TextButton(onClick = { stack = home + ShellRoute.Settings(SettingsDetail.Profile) }) {
                        Text("Open Profile")
                    }
                }
            }
        }
        editName("Retry draft")
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { submitted.isNotEmpty() }
        assertSavingProfile("Retry draft")
        back()
        reopenProfile { assertEquals(1, disposals) }
        assertSavingProfile("Retry draft")
        complete.completeExceptionally(IllegalStateException("Profile publication refused"))
        waitForProfileSaveToSettle()
        staleRefresh.complete(profilePortTestMetadata("Stale profile"))
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Alice")
        back()
        reopenProfile { assertEquals(2, disposals) }
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Retry draft")
        composeRule.onNodeWithTag("profile.save").assertIsEnabled()
        back()
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Alice")
        composeRule.onNodeWithTag("profile.save").assertIsNotEnabled()
        assertEquals(1, submitted.size)
        composeRule.runOnIdle {
            assertNotNull(owner.value.toast)
            owner.value.clearCrossAccountCachesForTest()
            assertNull(owner.value.toast)
        }
    }

    /** Cached fields paint without waiting for refresh and remain authoritative when the refresh fails. */
    @Test fun cachedProfileSurvivesBlockedAndFailedRefresh() {
        val refresh = CompletableDeferred<UserProfileMetadataFfi?>()
        show(load = { refresh.await() })
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Alice")
        composeRule.onNodeWithTag(PROFILE_HERO_LOADING_TAG).assertDoesNotExist()
        refresh.completeExceptionally(IllegalStateException("offline"))
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Alice")
        editName("Local edit")
        composeRule.onNodeWithTag("profile.save").assertIsEnabled()
    }

    /** An async refresh replaces untouched fields while preserving text the user changed after loading began. */
    @Test fun asyncRefreshMergesUntouchedFieldsWithoutClobberingEdits() {
        val refresh = CompletableDeferred<UserProfileMetadataFfi?>()
        show(load = { refresh.await() })
        editName("Local name")
        refresh.complete(profilePortTestMetadata("Fresh", "Fresh biography"))
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Local name")
        composeRule.onNodeWithTag("profile.about_field").performScrollTo().assertTextContains("Fresh biography")
        back()
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().assertTextContains("Fresh")
    }

    /** A pre-save refresh cannot reset the accepted baseline used by the next Edit session. */
    @Test fun slowRefreshAfterAcceptedSaveKeepsThePublishedBaseline() {
        val refresh = CompletableDeferred<UserProfileMetadataFfi?>()
        show(load = { refresh.await() }, publish = { true })
        editName("Published Bob")
        composeRule.onNodeWithTag("profile.save").performClick()
        waitForProfileSaveToSettle()
        refresh.complete(profilePortTestMetadata("Stale Alice", "Stale biography"))
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Published Bob")
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Published Bob")
        composeRule.onNodeWithTag("profile.save").assertIsNotEnabled()
        back()
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Published Bob")
    }

    /** Failure without any trusted baseline may show the editor but cannot publish an invented replacement. */
    @Test fun cacheMissFailureKeepsSaveUnqualified() {
        val refresh = CompletableDeferred<UserProfileMetadataFfi?>()
        show(cached = null, load = { refresh.await() })
        composeRule.onNodeWithTag(PROFILE_HERO_LOADING_TAG).assertExists()
        composeRule.onNodeWithTag("profile.edit").assertIsNotEnabled()
        refresh.completeExceptionally(IllegalStateException("offline"))
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().performTextReplacement("Untrusted")
        composeRule.onNodeWithTag("profile.save").assertIsNotEnabled()
    }

    /** Replacing the account clears the old edit session; a late old load cannot overwrite the new cached profile. */
    @Test fun accountSwitchClearsDraftAndIgnoresLateOldRefresh() {
        val oldRefresh = CompletableDeferred<UserProfileMetadataFfi?>()
        composeRule.setUiOtherContent {
            ProfileEditScreen(
                appState = owner.value,
                onBack = {},
                cachedProfile = { profilePortTestMetadata(if (it == ACCOUNT_A) "Alice" else "Bob") },
                loadProfile = { if (it == ACCOUNT_A) oldRefresh.await() else awaitCancellation() },
                resolveAddress = { null },
                resolveLightning = { true },
            )
        }
        editName("Old draft")
        composeRule.runOnIdle { owner.value = profilePortTestState(app, "bob", ACCOUNT_B) }
        oldRefresh.complete(profilePortTestMetadata("Late Alice"))
        composeRule.onNodeWithTag("profile.save").assertDoesNotExist()
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().assertTextContains("Bob")
    }

    /** A completion owned by the old account cannot close or replace the new account's edit session. */
    @Test fun stalePublicationDoesNotChangeNewAccountDraft() {
        owner.value =
            profilePortTestState(
                app,
                "alice",
                ACCOUNT_A,
                additionalAccounts = listOf(UiOtherFixtures.account("bob", ACCOUNT_B)),
            )
        val complete = CompletableDeferred<UserProfileMetadataFfi>()
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        composeRule.setUiOtherContent {
            ProfileEditScreen(
                appState = owner.value,
                onBack = {},
                cachedProfile = { profilePortTestMetadata(if (it == ACCOUNT_A) "Alice" else "Bob") },
                loadProfile = { awaitCancellation() },
                publishProfile = {
                    started.complete(Unit)
                    complete.await().also { finished.complete(Unit) }
                },
                resolveAddress = { null },
                resolveLightning = { true },
            )
        }
        editName("Submitted Alice")
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { started.isCompleted }
        composeRule.runOnIdle {
            owner.value.clearCrossAccountCachesForTest()
            owner.value.switchMediaSessionForTest("bob")
        }
        editName("Bob draft")
        complete.complete(profilePortTestMetadata("Late accepted Alice"))
        composeRule.waitUntil { finished.isCompleted }
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Bob draft")
        composeRule.onNodeWithTag("profile.save").assertIsEnabled()
    }

    /** A saved Lightning address cannot block a different profile edit when its server is unavailable. */
    @Test
    fun unchangedLightningAddressSkipsResolution() {
        val savedAddress = "alice@example.com"
        val submitted = LinkedBlockingQueue<UserProfileMetadataFfi>()
        var resolutionRequests = 0
        show(
            cached = profilePortTestMetadata("Alice").copy(lud16 = savedAddress),
            resolveLightning = {
                resolutionRequests++
                false
            },
            publish = {
                submitted.add(it)
                true
            },
        )

        editName("New name")
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { submitted.isNotEmpty() }

        composeRule.runOnIdle { assertEquals(0, resolutionRequests) }
        assertEquals(savedAddress, submitted.peek().lud16)
    }

    /** A changed Lightning address still needs to resolve before any profile fields are published. */
    @Test
    fun unresolvedChangedLightningAddressPreventsPublication() {
        val requests = LinkedBlockingQueue<String>()
        var publications = 0
        show(
            cached = profilePortTestMetadata("Alice").copy(lud16 = "alice@example.com"),
            resolveLightning = {
                requests.add(it)
                false
            },
            publish = {
                publications++
                true
            },
        )

        editName("Draft")
        composeRule
            .onNodeWithTag("profile.lightning_field")
            .performScrollTo()
            .performTextReplacement("changed@example.com")
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { requests.isNotEmpty() }

        assertEquals("changed@example.com", requests.peek())
        composeRule.runOnIdle { assertEquals(0, publications) }
        composeRule.onNodeWithTag("profile.name_field").assertTextContains("Draft")
    }

    /** Back during Lightning preflight invalidates that attempt before any irreversible publication begins. */
    @Test fun backDuringLightningPreflightPreventsPublication() {
        val lightning = CompletableDeferred<Boolean>()
        val started = CompletableDeferred<Unit>()
        var publications = 0
        show(
            cached = profilePortTestMetadata("Alice").copy(lud16 = "alice@example.com"),
            resolveLightning = {
                started.complete(Unit)
                lightning.await()
            },
            publish = {
                publications++
                true
            },
        )
        editName("Cancelled")
        composeRule
            .onNodeWithTag("profile.lightning_field")
            .performScrollTo()
            .performTextReplacement("changed@example.com")
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { started.isCompleted }
        back()
        lightning.complete(true)
        composeRule.waitForIdle()
        assertEquals(0, publications)
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().assertTextContains("Alice")
    }

    /** Render the production owner with controlled remote boundaries. */
    private fun show(
        cached: UserProfileMetadataFfi? = profilePortTestMetadata("Alice"),
        load: suspend (String) -> UserProfileMetadataFfi? = { awaitCancellation() },
        publish: suspend (UserProfileMetadataFfi) -> Boolean = { true },
        resolveLightning: suspend (String) -> Boolean = { true },
        openPictureActionsOnEntry: Boolean = false,
        onPictureActionsOpened: () -> Unit = {},
        publishedMetadata: UserProfileMetadataFfi? = null,
    ) {
        composeRule.setUiOtherContent {
            ProfileEditScreen(
                owner.value,
                { backs++ },
                { cached },
                load,
                { metadata -> if (publish(metadata)) publishedMetadata ?: metadata else null },
                resolveAddress = { null },
                resolveLightning = resolveLightning,
                openPictureActionsOnEntry = openPictureActionsOnEntry,
                onPictureActionsOpened = onPictureActionsOpened,
            )
        }
    }

    /** The submitted name is displayed while Edit is disabled during publication. */
    private fun assertSavingProfile(name: String) {
        composeRule.onNodeWithTag("profile.edit").assertIsNotEnabled()
        composeRule.onNodeWithTag("profile.saving").assertTextContains(app.getString(R.string.profile_saving))
        composeRule.onNodeWithTag("profile.name_field").assertTextContains(name)
    }

    /** Waits for the active owner's submission to leave the pending state. */
    private fun waitForProfileSaveToSettle() {
        composeRule.waitUntil {
            owner.value.profileSave.presentation
                ?.pending == false
        }
    }

    /** Confirms the profile route left composition before navigating to it again. */
    private fun reopenProfile(assertDisposed: () -> Unit) {
        val openProfile = composeRule.onNodeWithText("Open Profile")
        openProfile.assertIsDisplayed()
        composeRule.runOnIdle(assertDisposed)
        openProfile.performClick()
    }

    /** Start an edit through the public action before entering text. */
    private fun editName(value: String) {
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.name_field").performScrollTo().performTextReplacement(value)
    }

    /** Uses the same app-bar Back action as a user. */
    private fun back() {
        composeRule.onNodeWithContentDescription("Back").performClick()
    }

    private companion object {
        const val ACCOUNT_A = "0101010101010101010101010101010101010101010101010101010101010101"
        const val ACCOUNT_B = "0202020202020202020202020202020202020202020202020202020202020202"
    }
}

/** Local account model only; this fixture never creates an identity or contacts a native runtime. */
internal fun profilePortTestState(
    context: Context,
    label: String,
    account: String,
    marmot: MarmotInterface? = null,
    additionalAccounts: List<AccountSummaryFfi> = emptyList(),
    marmotIoDispatcher: CoroutineDispatcher = MarmotDispatchers.marmotIo,
): WhiteNoiseAppState =
    WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore.forContext(context),
        accountIdHexResolver = { null },
        initialMarmotRuntime =
            marmot?.let { engine -> AppMarmotRuntime(context.cacheDir.resolve("profile-port-$label").path, engine) },
        accounts = listOf(UiOtherFixtures.account(label, account)) + additionalAccounts,
        activeAccountRef = label,
        marmotIoDispatcher = marmotIoDispatcher,
    )

/** Complete metadata used to distinguish untouched loaded fields from user edits. */
internal fun profilePortTestMetadata(
    name: String,
    about: String = "A public biography",
): UserProfileMetadataFfi = profileEditMetadata(name, about, "", "", "", "")
