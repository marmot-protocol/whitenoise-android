package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies single-action accessibility semantics, inline dismiss, and short-window behavior on notice strips. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class CompactChatListNoticeStripTest {
    @get:Rule val composeRule = createComposeRule()

    /** Relay warning strip exposes one labeled button action (no nested duplicate clickables) and triggers review. */
    @Test fun relayWarningStripExposesSingleAccessibleAction() {
        var reviews = 0
        composeRule.setUiOtherContent {
            ChatRelayWarningBanner(critical = true, changed = false, onReview = { reviews++ })
        }
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(1)
        composeRule
            .onNodeWithTag("chats.relay.review")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(
                SemanticsMatcher("has Review relays click label") {
                    it.config.getOrNull(SemanticsActions.OnClick)?.label == "Review relays"
                },
            ).performClick()
        composeRule.runOnIdle { assertEquals(1, reviews) }
    }

    /** Private-key reminder exposes one labeled Save key action and one sibling Not now dismiss button. */
    @Test fun privateKeyReminderStripExposesTwoDistinctControls() {
        var saves = 0
        var dismisses = 0
        composeRule.setUiOtherContent {
            PrivateKeyReminderBanner(onSaveKey = { saves++ }, onNotNow = { dismisses++ })
        }
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(2)
        composeRule
            .onNodeWithTag(PRIVATE_KEY_REMINDER_SAVE_TAG)
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(
                SemanticsMatcher("has Save key click label") {
                    it.config.getOrNull(SemanticsActions.OnClick)?.label == "Save key"
                },
            ).performClick()
        composeRule.runOnIdle { assertEquals(1, saves) }
        composeRule
            .onNodeWithTag(PRIVATE_KEY_REMINDER_NOT_NOW_TAG)
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Not now")))
            .performClick()
        composeRule.runOnIdle {
            assertEquals(1, dismisses)
            assertEquals(1, saves)
        }
    }

    /** Simultaneous relay warning and private-key reminder remain usable in a 360x320dp short window at 1.3x font. */
    @Test fun simultaneousNoticesStayUsableInConstrainedHeight() {
        var reviews = 0
        var dismisses = 0
        composeRule.setUiOtherContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.3f)) {
                Box(Modifier.size(360.dp, 320.dp)) {
                    Column {
                        ChatRelayWarningBanner(critical = true, changed = true, onReview = { reviews++ })
                        PrivateKeyReminderBanner(onSaveKey = {}, onNotNow = { dismisses++ })
                    }
                }
            }
        }
        composeRule.onNodeWithTag("chats.relay.review").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag(PRIVATE_KEY_REMINDER_NOT_NOW_TAG).assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertEquals(1, reviews)
            assertEquals(1, dismisses)
        }
    }

    /** Overflowing long copy remains scrollable and actionable in both inline and stacked constrained windows. */
    @Test fun overflowingNoticesRemainScrollableInInlineAndStackedLayouts() {
        val longBody =
            "A very long localized explanation that intentionally overflows a constrained short landscape window " +
                "so the user can still scroll inside the strip to reach the primary and dismiss actions safely."
        var inlineActed = 0
        var stackedActed = 0
        composeRule.setUiOtherContent {
            Column {
                Box(Modifier.size(360.dp, 220.dp)) {
                    CompactChatListNoticeStrip(
                        spec =
                            CompactNoticeSpec(
                                title = "Inline notice",
                                body = longBody,
                                actionLabel = "Open",
                                onAction = { inlineActed++ },
                                tag = "notice.inline",
                                actionTag = "notice.inline.action",
                            ),
                    )
                }
                Box(Modifier.size(280.dp, 220.dp)) {
                    CompactChatListNoticeStrip(
                        spec =
                            CompactNoticeSpec(
                                title = "Stacked notice",
                                body = longBody,
                                actionLabel = "Save",
                                onAction = { stackedActed++ },
                                tag = "notice.stacked",
                                actionTag = "notice.stacked.action",
                                dismissLabel = "Later",
                                onDismiss = {},
                                dismissTag = "notice.stacked.dismiss",
                            ),
                    )
                }
            }
        }
        composeRule.onAllNodes(hasScrollAction()).assertCountEquals(2)
        composeRule.onNodeWithTag("notice.inline.action").assert(hasScrollAction()).performClick()
        composeRule.onNodeWithTag("notice.stacked.action").performScrollTo().performClick()
        composeRule.runOnIdle {
            assertEquals(1, inlineActed)
            assertEquals(1, stackedActed)
        }
    }
}
