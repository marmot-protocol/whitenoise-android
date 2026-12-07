package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.profile.ProfileImageTarget
import dev.ipf.whitenoise.android.ui.profile.profileImageFailureOperation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorPresentationTest {
    /** A duplicate account has actionable copy and an expected, redacted diagnostic. */
    @Test
    fun amberDuplicateIdentityUsesExpectedErrorPresentation() {
        val secret = "nsec1" + "q".repeat(60)
        val duplicate = MarmotKitException.DuplicateIdentity("account $secret")
        val presentation =
            privacySafeErrorPresentation(
                operationCode = "AMBER_SIGN_IN",
                throwable = duplicate,
                message = amberSignInFailureDetail(duplicate),
                appVersion = "test",
                androidVersion = "test",
                occurredAtUtc = "2026-09-30T00:00:00Z",
            )

        assertEquals(AppText.Resource(R.string.amber_identity_already_added), presentation.message)
        assertTrue(presentation.report.contains("error=ALREADY_EXISTS"))
        assertTrue(presentation.report.contains("marmot=DuplicateIdentity"))
        assertFalse(presentation.report.contains(secret))
    }

    /** An unrelated signer failure keeps the generic visible retry detail. */
    @Test
    fun unrelatedAmberFailureKeepsGenericErrorPresentation() {
        val failure = MarmotKitException.ExternalSignerUnavailable("private account")
        val presentation =
            privacySafeErrorPresentation(
                operationCode = "AMBER_SIGN_IN",
                throwable = failure,
                message = amberSignInFailureDetail(failure),
                appVersion = "test",
                androidVersion = "test",
                occurredAtUtc = "2026-09-30T00:00:00Z",
            )

        assertEquals(AppText.Resource(R.string.error_try_again), presentation.message)
        assertTrue(presentation.report.contains("operation=AMBER_SIGN_IN"))
        assertFalse(presentation.report.contains("private account"))
    }

    @Test
    fun conversationNoticeMatchesOnlyItsOriginatingAccountAndGroup() {
        val notice =
            TransientNotice(
                id = 1L,
                title = AppText.Plain("Admin removed"),
                conversation = ConversationNoticeDestination("account-a", "A1B2"),
            )

        assertTrue(notice.isForConversation("account-a", "a1b2"))
        assertFalse(notice.isForConversation("account-a", "group-b"))
        assertFalse(notice.isForConversation("account-b", "a1b2"))
    }

    @Test
    fun globalNoticeNeverMatchesAConversation() {
        val notice = TransientNotice(id = 1L, title = AppText.Plain("Saved"))

        assertFalse(notice.isForConversation("account-a", "group-a"))
    }

    @Test
    fun presentationSeparatesLocalizedCopyFromDiagnostics() {
        val secret = "nsec1" + "q".repeat(60)
        val presentation =
            privacySafeErrorPresentation(
                operationCode = "group admin update",
                throwable = IllegalStateException("failed with $secret"),
                message = AppText.Plain("Couldn\'t update admin. Try again."),
                appVersion = "test",
                androidVersion = "test",
                occurredAtUtc = "2026-08-10T12:00:00Z",
            )

        assertTrue(presentation.message is AppText.Plain)
        assertTrue(presentation.report.contains("operation=GROUP_ADMIN_UPDATE"))
        assertFalse(presentation.report.contains(secret))
        assertFalse(presentation.report.contains("failed with"))
        assertFalse((presentation.message as AppText.Plain).value.contains("IllegalStateException"))
    }

    /** Profile image failures name their own operation and still produce a bounded, redacted report. */
    @Test
    fun profileImageOperationsProduceBoundedReport() {
        val secret = "nsec1" + "q".repeat(60)
        val failure = java.io.IOException("failed with $secret at https://user:pass@example.test")
        val profileOperations =
            listOf(
                profileImageFailureOperation(ProfileImageTarget.Picture, prepared = false),
                profileImageFailureOperation(ProfileImageTarget.Picture, prepared = true),
                profileImageFailureOperation(ProfileImageTarget.Banner, prepared = false),
                profileImageFailureOperation(ProfileImageTarget.Banner, prepared = true),
            )
        assertEquals(
            listOf("PROFILE_IMAGE_PREPARE", "PROFILE_IMAGE_UPLOAD", "PROFILE_BANNER_PREPARE", "PROFILE_BANNER_UPLOAD"),
            profileOperations,
        )
        profileOperations.forEach { operationCode -> assertBoundedReport(operationCode, failure, secret) }
    }

    private fun assertBoundedReport(
        operationCode: String,
        failure: Throwable,
        secret: String,
    ) {
        val presentation =
            privacySafeErrorPresentation(
                operationCode = operationCode,
                throwable = failure,
                appVersion = "test",
                androidVersion = "test",
                occurredAtUtc = "2026-08-15T12:00:00Z",
            )
        assertTrue(presentation.report.contains("operation=$operationCode"))
        assertTrue(presentation.report.isNotBlank())
        assertTrue(presentation.report.length <= 600)
        assertFalse(presentation.report.contains(secret))
        assertFalse(presentation.report.contains("user:pass"))
    }
}
