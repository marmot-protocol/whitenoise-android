package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.group.GroupMemberMutationStatus
import dev.ipf.whitenoise.android.ui.group.PendingGroupInviteRow
import dev.ipf.whitenoise.android.ui.group.pendingInviteSubtitle
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual contract for the targeted progress shown by group roster mutations. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class GroupRosterMutationScreenshotTest : ShotsComposeTest() {
    @Test fun pendingGroupRosterMutationsDark() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                Surface(modifier = Modifier.width(360.dp).testTag(TAG)) {
                    Column {
                        PendingGroupInviteRow(
                            title = "Ada Lovelace",
                            subtitle = "Invite pending",
                            avatarSeed = "ada",
                            avatarUrl = null,
                            onClick = {},
                        )
                        PersonRow(
                            segmented = false,
                            title = "Grace Hopper",
                            subtitle = "npub1grace…9k2m",
                            avatarSeed = "grace",
                            avatarUrl = null,
                            trailing = {
                                GroupMemberMutationStatus(isAdmin = true, inProgress = true)
                            },
                        )
                        PersonRow(
                            segmented = false,
                            title = "Linus Torvalds",
                            subtitle = "npub1linus…7p3v",
                            avatarSeed = "linus",
                            avatarUrl = null,
                            trailing = {
                                GroupMemberMutationStatus(isAdmin = false, inProgress = true)
                            },
                        )
                    }
                }
            }
        }
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/group_roster_mutations_dark.png")
    }

    @Test fun pendingInviteRowPreservesCopyAction() {
        var copyCount = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                PendingGroupInviteRow(
                    title = "Ada Lovelace",
                    subtitle = "Invite pending",
                    avatarSeed = "ada",
                    avatarUrl = null,
                    onClick = { copyCount += 1 },
                )
            }
        }
        composeRule.onNodeWithText("Ada Lovelace").performClick()
        composeRule.runOnIdle { assertEquals(1, copyCount) }
    }

    /** Resolved display names show plain "Invite pending", while nameless invitees keep the shortened npub fallback. */
    @Test fun pendingInviteSubtitleUsesPlainTextForNamedAndShortNpubForNameless() {
        val npub = "npub1yqsjygeyy5nzw2pf9g4jctfw9ucrzv3nxs6nvdec8yark0pa8clst3m4tg"
        val shortNpub = IdentityFormatter.short(npub)
        val hex = "20".repeat(32)
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    Text(pendingInviteSubtitle(name = "Ada Lovelace", inviteNpub = npub, memberRef = hex))
                    Text(pendingInviteSubtitle(name = shortNpub, inviteNpub = npub, memberRef = hex))
                }
            }
        }
        composeRule.onNodeWithText("Invite pending").assertIsDisplayed()
        composeRule.onNodeWithText("Invite pending: $shortNpub").assertIsDisplayed()
    }

    private companion object {
        const val TAG = "group-roster-mutations"
    }
}
