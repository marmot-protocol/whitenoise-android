package dev.ipf.whitenoise.android.ui

import android.content.ActivityNotFoundException
import android.content.Context
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupSetupScreen
import dev.ipf.whitenoise.android.ui.group.GroupEditGifFixture
import dev.ipf.whitenoise.android.ui.group.GroupEditScreen
import dev.ipf.whitenoise.android.ui.group.ImageSearchSheet
import dev.ipf.whitenoise.android.ui.profile.ContactPrivateDetailsRoot
import dev.ipf.whitenoise.android.ui.settings.CustomEmojiScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * #6392: on a device or work profile with no photo or file picker app, every picture picker says so instead of
 * crashing the screen. The registry fails each launch the way Android does when no activity can answer it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w360dp-h1200dp-mdpi")
class PickerUnavailableScreensTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val registry = NoPickerRegistry()

    /** The group editor's photo and file choices each report their missing picker. */
    @Test
    fun groupEditorReportsMissingPhotoAndFilePickers() {
        val fixture = GroupEditGifFixture()
        try {
            mount { GroupEditScreen(fixture.state, fixture.controller.value, onBack = {}) }
            choose("group_edit.photoAction", R.string.choose_photos)
            assertNotice(fixture.state, R.string.photo_picker_unavailable)
            choose("group_edit.photoAction", R.string.choose_files)
            assertNotice(fixture.state, R.string.document_picker_unavailable)
            assertEquals(2, registry.attempts)
        } finally {
            fixture.close()
        }
    }

    /** The new-group setup's photo and file choices each report their missing picker. */
    @Test
    fun newGroupSetupReportsMissingPhotoAndFilePickers() {
        val state = signedIn()
        try {
            mount {
                NewGroupSetupScreen(
                    appState = state,
                    members = emptyList(),
                    onBack = {},
                    onCreateCompletedOpen = { _, _ -> },
                )
            }
            composeRule.onNodeWithTag("group_setup.customize").performClick()
            choose("group_setup.photoAction", R.string.choose_photos)
            assertNotice(state, R.string.photo_picker_unavailable)
            choose("group_setup.photoAction", R.string.choose_files)
            assertNotice(state, R.string.document_picker_unavailable)
            assertEquals(2, registry.attempts)
        } finally {
            state.mutationsScope.cancel()
        }
    }

    /** The custom emoji screen's photo and file choices each report their missing picker. */
    @Test
    fun customEmojiScreenReportsMissingPhotoAndFilePickers() {
        val state = signedIn()
        try {
            mount { CustomEmojiScreen(state) {} }
            composeRule.onNodeWithText(context.getString(R.string.choose_photos)).performClick()
            assertNotice(state, R.string.photo_picker_unavailable)
            composeRule.onNodeWithText(context.getString(R.string.choose_files)).performClick()
            assertNotice(state, R.string.document_picker_unavailable)
            assertEquals(2, registry.attempts)
        } finally {
            state.mutationsScope.cancel()
        }
    }

    /** The image search sheet shows the missing photo picker in its own status line, above which it is drawn. */
    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun imageSearchSheetShowsMissingPhotoPickerInTheSheet() {
        mount {
            ImageSearchSheet(
                initialUrl = "",
                header = "Edit image",
                title = "Test image",
                seed = "test",
                urlLabel = "Image URL",
                applyInFlight = false,
                onApply = {},
                onPickPhoto = {},
                onDismiss = {},
            )
        }
        composeRule.onNodeWithText(context.getString(R.string.group_image_source_photos)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.photo_picker_unavailable)).assertIsDisplayed()
        assertEquals(1, registry.attempts)
    }

    /** A contact's private picture editor shows the missing photo picker inside its dialog. */
    @Test
    fun contactPictureEditorShowsMissingPhotoPickerInTheDialog() {
        val state = signedIn()
        try {
            mount {
                ContactPrivateDetailsRoot(
                    appState = state,
                    account = ACCOUNT_REF,
                    contact = "b2".repeat(32),
                    profileName = "Maya",
                    nickname = "",
                    notes = "",
                    ownerIsCurrent = { true },
                    onDismiss = {},
                    securePolicy = SecureFlagPolicy.SecureOff,
                )
            }
            composeRule.onNodeWithTag("contact_picture.pick").performScrollTo().performClick()
            composeRule
                .onNodeWithText(context.getString(R.string.photo_picker_unavailable))
                .performScrollTo()
                .assertIsDisplayed()
            assertEquals(1, registry.attempts)
        } finally {
            state.mutationsScope.cancel()
        }
    }

    /** Mounts [content] in the app theme with the registry that has no picker app behind it. */
    private fun mount(content: @Composable () -> Unit) {
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                WhiteNoiseTheme { content() }
            }
        }
    }

    /** Opens the photo menu behind [menuTag] and picks the item labelled [itemRes]. */
    private fun choose(
        menuTag: String,
        itemRes: Int,
    ) {
        composeRule.onNodeWithTag(menuTag).performClick()
        composeRule.onNodeWithText(context.getString(itemRes)).performClick()
        composeRule.waitForIdle()
    }

    /** Asserts that [state] shows [messageRes] as its notice, then clears it for the next step. */
    private fun assertNotice(
        state: WhiteNoiseAppState,
        messageRes: Int,
    ) {
        composeRule.runOnIdle {
            assertEquals(AppText.Resource(messageRes), state.toast?.title)
            state.clearToast()
        }
    }

    /** A signed-in app state for one account. */
    private fun signedIn(): WhiteNoiseAppState =
        UiOtherFixtures.appState(
            context,
            ACCOUNT_REF,
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
            accountIdHexResolver = { ACCOUNT_ID },
        )

    /** A registry with no picker app installed: every launch fails as Android fails it without one. */
    private class NoPickerRegistry :
        ActivityResultRegistry(),
        ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this
        var attempts = 0

        /** Counts the attempt, then throws as the platform does when no activity resolves the request. */
        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            attempts++
            throw ActivityNotFoundException("No Activity found to handle $contract")
        }
    }

    private companion object {
        const val ACCOUNT_REF = "alice"
        val ACCOUNT_ID = "a1".repeat(32)
    }
}
