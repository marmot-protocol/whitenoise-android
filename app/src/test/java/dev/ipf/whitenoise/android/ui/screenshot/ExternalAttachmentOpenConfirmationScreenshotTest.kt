package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.media.EXTERNAL_OPEN_REMEMBER_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.ExternalAttachmentOpenDialog
import dev.ipf.whitenoise.android.ui.conversation.media.ExternalAttachmentOpenPrompt
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual baselines for the non-installable external attachment open confirmation dialog. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ExternalAttachmentOpenConfirmationScreenshotTest : ShotsComposeTest() {
    /** Light theme confirmation dialog naming a verified PDF document and its MIME type. */
    @Test
    fun externalAttachmentOpenConfirmLight() {
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                ExternalAttachmentOpenDialog(
                    ownerKey = "report.pdf",
                    prompt =
                        ExternalAttachmentOpenPrompt(
                            fileName = "report.pdf",
                            verifiedMime = "application/pdf",
                            categoryLabelRes = R.string.attachment_type_pdf_description,
                            canRemember = true,
                        ),
                    onConfirm = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG).assertIsDisplayed().assertIsOff()
        composeRule.onNode(isDialog()).captureRoboImage(
            "src/test/snapshots/external_attachment_open_confirm_light.png",
        )
    }

    /** AMOLED dark, RTL, 2x font scale dialog with a long Office document name and verified MIME type. */
    @Test
    fun externalAttachmentOpenConfirmAmoledLargeRtl() {
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f, rtl = true) {
                ExternalAttachmentOpenDialog(
                    ownerKey = "quarterly-budget.docx",
                    prompt =
                        ExternalAttachmentOpenPrompt(
                            fileName = "quarterly-budget-2026.docx",
                            verifiedMime =
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                            categoryLabelRes = R.string.attachment_type_document,
                            canRemember = true,
                        ),
                    onConfirm = {},
                    onDismiss = {},
                )
            }
        }
        composeRule
            .onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG)
            .performScrollTo()
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG).assertIsOn()
        composeRule.waitForIdle()
        composeRule.onNode(isDialog()).captureRoboImage(
            "src/test/snapshots/external_attachment_open_confirm_amoled_large_rtl.png",
        )
    }
}
