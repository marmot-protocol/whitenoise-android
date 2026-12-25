package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.ui.profile.ProfileImageTarget
import dev.ipf.whitenoise.android.ui.profile.profileImageFailureOperation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    /** An unanswered signer request can be retried. An unconfirmed peer key needs review before inviting. */
    @Test
    fun signerAndPeerKeyErrorsHaveDifferentRemedies() {
        val retry = AppText.Resource(R.string.error_try_again)
        val unanswered = MarmotKitException.ExternalSignerUnanswered("private account")
        assertEquals(AppText.Resource(R.string.remote_signer_error_timeout), failureDetail(unanswered, retry))
        val transitioning = MarmotKitException.GroupDisbanding("private group")
        assertEquals(AppText.Resource(R.string.toast_group_changing), failureDetail(transitioning, retry))
        val unconfirmed = MarmotKitException.PeerPqKeyUnconfirmed()
        assertEquals(AppText.Resource(R.string.peer_key_invite_blocked), failureDetail(unconfirmed, retry))
        val contactBlocked = AppText.Resource(R.string.peer_key_contact_blocked)
        assertEquals(contactBlocked, failureDetail(unconfirmed, contactBlocked))
    }

    /** A full disk replaces a bare retry, which cannot succeed, but never a caller's more specific detail. */
    @Test
    fun aFullDiskReplacesOnlyTheGenericRetryDetail() {
        val full = MarmotKitException.StorageFull("synthetic native reserve")
        val storageFull = AppText.Resource(R.string.error_storage_full)
        assertEquals(storageFull, failureDetail(full, AppText.Resource(R.string.error_try_again)))
        val specific = AppText.Resource(R.string.peer_key_contact_blocked)
        assertEquals(specific, failureDetail(full, specific))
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
    fun identicalTransientCopyStillProducesDistinctNoticeKeys() {
        val title = AppText.Plain("Saved")
        assertNotEquals(TransientNotice(id = 1L, title = title), TransientNotice(id = 2L, title = title))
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

    @Test
    fun migratedLegacyCallersProduceBoundedReport() {
        val secret = "nsec1" + "q".repeat(60)
        val failure = java.io.IOException("failed with $secret at https://user:pass@example.test")
        migratedOperationsBySource().forEach { (path, operationCodes) ->
            assertMigratedOperations(path, operationCodes, failure, secret)
        }
        assertProfileImageOperations(failure, secret)
    }

    /** The migrated failure operation codes each source file must present with the caught error. */
    private fun migratedOperationsBySource(): Map<String, List<String>> =
        mapOf(
            "ui/chats/newchat/NewGroupSetupScreen.kt" to listOf("NEW_GROUP_IMAGE_PREPARE"),
            "ui/group/GroupEditScreen.kt" to
                listOf("GROUP_IMAGE_PREPARE", "GROUP_AVATAR_UPDATE", "GROUP_IMAGE_UPLOAD"),
            "ui/profile/ProfileEditScreen.kt" to listOf("PROFILE_EDIT_LOAD"),
            "ui/conversation/media/MediaViewer.kt" to
                listOf("MEDIA_VIEWER_IMAGE_SHARE", "MEDIA_VIEWER_VIDEO_SHARE"),
            "ui/medialibrary/MediaLibraryVoiceTab.kt" to listOf("MEDIA_LIBRARY_VOICE_LOAD"),
            "ui/medialibrary/MediaLibraryFileSave.kt" to listOf("MEDIA_LIBRARY_FILE_OPEN"),
            "ui/medialibrary/LibraryFileShare.kt" to listOf("MEDIA_LIBRARY_FILE_SHARE"),
            "ui/medialibrary/MediaLibraryUrlTab.kt" to listOf("MEDIA_LIBRARY_URL_OPEN"),
        )

    private fun assertMigratedOperations(
        path: String,
        operationCodes: List<String>,
        failure: Throwable,
        secret: String,
    ) {
        val source = mainSource(path).motionOwnerSource()
        operationCodes.forEach { operationCode ->
            assertTrue("Missing migrated operation $operationCode in $path", operationCode in source)
            assertCausePreservingFailureHandler(source, path, operationCode)
            assertBoundedReport(operationCode, failure, secret)
        }
    }

    private fun assertProfileImageOperations(
        failure: Throwable,
        secret: String,
    ) {
        val profileOperations = profileImageOperations()
        assertEquals(
            listOf("PROFILE_IMAGE_PREPARE", "PROFILE_IMAGE_UPLOAD", "PROFILE_BANNER_PREPARE", "PROFILE_BANNER_UPLOAD"),
            profileOperations,
        )
        val profileSource = mainSource("ui/profile/ProfileEditScreen.kt").motionOwnerSource()
        val profileFailureCall =
            failurePresentationCalls(profileSource).single { call ->
                "operationCode = profileImageFailureOperation(target, prepared)" in call
            }
        assertTrue("throwable = error" in profileFailureCall)
        profileOperations.forEach { operationCode ->
            assertBoundedReport(operationCode, failure, secret)
        }
    }

    private fun profileImageOperations(): List<String> =
        listOf(
            profileImageFailureOperation(ProfileImageTarget.Picture, prepared = false),
            profileImageFailureOperation(ProfileImageTarget.Picture, prepared = true),
            profileImageFailureOperation(ProfileImageTarget.Banner, prepared = false),
            profileImageFailureOperation(ProfileImageTarget.Banner, prepared = true),
        )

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

    private fun mainSource(relativePath: String): File = mainSourceFile(relativePath)

    private fun assertCausePreservingFailureHandler(
        source: String,
        path: String,
        operationCode: String,
    ) {
        val call =
            failurePresentationCalls(source).firstOrNull { candidate ->
                operationCode in candidate && Regex("""(?:throwable\s*=\s*)?\berror\b""").containsMatchIn(candidate)
            }
        assertTrue("Handler for $operationCode in $path must present the caught error", call != null)
    }

    private fun failurePresentationCalls(source: String): List<String> =
        Regex("""\b(?:presentFailure|presentMediaLaunchFailure)\s*\(""")
            .findAll(source)
            .mapNotNull { match ->
                val openParen = source.indexOf('(', match.range.first)
                runCatching {
                    source.substring(match.range.first, openParen) +
                        source.kotlinBlockFrom(openParen, "failure presentation", '(', ')')
                }.getOrNull()
            }.toList()
}
