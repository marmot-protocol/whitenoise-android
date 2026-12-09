package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.settings.BlockedUsersScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual regression coverage for the blocked-users settings list. */
@Config(qualifiers = "en-w360dp-h640dp-mdpi")
class BlockedUsersScreenScreenshotTest : ShotsComposeTest() {
    private val appState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { null },
            accounts =
                listOf(ShotsFixtures.account("acct", "c".repeat(64))),
            activeAccountRef = "acct",
        )

    @Test fun blockedUsersEmptyLight() {
        composeRule.setContent { WhiteNoiseTheme(darkTheme = false) { BlockedUsersScreen(appState, onBack = {}) } }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/blocked_users_empty_light.png")
    }

    @Test fun blockedUsersPopulatedDark() {
        appState.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(
                revision = 1uL,
                users =
                    listOf(
                        BlockedUserFfi("a".repeat(64), isPrivate = false, createdAtMs = 1L),
                        BlockedUserFfi("b".repeat(64), isPrivate = true, createdAtMs = 2L),
                    ),
            ),
        )
        composeRule.setContent { WhiteNoiseTheme(darkTheme = true) { BlockedUsersScreen(appState, onBack = {}) } }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/blocked_users_populated_dark.png")
    }
}
