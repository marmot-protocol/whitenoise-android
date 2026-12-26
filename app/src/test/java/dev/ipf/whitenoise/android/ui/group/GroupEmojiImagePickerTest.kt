@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.media.GroupEmojiImageException
import dev.ipf.whitenoise.android.media.GroupEmojiImageRenderer
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w800dp-h1200dp")
class GroupEmojiImagePickerTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test fun catalogSelectionPreviewsAndAppliesTheExactGeneratedDraft() {
        var applied: ImageUploadDraft? = null
        var rendered: ImageUploadDraft? = null
        val used = mutableListOf<String>()
        composeRule.setUiOtherContent {
            GroupEmojiImagePickerSheet(
                applyInFlight = false,
                recentEmojis = listOf("😀"),
                onEmojiUsed = used::add,
                onApply = { applied = it },
                onDismiss = {},
                renderer = {
                    GroupEmojiImageRenderer.render(it, hasGlyph = { _, _ -> true }).also { draft -> rendered = draft }
                },
            )
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("😀").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithText("😀").onFirst().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                composeRule
                    .onNodeWithContentDescription("Generated group image preview using 😀")
                    .fetchSemanticsNode()
            }.isSuccess
        }
        composeRule.onNodeWithContentDescription("Generated group image preview using 😀").assertIsDisplayed()
        composeRule.onNodeWithText("Use emoji image").assertIsEnabled().performClick()
        composeRule.runOnIdle {
            assertNotNull(applied)
            assertSame(rendered, applied)
            assertEquals(listOf("😀"), used)
        }
    }

    /** A third emoji shows the limit error, and removing a chosen emoji lets another take its place. */
    @Test fun thirdSelectionShowsLimitThenRemovalAllowsReplacement() {
        var applied: ImageUploadDraft? = null
        // Keyed by selection, not last-write-wins: a producer cancelled by a
        // newer selection still runs its non-suspending renderer to
        // completion on Dispatchers.Default, so a stale intermediate render
        // ([🚀]) can finish after the final one and must not confuse the
        // assertions. The sheet itself is safe — withContext re-checks
        // cancellation before publishing, and consumers gate on the current
        // selection — this is purely test-observation ordering.
        val renderedBySelection = ConcurrentHashMap<List<String>, ImageUploadDraft>()
        composeRule.setUiOtherContent {
            GroupEmojiImagePickerSheet(
                applyInFlight = false,
                recentEmojis = listOf("😀", "🚀", "🎉"),
                onEmojiUsed = {},
                onApply = { applied = it },
                onDismiss = {},
                renderer = { emojis ->
                    GroupEmojiImageRenderer
                        .render(emojis, hasGlyph = { _, _ -> true })
                        .also { draft -> renderedBySelection[emojis] = draft }
                },
            )
        }
        select("😀")
        select("🚀")
        select("🎉")
        composeRule.onNodeWithText("Choose at most two emoji.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Remove 😀").performClick()
        select("🎉")
        awaitPreview("Generated group image preview using 🚀 🎉")
        composeRule.onNodeWithText("Use emoji image").assertIsEnabled().performClick()
        composeRule.runOnIdle {
            assertNotNull(applied)
            assertSame(renderedBySelection[listOf("🚀", "🎉")], applied)
        }
    }

    @Test fun rejectedThirdSelectionIsNotRecordedAsRecentEmojiUsage() {
        val used = mutableListOf<String>()
        composeRule.setUiOtherContent {
            GroupEmojiImagePickerSheet(
                applyInFlight = false,
                recentEmojis = listOf("😀", "🚀", "🎉"),
                onEmojiUsed = used::add,
                onApply = {},
                onDismiss = {},
                renderer = { GroupEmojiImageRenderer.render(it, hasGlyph = { _, _ -> true }) },
            )
        }
        select("😀")
        select("🚀")
        select("🎉")
        composeRule.onNodeWithText("Choose at most two emoji.").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(listOf("😀", "🚀"), used) }
    }

    /** An emoji the font cannot draw explains the failure and keeps Use emoji image disabled. */
    @Test fun unsupportedGlyphExplainsFailureAndKeepsApplyDisabled() {
        composeRule.setUiOtherContent {
            GroupEmojiImagePickerSheet(
                applyInFlight = false,
                recentEmojis = listOf("🫨"),
                onEmojiUsed = {},
                onApply = {},
                onDismiss = {},
                renderer = { throw GroupEmojiImageException.UnsupportedGlyph },
            )
        }
        select("🫨")
        // The renderer failure surfaces from a Dispatchers.Default hop that
        // waitForIdle does not await — poll for the error like awaitPreview
        // does for success, instead of asserting the very next frame.
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule
                .onAllNodesWithText("This emoji cannot be rendered on this device.")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithText("This emoji cannot be rendered on this device.").assertIsDisplayed()
        assertAnnouncedError("This emoji cannot be rendered on this device.", errorRegionId())
        composeRule.onNodeWithText("Use emoji image").assertIsNotEnabled()
    }

    /** Cancelling dispatches dismissal immediately once while keeping footer geometry and no apply progress. */
    @Test
    @Config(qualifiers = "en-w360dp-h780dp-mdpi")
    fun cancelKeepsFooterGeometryAndDoesNotStartApplyProgress() {
        var dismissCalls = 0
        composeRule.setUiOtherContent(darkTheme = true, amoled = true, fontScale = 1f) {
            GroupEmojiImagePickerSheet(
                applyInFlight = false,
                recentEmojis = listOf("😀"),
                onEmojiUsed = {},
                onApply = { error("Cancel must not apply") },
                onDismiss = { dismissCalls++ },
                renderer = { error("No selection") },
            )
        }
        composeRule.waitForIdle()
        val label = composeRule.onNodeWithText("Use emoji image", useUnmergedTree = true)
        val before = label.fetchSemanticsNode().boundsInRoot.size
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.runOnIdle { assertEquals(1, dismissCalls) }
        composeRule.mainClock.advanceTimeBy(16)
        composeRule.waitForIdle()
        assertEquals(before, label.fetchSemanticsNode().boundsInRoot.size)
        composeRule
            .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
            .assertCountEquals(0)
        composeRule.runOnIdle { assertEquals(1, dismissCalls) }
        composeRule.mainClock.autoAdvance = true
        composeRule.runOnIdle { assertEquals(1, dismissCalls) }
    }

    /** While the image is being applied, selection, removal and dismissal are locked. */
    @Test fun inFlightApplyLocksSelectionRemovalActionsAndDismissal() {
        val applyInFlight = androidx.compose.runtime.mutableStateOf(false)
        var dismissCalls = 0
        composeRule.setUiOtherContent {
            GroupEmojiImagePickerSheet(
                applyInFlight = applyInFlight.value,
                recentEmojis = listOf("😀", "🚀"),
                onEmojiUsed = {},
                onApply = {},
                onDismiss = { dismissCalls++ },
                renderer = { GroupEmojiImageRenderer.render(it, hasGlyph = { _, _ -> true }) },
            )
        }
        select("😀")
        awaitPreview("Generated group image preview using 😀")
        composeRule.runOnIdle { applyInFlight.value = true }
        composeRule.onNodeWithContentDescription("Remove 😀").assertIsNotEnabled()
        composeRule.onAllNodesWithText("🚀").onFirst().assertIsNotEnabled()
        composeRule.onNodeWithText("Cancel").assertIsNotEnabled()
        composeRule.onNodeWithText("Use emoji image").assertIsNotEnabled()
        // Busy sheets expose no dismissal accessibility action.
        composeRule
            .onAllNodes(
                androidx.compose.ui.test.SemanticsMatcher
                    .keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.Dismiss),
            ).assertCountEquals(0)
        composeRule.onNodeWithTag(GROUP_EMOJI_IMAGE_PICKER_TAG).assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(0, dismissCalls) }
    }

    /** Each picked emoji's chip reads as a localized "Remove <emoji>" button, never as the raw "<emoji> ×" glyphs. */
    @Test fun removeChipsReadAsLocalizedRemoveButtons() {
        showPicker(recentEmojis = listOf("😀", "🚀"))
        select("😀")
        select("🚀")

        listOf("😀", "🚀").forEach { emoji ->
            composeRule
                .onNodeWithContentDescription("Remove $emoji")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .assertIsEnabled()
            composeRule.onAllNodesWithText("$emoji ×").assertCountEquals(0)
        }
    }

    /** The limit error appears inside the polite live region that was on screen before it, so it is announced. */
    @Test fun limitErrorAppearsInsideTheLiveRegionAlreadyOnScreen() {
        showPicker(recentEmojis = listOf("😀", "🚀", "🎉"))
        val regionId = errorRegionId()

        select("😀")
        select("🚀")
        select("🎉")

        assertAnnouncedError("Choose at most two emoji.", regionId)
    }

    /** A failed render is announced from the same live region as the limit and unsupported-emoji errors. */
    @Test fun failedRenderIsAnnouncedFromTheSameLiveRegion() {
        showPicker(recentEmojis = listOf("😀"), renderer = { error("renderer failed") })
        val regionId = errorRegionId()

        select("😀")
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText(PREPARE_FAILED).fetchSemanticsNodes().isNotEmpty()
        }

        assertAnnouncedError(PREPARE_FAILED, regionId)
    }

    /** Opens the picker with [recentEmojis] and a [renderer] that accepts every glyph by default. */
    private fun showPicker(
        recentEmojis: List<String>,
        renderer: (List<String>) -> ImageUploadDraft = { emojis ->
            GroupEmojiImageRenderer.render(emojis, hasGlyph = { _, _ -> true })
        },
    ) {
        composeRule.setUiOtherContent {
            GroupEmojiImagePickerSheet(
                applyInFlight = false,
                recentEmojis = recentEmojis,
                onEmojiUsed = {},
                onApply = {},
                onDismiss = {},
                renderer = renderer,
            )
        }
    }

    /** The error region's semantics id, after checking it is on screen as a polite live region before any error. */
    private fun errorRegionId(): Int {
        val region = composeRule.onNodeWithTag(GROUP_EMOJI_IMAGE_ERROR_TAG, useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, region.config.getOrNull(SemanticsProperties.LiveRegion))
        return region.id
    }

    /** [text] is shown inside the same live region node [regionId] that existed before the error. */
    private fun assertAnnouncedError(
        text: String,
        regionId: Int,
    ) {
        assertEquals(regionId, errorRegionId())
        composeRule
            .onNode(hasText(text) and hasAnyAncestor(hasTestTag(GROUP_EMOJI_IMAGE_ERROR_TAG)), useUnmergedTree = true)
            .assertIsDisplayed()
    }

    private fun select(emoji: String) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText(emoji).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithText(emoji).onFirst().performClick()
    }

    /** Waits until the preview image described as [description] is shown. */
    private fun awaitPreview(description: String) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runCatching { composeRule.onNodeWithContentDescription(description).fetchSemanticsNode() }.isSuccess
        }
    }

    private companion object {
        const val PREPARE_FAILED = "Couldn't download or prepare that image."
    }
}
