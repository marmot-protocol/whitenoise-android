package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.ImageUploadPreparationException
import dev.ipf.whitenoise.android.state.AppText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GroupImageFailureDetailTest {
    /** An SVG rejected at preparation keeps its format-specific copy even inside an upload failure. */
    @Test fun rejectedSvgHasFormatSpecificCopyEvenWhenUploadStageWrapsIt() {
        assertEquals(
            AppText.Resource(R.string.group_svg_rejected_detail),
            groupImageFailureDetail(
                GroupAvatarUploadFailure(
                    GroupAvatarUploadStage.Prepare,
                    3L,
                    ImageUploadPreparationException.UnsupportedSvg,
                ),
            ),
        )
    }

    /** A refused upload destination explains the restriction, never the photo, with no private detail. */
    @Test fun uploadDestinationRefusalHasFixedRestrictionCopy() {
        assertEquals(
            AppText.Resource(R.string.group_image_destination_refused_detail),
            groupImageFailureDetail(
                GroupAvatarUploadFailure(
                    GroupAvatarUploadStage.Upload,
                    3L,
                    MarmotKitException.InvalidMediaReference(
                        "unsafe Blossom URL: https://private.invalid/?auth=secret",
                    ),
                ),
            ),
        )
    }

    /** A media-reference error outside the upload stage keeps the generic retry copy. */
    @Test fun mediaReferenceErrorsOutsideUploadKeepExistingCopy() {
        GroupAvatarUploadStage.entries.filter { it != GroupAvatarUploadStage.Upload }.forEach { stage ->
            assertEquals(
                AppText.Resource(R.string.error_try_again),
                groupImageFailureDetail(
                    GroupAvatarUploadFailure(stage, 3L, MarmotKitException.InvalidMediaReference("private detail")),
                ),
            )
        }
        assertEquals(
            AppText.Resource(R.string.error_try_again),
            groupImageFailureDetail(MarmotKitException.InvalidMediaReference("private detail")),
        )
        assertEquals(
            AppText.Resource(R.string.error_try_again),
            groupImageFailureDetail(
                GroupAvatarUploadFailure(GroupAvatarUploadStage.Upload, 3L, IllegalStateException()),
            ),
        )
    }

    /**
     * A descriptor/integrity failure is MDK `BlobStore`, which crosses the FFI as `Runtime` at the pinned
     * MarmotKit, so it keeps generic copy rather than the destination-restriction explanation.
     */
    @Test fun uploadIntegrityFailureIsNotReportedAsUnsafeDestination() {
        assertEquals(
            AppText.Resource(R.string.error_try_again),
            groupImageFailureDetail(
                GroupAvatarUploadFailure(
                    GroupAvatarUploadStage.Upload,
                    3L,
                    MarmotKitException.Runtime("upload descriptor hash mismatch"),
                ),
            ),
        )
    }

    /** The refusal copy follows the error type alone, so a reworded MDK detail cannot hide it (#2899). */
    @Test fun uploadDestinationRefusalDoesNotDependOnDetailWording() {
        listOf("", "reworded destination policy rejection").forEach { detail ->
            assertEquals(
                AppText.Resource(R.string.group_image_destination_refused_detail),
                groupImageFailureDetail(
                    GroupAvatarUploadFailure(
                        GroupAvatarUploadStage.Upload,
                        3L,
                        MarmotKitException.InvalidMediaReference(detail),
                    ),
                ),
            )
        }
    }

    /** Unrelated failures keep the generic retry copy. */
    @Test fun otherFailuresKeepExistingCopy() {
        assertEquals(
            AppText.Resource(R.string.error_try_again),
            groupImageFailureDetail(IllegalStateException("private detail")),
        )
    }

    @Test fun aSafeUploadUrlIsPublishedAsGiven() {
        assertEquals(
            "https://blossom.example/abc.jpg",
            safeAvatarUploadUrl("  https://blossom.example/abc.jpg  "),
        )
    }

    @Test fun anUnsafeUploadUrlIsRejectedRatherThanPublished() {
        // The upload answer becomes a permanently public URL, so anything the
        // sanitizer rejects must fail the publish instead of falling back.
        listOf(
            "http://blossom.example/abc.jpg",
            "https://user:pass@blossom.example/abc.jpg",
            "https://localhost/abc.jpg",
            "https://127.0.0.1/abc.jpg",
            "not a url",
            "",
        ).forEach { uploaded ->
            assertThrows(IllegalStateException::class.java) { safeAvatarUploadUrl(uploaded) }
        }
    }

    @Test fun newGroupUsesGeneratedDraftForPreviewAndInitialEncryptedImage() {
        val source = source("ui/chats/newchat/NewGroupSetupScreen.kt").readText()
        assertTrue("new-group image chooser must expose emoji generation", "onPickEmoji =" in source)
        assertTrue(
            "generated bytes must become the previewed draft",
            Regex("""onApply = \{ (\w+) ->[\s\S]*?imageDraft = \1\b""").containsMatchIn(source),
        )
        assertTrue(
            "the same draft must be captured into the submission",
            "captureNewGroupSubmission(draft, submittedMembers, imageDraft, submittedRetention)" in source,
        )
        val submission = source("ui/chats/newchat/NewGroupSubmission.kt").readText()
        assertTrue(
            "the same draft must reach the existing MDK image contract",
            "image?.initialGroupImage()" in submission,
        )
    }

    @Test fun groupInfoUsesExistingEncryptedImageMutation() {
        val source = source("ui/group/GroupEditScreen.kt").readText()
        assertTrue("group-info image chooser must expose emoji generation", "onPickEmoji =" in source)
        assertTrue(
            "generated bytes must use the existing image mutation",
            "onApply = { draft -> updateImage { draft } }" in source,
        )
        assertTrue(
            "the controller remains authoritative for image writes",
            "controller.updateGroupImage(change)" in source,
        )
    }

    private fun source(relativePath: String): File =
        listOf(
            File("app/src/main/java/dev/ipf/whitenoise/android/$relativePath"),
            File("src/main/java/dev/ipf/whitenoise/android/$relativePath"),
        ).firstOrNull(File::isFile) ?: error("Missing source: $relativePath")
}
