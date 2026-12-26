package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.state.picturesOfPeopleIn
import dev.ipf.whitenoise.android.ui.chats.ChatPictureStage
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_MEMBER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.PendingInviteAvatarFetchGuardTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What a person's picture may do on a screen that says nothing about it (#6279). The app gives every screen a permission
 * that asks the chats, so a new place follows the rule before anyone thinks of it.
 * [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class DefaultPicturePermissionTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val stage = ChatPictureStage(composeRule)
    private val checks get() = stage.checks

    /** Releases the chat list and the image loader. */
    @After
    fun tearDown() = stage.close()

    /** Someone known only from a chat the user is not in shows initials until they share a joined chat. */
    @Test
    fun aPersonKnownOnlyFromALeftOrLostChatWaits() {
        drawSomeoneKnownFrom { left() }
        checks.assertNone("left")
        composeRule.runOnIdle { stage.knownFrom(stage.fixture.removed(), INVITER, OTHER_MEMBER) }
        checks.assertNone("removed")

        composeRule.runOnIdle { stage.knownFrom(stage.otherGroup(), OTHER_MEMBER) }
        checks.await(OTHER_PICTURE_URL)
    }

    /** Someone the user gave a nickname loads. */
    @Test
    fun aPersonWithANicknameLoads() {
        drawSomeoneKnownFrom { left() }
        checks.assertNone("before")
        composeRule.runOnIdle { stage.fixture.state.setContactNickname(OTHER_MEMBER, "Hani") }
        checks.await(OTHER_PICTURE_URL)
    }

    /** Someone no chat knows was found in another way, so nothing withholds their picture. */
    @Test
    fun aPersonNoChatKnowsLoads() {
        drawSomeoneKnownFrom(INVITER) { left() }
        checks.await(OTHER_PICTURE_URL)
    }

    /** A row made from chats waits while the app has no chat list, and loads once the next one knows the person. */
    @Test
    fun aRowMadeFromChatsHearsOfTheNextChatList() {
        val joined = stage.open(direct = false, otherMemberKnown = true) { accepted() }.group
        val state = stage.fixture.state
        drawHana { WithPicturePermission(remember { state.picturesOfPeopleIn(emptyList()) }, it) }
        checks.assertNone("without a chat list")
        composeRule.runOnIdle {
            stage.attachChatList(joined)
            stage.knownFrom(joined, OTHER_MEMBER)
        }
        checks.await(OTHER_PICTURE_URL)
    }

    /** Draws Hana's picture on a bare screen of the app, whose chat list holds [group] with [people]. */
    private fun drawSomeoneKnownFrom(
        vararg people: String = arrayOf(INVITER, OTHER_MEMBER),
        group: InvitedProfileFixture.() -> AppGroupRecordFfi,
    ) {
        val chat = stage.open(direct = false, otherMemberKnown = true, group = group)
        stage.attachChatList(chat.group)
        composeRule.runOnIdle { stage.knownFrom(chat.group, *people) }
        drawHana { it() }
    }

    /** Draws Hana's picture inside [place] on a bare screen of the app. */
    private fun drawHana(place: @Composable (@Composable () -> Unit) -> Unit) {
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                CompositionLocalProvider(*peopleRelationshipsFor(stage.fixture.state)) {
                    place { PersonAvatar("Hana", OTHER_MEMBER, 48.dp, OTHER_PICTURE_URL) }
                }
            }
        }
        checks.settle()
    }
}
