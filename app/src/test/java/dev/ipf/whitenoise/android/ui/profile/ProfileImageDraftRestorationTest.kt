package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import dev.ipf.whitenoise.android.state.ProfileSaveOwner
import dev.ipf.whitenoise.android.ui.navigation.rememberProtectedShellSavedState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Uses the production saved draft owner, native refresh rebase and explicit commit/reset transitions. */
@RunWith(RobolectricTestRunner::class)
class ProfileImageDraftRestorationTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun untouchedPictureFollowsNewNativeBaselineAfterLock() = exercise()

    @Test fun uploadedPictureSurvivesNewNativeBaselineWhileUntouchedBannerRefreshes() {
        exercise(edited = ProfileImageTarget.Picture)
    }

    @Test fun uploadedBannerSurvivesNewNativeBaselineWhileUntouchedPictureRefreshes() {
        exercise(edited = ProfileImageTarget.Banner)
    }

    @Test fun explicitSaveMakesUploadedPictureAnUntouchedBaselineAgain() {
        exercise(edited = ProfileImageTarget.Picture, settleEdit = true)
    }

    @Test fun explicitResetDropsUploadedPictureBeforeRemount() {
        exercise(edited = ProfileImageTarget.Picture, resetEdit = true)
    }

    /** Both edited images survive a reset of the runtime generation and profile lifetime. */
    @Test fun bothImageEditsReturnForTheSameAccountInAFreshProcess() {
        assertEquals(
            ProfileImageDrafts("picture-edit", "banner-edit", "picture-B", "banner-B"),
            restoreAfterProcessRecreation(OWNER.copy(runtimeGeneration = 0, lifetime = 0)),
        )
    }

    /** A different account starts from its own image baseline when the slot is restored. */
    @Test fun anotherAccountNeverGetsTheSavedImageEdits() {
        assertEquals(
            ProfileImageDrafts("picture-B", "banner-B"),
            restoreAfterProcessRecreation(OWNER.copy(accountId = "other", runtimeGeneration = 0, lifetime = 0)),
        )
    }

    /** Changes the live owner and native image baseline after the old editor saves its state. */
    private fun restoreAfterProcessRecreation(recreatedOwner: ProfileSaveOwner): ProfileImageDrafts {
        val restoration = StateRestorationTester(composeRule)
        var owner = OWNER
        var nativePicture = "picture-A"
        var nativeBanner = "banner-A"
        var visible = ProfileImageDrafts()
        var edit: (() -> Unit)? = null
        restoration.setContent {
            DisposableEffect(Unit) {
                onDispose {
                    owner = recreatedOwner
                    nativePicture = "picture-B"
                    nativeBanner = "banner-B"
                }
            }
            var images by rememberProfileImageDrafts(owner, nativePicture, nativeBanner)
            edit = { images = images.copy(picture = "picture-edit", banner = "banner-edit") }
            visible = images
        }
        composeRule.runOnIdle { checkNotNull(edit).invoke() }
        restoration.emulateSavedInstanceStateRestore()
        return composeRule.runOnIdle { visible }
    }

    /** App Lock keeps an explicit picture removal while untouched fields can use the refreshed profile. */
    @Test fun restoredDraftWithACacheMissRefreshesOnlyUntouchedFields() {
        val locked = mutableStateOf(false)
        val native = mutableStateOf<String?>("picture-A")
        var visible = ProfileImageDrafts()
        var remove: (() -> Unit)? = null
        composeRule.setContent {
            val protected = rememberProtectedShellSavedState("account", 1, suspended = locked.value)
            if (!locked.value) {
                protected.holder.SaveableStateProvider(protected.key) {
                    var images by rememberProfileImageDrafts(OWNER, native.value, native.value)
                    remove = { images = images.without(ProfileImageTarget.Picture) }
                    visible = images
                }
            }
        }
        composeRule.runOnIdle { checkNotNull(remove).invoke() }
        composeRule.runOnIdle { locked.value = true }
        composeRule.runOnIdle {
            native.value = null
            locked.value = false
        }
        composeRule.runOnIdle { native.value = "picture-B" }
        composeRule.runOnIdle {
            assertEquals("", visible.picture)
            assertEquals("picture-B", visible.banner)
            assertEquals("picture-B", visible.baselinePicture)
        }
    }

    /**
     * Restores profile image drafts across a lock and native refresh, optionally after editing, settling or resetting.
     */
    private fun exercise(
        edited: ProfileImageTarget? = null,
        settleEdit: Boolean = false,
        resetEdit: Boolean = false,
    ) {
        val locked = mutableStateOf(false)
        val nativePicture = mutableStateOf("picture-A")
        val nativeBanner = mutableStateOf("banner-A")
        var visible = ProfileImageDrafts()
        var edit: (() -> Unit)? = null
        var settle: (() -> Unit)? = null
        var reset: (() -> Unit)? = null
        composeRule.setContent {
            val protected = rememberProtectedShellSavedState("account", 1, suspended = locked.value)
            if (!locked.value) {
                protected.holder.SaveableStateProvider(protected.key) {
                    var images by rememberProfileImageDrafts(OWNER, nativePicture.value, nativeBanner.value)
                    // This is the editor's actual native image refresh path.
                    LaunchedEffect(nativePicture.value, nativeBanner.value) {
                        images = images.rebased(nativePicture.value, nativeBanner.value)
                    }
                    edit = {
                        images = images.withUploadedImage(checkNotNull(edited), "uploaded-U", "account", "account")
                    }
                    settle = {
                        images = images.rebased(nativePicture.value, nativeBanner.value)
                    }
                    reset = {
                        images = ProfileImageDrafts(nativePicture.value, nativeBanner.value)
                    }
                    visible = images
                }
            }
        }
        if (edited != null) composeRule.runOnIdle { checkNotNull(edit).invoke() }
        if (settleEdit) {
            composeRule.runOnIdle { nativePicture.value = "uploaded-U" }
            composeRule.runOnIdle { checkNotNull(settle).invoke() }
        }
        if (resetEdit) composeRule.runOnIdle { checkNotNull(reset).invoke() }
        composeRule.runOnIdle { locked.value = true }
        composeRule.runOnIdle {
            nativePicture.value = "picture-B"
            nativeBanner.value = "banner-B"
            locked.value = false
        }
        composeRule.runOnIdle {
            val retainsEdit = !settleEdit && !resetEdit
            assertEquals(
                if (edited == ProfileImageTarget.Picture && retainsEdit) "uploaded-U" else "picture-B",
                visible.picture,
            )
            assertEquals(
                if (edited == ProfileImageTarget.Banner && retainsEdit) "uploaded-U" else "banner-B",
                visible.banner,
            )
            assertEquals("picture-B", visible.baselinePicture)
            assertEquals("banner-B", visible.baselineBanner)
        }
    }

    private companion object {
        val OWNER = ProfileSaveOwner("account", "account-id", runtimeGeneration = 1, lifetime = 2)
    }
}
