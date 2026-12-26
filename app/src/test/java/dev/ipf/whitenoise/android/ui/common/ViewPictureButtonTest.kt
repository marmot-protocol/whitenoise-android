package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.hasContentDescriptionExactly
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.group.GroupDetailsHeader
import dev.ipf.whitenoise.android.ui.profile.PersonProfileContent
import dev.ipf.whitenoise.android.ui.profile.PersonProfilePresentation
import dev.ipf.whitenoise.android.ui.profile.ProfileFollowRowState
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Avatars that open the picture viewer read as a named "View profile picture" button, not as their initials. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ViewPictureButtonTest {
    @get:Rule val rule = createComposeRule()

    private val viewPicture =
        ApplicationProvider.getApplicationContext<Context>().getString(R.string.profile_view_picture)

    /** The chat-details avatar is a named button. */
    @Test fun chatDetailsAvatarIsANamedViewPictureButton() {
        rule.setUiOtherContent {
            GroupDetailsHeader(
                title = "Weekend hikers",
                subtitle = "8 members",
                description = "",
                seed = "stable-seed",
                pictureUrl = null,
                archived = false,
            )
        }

        rule.onNodeWithTag("chat_info.avatar").assertNamedViewPictureButton()
    }

    /** The profile sheet's avatar is a named button. */
    @Test fun profileAvatarIsANamedViewPictureButton() {
        rule.setUiOtherContent {
            PersonProfileContent(
                person =
                    PersonProfilePresentation(
                        title = "Alice",
                        publishedName = "Alice",
                        seed = "alice-seed",
                        pictureUrl = null,
                        bannerUrl = null,
                        avatarClickable = true,
                        about = "",
                        publicKey = "npub1aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaasyujmmd",
                        nip05 = null,
                        nip05Verified = false,
                        lightningAddress = null,
                        hasTarget = true,
                        self = false,
                    ),
                scroll = rememberScrollState(),
                follow = ProfileFollowRowState(showsUnfollow = false, inProgress = false, enabled = true),
                busy = false,
                fromGroup = false,
                copied = false,
                onBack = {},
                onMessage = {},
                onFollow = {},
                onCopy = {},
                onAvatar = {},
                onBanner = {},
                onCopyLightning = {},
            )
        }

        rule.onNodeWithTag("person_profile.avatar").assertNamedViewPictureButton().assertHasClickAction()
    }

    /** Asserts the merged node is named "View profile picture" and has the button role. */
    private fun SemanticsNodeInteraction.assertNamedViewPictureButton(): SemanticsNodeInteraction =
        assert(hasContentDescriptionExactly(viewPicture))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
}
