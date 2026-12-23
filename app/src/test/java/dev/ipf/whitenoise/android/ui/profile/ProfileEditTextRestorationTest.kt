package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.currentCompositeKeyHashCode
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.navigation.ShellNavDisplay
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute
import dev.ipf.whitenoise.android.ui.navigation.ShellSectionMotion
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsPageState
import dev.ipf.whitenoise.android.ui.settings.settingsPageStateKey
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue

/** Typed profile text through a screen that is taken away and restored, with profile reads arriving afterwards. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ProfileEditTextRestorationTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val restoration = StateRestorationTester(composeRule)
    private val owner = mutableStateOf(profilePortTestState(app, "alice", ACCOUNT_A))
    private val published = LinkedBlockingQueue<UserProfileMetadataFfi>()
    private var cached: UserProfileMetadataFfi? = profilePortTestMetadata("Alice").copy(picture = PICTURE)
    private var whileAway: () -> Unit = {}
    private var refresh = CompletableDeferred<UserProfileMetadataFfi?>()
    private var acceptPublication = true

    /** A read that settles after the return updates only the untouched field, and Save publishes every edit. */
    @Test fun aLateRefreshKeepsTypedTextAndUpdatesTheRest() {
        show()
        typeNameAndRemovePicture()
        refresh = CompletableDeferred()
        restoration.emulateSavedInstanceStateRestore()
        field("name").assertTextContains("Typed name")
        refresh.complete(profilePortTestMetadata("Renamed elsewhere", "Fresh biography").copy(picture = PICTURE))
        field("name").assertTextContains("Typed name")
        field("about").assertTextContains("Fresh biography")
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { published.isNotEmpty() }
        val saved = published.remove()
        assertEquals("Typed name", saved.displayName)
        assertEquals("Fresh biography", saved.about)
        assertNull("the picture edit is published with the text", saved.picture)
    }

    /** A profile that changed while the screen was away is what untouched fields show and Cancel returns to. */
    @Test fun aProfileChangedWhileAwayBecomesTheBaseline() {
        show()
        typeNameAndRemovePicture()
        refresh = CompletableDeferred(profilePortTestMetadata("Renamed elsewhere", "Fresh biography"))
        restoration.emulateSavedInstanceStateRestore()
        field("name").assertTextContains("Typed name")
        field("about").assertTextContains("Fresh biography")
        composeRule.onNodeWithContentDescription("Back").performClick()
        field("name").assertTextContains("Renamed elsewhere")
    }

    /** The cached profile can be older than the last read, so text typed to match it is still an edit. */
    @Test fun textTypedBackToAnOlderCachedNameIsStillAnEdit() {
        val latest = profilePortTestMetadata("Published name").copy(picture = "https://example.com/latest.jpg")
        refresh = CompletableDeferred(latest)
        show()
        field("name").assertTextContains("Published name")
        composeRule.onNodeWithTag("profile.edit").performClick()
        field("name").performTextReplacement("Alice")
        refresh = CompletableDeferred()
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { published.isNotEmpty() }
        val saved = published.remove()
        assertEquals("Alice", saved.displayName)
        assertEquals("the untouched picture is the last one read", latest.picture, saved.picture)
    }

    /** Without a cached profile or a successful read, the restored edit still knows what it started from. */
    @Test fun aFailedReadAfterRestorationKeepsTheEditSavable() {
        show()
        typeNameAndRemovePicture()
        cached = null
        refresh = CompletableDeferred(value = null)
        restoration.emulateSavedInstanceStateRestore()
        field("name").assertTextContains("Typed name")
        field("about").assertTextContains("A public biography")
        composeRule.onNodeWithTag("profile.save").assertIsEnabled()
    }

    /** A paste too large for Android's saved state is left out of it, so the page starts from the profile again. */
    @Test fun anOversizedEditIsNotSaved() {
        show()
        composeRule.onNodeWithTag("profile.edit").performClick()
        field("about").performTextReplacement("x".repeat(65_536))
        restoration.emulateSavedInstanceStateRestore()
        field("about").assertTextContains("A public biography")
    }

    /** A new shell ancestor and account lifetime leave the same account's editor state addressable. */
    @Test fun sameAccountKeepsTypingAfterTheProcessLifetimeChanges() {
        owner.value.profileSave.clear()
        val savedOwner = checkNotNull(owner.value.profileSave.owner)
        var ancestor = "before recreation"
        var routeKey: Long? = null
        show { editor ->
            key(ancestor) {
                ProfileEditorShell(onRouteKey = { routeKey = it }, editor = editor)
            }
        }
        typeNameAndRemovePicture()
        val savedRouteKey = composeRule.runOnIdle { checkNotNull(routeKey) }
        whileAway = {
            // Same-process restoration otherwise keeps Navigation 3's class hash unchanged.
            ancestor = "after recreation"
            routeKey = null
            owner.value = profilePortTestState(app, "alice", ACCOUNT_A)
            assertNotEquals(savedOwner.lifetime, checkNotNull(owner.value.profileSave.owner).lifetime)
        }
        restoration.emulateSavedInstanceStateRestore()
        assertEquals(savedRouteKey, composeRule.runOnIdle { checkNotNull(routeKey) })
        field("name").assertTextContains("Typed name")
        composeRule.onNodeWithTag("profile.save").assertIsEnabled().performClick()
        composeRule.waitUntil { published.isNotEmpty() }
        val saved = published.remove()
        assertEquals("Typed name", saved.displayName)
        assertNull(saved.picture)
    }

    /** Text saved for one account is not restored when the screen returns under another account. */
    @Test fun anotherAccountStartsFromItsOwnProfile() {
        show()
        typeNameAndRemovePicture()
        whileAway = {
            owner.value = profilePortTestState(app, "alice", ACCOUNT_B)
            cached = profilePortTestMetadata("Bob")
        }
        restoration.emulateSavedInstanceStateRestore()
        field("name").assertTextContains("Bob")
        composeRule.onNodeWithTag("profile.edit").performClick()
        field("name").assertTextContains("Bob")
    }

    /** Refreshing a rejected name edit keeps the new biography and the retry survives recreation. */
    @Test fun refreshedRejectedDraftCanBeEditedAndRestored() {
        acceptPublication = false
        show()
        composeRule.onNodeWithTag("profile.edit").performClick()
        field("name").performTextReplacement("Rejected name")
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil {
            val presentation = owner.value.profileSave.presentation
            presentation?.pending == false
        }

        refresh = CompletableDeferred(profilePortTestMetadata("Alice", "New biography"))
        restoration.emulateSavedInstanceStateRestore()
        field("about").assertTextContains("New biography")
        composeRule.onNodeWithTag("profile.edit").performClick()
        field("name").assertTextContains("Rejected name")
        field("about").assertTextContains("New biography")
        field("name").performTextReplacement("Updated retry")

        restoration.emulateSavedInstanceStateRestore()
        field("name").assertTextContains("Updated retry")
        field("about").assertTextContains("New biography")
        composeRule.onNodeWithTag("profile.save").assertIsEnabled()
    }

    /** Edits the name and removes the picture through the controls a user has. */
    private fun typeNameAndRemovePicture() {
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.photo_actions").performClick()
        composeRule.onNodeWithText(app.getString(R.string.remove_photo)).performClick()
        field("name").performTextReplacement("Typed name")
    }

    /** One of the four text fields, scrolled into view. */
    private fun field(name: String) = composeRule.onNodeWithTag("profile.${name}_field").performScrollTo()

    /** Renders the production editor with controlled profile reads and publication, running [whileAway] as it goes. */
    private fun show(container: @Composable (@Composable () -> Unit) -> Unit = { editor -> editor() }) {
        restoration.setContent {
            DisposableEffect(Unit) { onDispose { whileAway() } }
            WhiteNoiseTheme {
                container {
                    ProfileEditScreen(
                        appState = owner.value,
                        onBack = {},
                        cachedProfile = { cached },
                        loadProfile = { refresh.await() },
                        publishProfile = { metadata ->
                            published.add(metadata)
                            metadata.takeIf { acceptPublication }
                        },
                        resolveAddress = { awaitCancellation() },
                        resolveLightning = { true },
                    )
                }
            }
        }
    }

    /** Uses the shell's NavDisplay, Settings frame and destination state holder around the production editor. */
    @Composable
    private fun ProfileEditorShell(
        onRouteKey: (Long) -> Unit,
        editor: @Composable () -> Unit,
    ) {
        val profile = ShellRoute.Settings(SettingsDetail.Profile)
        ShellNavDisplay(
            stack = listOf(ShellRoute.Chats, ShellRoute.Settings(null), profile),
            frame = { route, entry ->
                ShellSectionMotion(route, owner.value.activeAccountRef, suppressMotion = true, content = entry)
            },
        ) { route ->
            if (route == profile) {
                val routeKey = currentCompositeKeyHashCode
                SideEffect { onRouteKey(routeKey) }
                val pageState = rememberSettingsPageState(listOf(profile))
                pageState.SaveableStateProvider(settingsPageStateKey(profile), editor)
            }
        }
    }

    private companion object {
        const val ACCOUNT_A = "0101010101010101010101010101010101010101010101010101010101010101"
        const val ACCOUNT_B = "0202020202020202020202020202020202020202020202020202020202020202"
        const val PICTURE = "https://example.com/alice.jpg"
    }
}
