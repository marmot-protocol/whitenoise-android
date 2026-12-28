package dev.ipf.whitenoise.android.ui.screenshot

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.accountDevicesReadinessTestController
import dev.ipf.whitenoise.android.ui.group.BlockedLeaveCancelNotice
import dev.ipf.whitenoise.android.ui.group.GroupDetailsHeader
import dev.ipf.whitenoise.android.ui.group.observeGroupAccountDevicesReadiness
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Pixel baseline for the group-details header leaf (no picture URL, so the
 * seeded palette avatar keeps the shot deterministic).
 */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class GroupDetailsHeaderScreenshotTest : ShotsComposeTest() {
    /** A blocked departure explains the last-admin condition and offers cancellation. */
    @Test fun blockedLeaveShowsCancel() {
        var cancelled = false
        composeRule.setThemedSurface(modifier = Modifier.width(320.dp)) {
            BlockedLeaveCancelNotice(enabled = true, onCancel = { cancelled = true })
        }
        composeRule
            .onNodeWithTag("chat_info.cancel_blocked_leave")
            .captureRoboImage("src/test/snapshots/group_details_blocked_leave.png")
        composeRule.onNodeWithText("Cancel leave").performClick()
        assertTrue(cancelled)
    }

    /** A cleared block with unresolved membership offers a read-only retry. */
    @Test fun clearedLeaveShowsMembershipRefresh() {
        var refreshed = false
        composeRule.setThemedSurface(ShotsLook.Dark, modifier = Modifier.width(320.dp)) {
            BlockedLeaveCancelNotice(enabled = true, refreshingMembership = true, onCancel = { refreshed = true })
        }
        composeRule.onNodeWithText("Refresh").performClick()
        assertTrue(refreshed)
    }

    @Test fun groupDetailsHeaderLight() {
        render(darkTheme = false)
        composeRule.onNodeWithTag("chat_info.avatar").assertHeightIsEqualTo(115.2.dp)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/group_details_header_light.png")
    }

    /** Shows the enabled status below an editable group title in light mode. */
    @Test fun linkedDevicesHeaderLight() = captureLinkedDevicesHeader(ShotsLook.Light, "light", editable = true)

    /** Checks the enabled status in the dark theme. */
    @Test fun linkedDevicesHeaderDark() = captureLinkedDevicesHeader(ShotsLook.Dark, "dark")

    /** Checks the enabled status in the AMOLED theme. */
    @Test fun linkedDevicesHeaderAmoled() = captureLinkedDevicesHeader(ShotsLook.Amoled, "amoled")

    /** Checks readability and ordering with large text in RTL. */
    @Test fun linkedDevicesHeaderLargeRtl() = captureLinkedDevicesHeader(ShotsLook.AmoledLargeRtl, "large_rtl")

    /** Changing groups clears the cached status while the new group's activation is checked. */
    @Test fun linkedDevicesStatusClearsBeforeAnotherGroupsResultAndStaysHiddenWhenEligible() {
        val enabled = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.ALREADY_ENABLED, null, emptyList())
        val otherGroupResult = CompletableDeferred<AccountDevicesReadinessFfi>()
        val replies = mutableListOf(CompletableDeferred(enabled), otherGroupResult)
        val controller = accountDevicesReadinessTestController(Dispatchers.Unconfined) { replies.removeAt(0).await() }
        try {
            composeRule.setThemedSurface(ShotsLook.Amoled) {
                val group = controller.group
                GroupDetailsHeader(
                    title = group.name,
                    subtitle = "",
                    description = "",
                    seed = group.groupIdHex,
                    pictureUrl = null,
                    archived = false,
                    accountDevicesActivation = observeGroupAccountDevicesReadiness(controller) {}?.activation,
                )
            }
            composeRule.onNodeWithTag(LINKED_DEVICES_STATUS).assertExists()
            composeRule.runOnIdle { controller.group = controller.group.copy(groupIdHex = "ab".repeat(32)) }
            composeRule.onNodeWithTag(LINKED_DEVICES_STATUS).assertDoesNotExist()
            composeRule.runOnIdle {
                otherGroupResult.complete(enabled.copy(activation = AccountDevicesActivationFfi.ELIGIBLE))
            }
            composeRule.onNodeWithTag(LINKED_DEVICES_STATUS).assertDoesNotExist()
        } finally {
            composeRule.runOnIdle { controller.onCleared() }
        }
    }

    /** Renders the real header with an already-enabled group and a normal description. */
    private fun captureLinkedDevicesHeader(
        look: ShotsLook,
        suffix: String,
        editable: Boolean = false,
    ) {
        composeRule.setThemedSurface(look, modifier = Modifier.width(360.dp).testTag(TAG)) {
            GroupDetailsHeader(
                title = "Weekend hikers",
                subtitle = "8 members",
                description = "Trail plans and photos.",
                seed = "stable-screenshot-seed",
                pictureUrl = null,
                archived = false,
                onEdit = if (editable) ({}) else null,
                accountDevicesActivation = AccountDevicesActivationFfi.ALREADY_ENABLED,
            )
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val label = context.getString(R.string.group_account_devices_enabled)
        composeRule.onNodeWithTag(LINKED_DEVICES_STATUS).assert(hasText(label)).assertIsDisplayed()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/group_details_linked_devices_$suffix.png")
    }

    @Test fun editableGroupDetailsHeaderLight() {
        render(darkTheme = false, editable = true)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/group_details_header_editable_light.png")
    }

    @Test fun emptyDescriptionGroupDetailsHeaderLight() {
        render(darkTheme = false, description = "", onAddDescription = {})
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/group_details_header_empty_description_light.png")
    }

    /** The public-key capsule retains the complete native copy value behind its shortened visual. */
    @Test fun directDetailsPublicKeyCopiesTheCompleteIdentity() {
        val publicKey = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        render(darkTheme = true, description = publicKey, descriptionCopyValue = publicKey)
        composeRule.onNodeWithTag("chat_info.copy_public_key").assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/direct_details_copy_header_dark.png")
        composeRule.onNodeWithTag("chat_info.copy_public_key").performClick()
        val expandedKey = composeRule.onNodeWithTag("chat_info.full_public_key", useUnmergedTree = true)
        val layout = mutableListOf<TextLayoutResult>()
        expandedKey.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        assertTrue("The full key should fit within three lines", layout.single().lineCount <= 3)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/direct_details_expanded_key_dark.png")
        val clipboard =
            ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        assertEquals(
            publicKey,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
    }

    /** Long group descriptions remain available at large text and right-to-left layout. */
    @Test
    @Config(qualifiers = "ar-rSA-w360dp-h780dp-mdpi")
    fun groupDetailsHeaderLargeTextRtl() {
        render(darkTheme = false, fontScale = 2f, description = "Trail plans, accessible meeting points and photos.")
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/group_details_header_large_rtl.png")
    }

    @Test fun editableNameIsAnAccessibleMinimumTouchTarget() {
        var editRequested = false
        render(darkTheme = false, editable = true, onEdit = { editRequested = true })
        composeRule
            .onNode(hasText("Weekend hikers") and hasClickAction())
            .assertHasClickAction()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertTrue(editRequested)
    }

    @Test fun readOnlyNameHasNoEditAction() {
        render(darkTheme = false)
        composeRule.onNodeWithText("Weekend hikers").assert(hasClickAction().not())
    }

    @Test fun mutationInFlightKeepsTheEditTargetDisabled() {
        render(darkTheme = false, editable = true, editEnabled = false)
        composeRule.onNodeWithText("Weekend hikers").assertIsNotEnabled()
    }

    @Test fun addDescriptionUsesSubduedContentColor() {
        var expectedColor = Color.Unspecified
        composeRule.setThemedContent {
            expectedColor = MaterialTheme.colorScheme.onSurfaceVariant
            GroupDetailsHeader(
                title = "Weekend hikers",
                subtitle = "8 members",
                description = "",
                seed = "stable-screenshot-seed",
                pictureUrl = null,
                archived = false,
                onAddDescription = {},
            )
        }

        val textLayouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText("Add group description", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
                action(textLayouts)
            }
        assertEquals(
            expectedColor,
            textLayouts
                .single()
                .layoutInput.style.color,
        )
    }

    @Test fun encryptedOnlyAvatarOpensTheViewer() {
        val picture = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).asImageBitmap()
        composeRule.setThemedContent(ShotsLook.Dark) {
            GroupDetailsHeader(
                title = "Weekend hikers",
                subtitle = "8 members",
                description = "",
                seed = "stable-screenshot-seed",
                pictureUrl = null,
                picture = picture,
                archived = false,
            )
        }
        composeRule.onNode(hasClickAction()).performClick()
        composeRule.onNodeWithContentDescription("Close").assertExists()
    }

    private fun render(
        darkTheme: Boolean,
        editable: Boolean = false,
        editEnabled: Boolean = true,
        onEdit: () -> Unit = {},
        description: String = "Trail plans and photos.",
        onAddDescription: (() -> Unit)? = null,
        fontScale: Float = 1f,
        descriptionCopyValue: String? = null,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme, fontScale = fontScale) {
                Surface(
                    modifier = Modifier.width(360.dp).testTag(TAG),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    GroupDetailsHeader(
                        title = "Weekend hikers",
                        subtitle = "8 members",
                        description = description,
                        seed = "stable-screenshot-seed",
                        pictureUrl = null,
                        archived = false,
                        onEdit = onEdit.takeIf { editable },
                        editEnabled = editEnabled,
                        onAddDescription = onAddDescription,
                        descriptionCopyValue = descriptionCopyValue,
                    )
                }
            }
        }
    }

    private companion object {
        const val TAG = "group-details-header"
        const val LINKED_DEVICES_STATUS = "chat_info.linked_devices_enabled"
    }
}
