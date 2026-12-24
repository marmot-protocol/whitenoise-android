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
import dev.ipf.marmotkit.RelayListFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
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
        resolveLightning: suspend (String) -> Boolean = { true },
    ) {
        composeRule.setUiOtherContent {
            ProfileEditScreen(
                appState = app,
                onBack = {},
                cachedProfile = { profilePortTestMetadata("Alice") },
                loadProfile = { awaitCancellation() },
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

    /** Stub only the native calls used by publication and return an authoritative profile. */
    private fun publicationEngine(
        latest: UserProfileMetadataFfi? = null,
        onPublish: (Array<out Any?>) -> Unit,
    ): MarmotInterface =
        Proxy.newProxyInstance(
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
                "accountNip65Relays" -> listOf(RELAY)
                "userProfile" -> latest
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

    private companion object {
        const val ACCOUNT = "0101010101010101010101010101010101010101010101010101010101010101"
        const val RELAY = "wss://profile.example"
        const val BOOTSTRAP = "wss://bootstrap.example"
    }
}
