package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import dev.ipf.marmotkit.ReceivedMessageFfi
import dev.ipf.marmotkit.RuntimeMessageReceivedFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import dev.ipf.whitenoise.android.ui.mdDoc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticFormatterTest {
    /** A duplicate account is an expected conflict and never copies its native account value. */
    @Test
    fun duplicateIdentityReportIsClassifiedAndPrivate() {
        val secret = "private-account-id"
        val report =
            DiagnosticFormatter.errorReport(
                "AMBER_SIGN_IN",
                MarmotKitException.DuplicateIdentity(secret),
                DiagnosticFormatter.ErrorReportContext("test", "17", "now"),
            )
        assertTrue(report.contains("error=ALREADY_EXISTS"))
        assertTrue(report.contains("marmot=DuplicateIdentity"))
        assertFalse(report.contains(secret))
    }

    /** Copies only allowlisted busy subtypes, even when native errors contain private payloads. */
    @Test
    fun busyReportIdentifiesContentionWithoutCopyingNativeMessages() {
        val failures =
            listOf(
                MarmotKitException.AccountWorkerBusy() to "ACCOUNT_WORKER_BUSY",
                MarmotKitException.RuntimeBusy() to "RUNTIME_BUSY",
                MarmotKitException.AccountSessionBusy() to "ACCOUNT_SESSION_BUSY",
                MarmotKitException.StorageBusy("private database path") to "STORAGE_BUSY",
                MarmotKitException.GroupSendQueueFull("private group identifier") to "GROUP_SEND_QUEUE_FULL",
            )
        failures.forEach { (failure, subtype) ->
            val report =
                DiagnosticFormatter.errorReport(
                    "GROUP_INVITE_ACCEPT",
                    IllegalStateException("private wrapper", failure),
                    DiagnosticFormatter.ErrorReportContext("test", "17", "now"),
                )
            assertTrue(report.contains("error=RESOURCE_BUSY"))
            assertTrue(report.contains("detail=contention=$subtype"))
            assertFalse(report.contains("private"))
        }
    }

    /** Direct and wrapped disk-full failures retain their category without copying native or wrapper details. */
    @Test
    fun storageFullReportIsClassifiedAndPrivate() {
        val failure = MarmotKitException.StorageFull("private database path")
        listOf(failure, java.io.IOException("private wrapper", failure)).forEach { throwable ->
            val report =
                DiagnosticFormatter.errorReport(
                    "MESSAGE_SEND",
                    throwable,
                    DiagnosticFormatter.ErrorReportContext("test", "17", "now"),
                )
            assertTrue(report.contains("error=STORAGE_FULL"))
            assertTrue(report.contains("marmot=StorageFull"))
            assertFalse(report.contains("private"))
        }
    }

    /** A native follow-list limit is neither a transient connectivity problem nor an unexpected exception. */
    @Test
    fun followListLimitRemainsDistinctFromUnavailableLookup() {
        assertEquals("FOLLOW_LIST_TOO_LARGE", DiagnosticFormatter.errorCode(MarmotKitException.FollowListTooLarge()))
        assertEquals("CONNECTIVITY", DiagnosticFormatter.errorCode(MarmotKitException.FollowListUnavailable()))
    }

    /** Caller-selected details retain precedence over the automatic contention subtype. */
    @Test
    fun explicitTechnicalDetailTakesPrecedenceOverContention() {
        val report =
            DiagnosticFormatter.errorReport(
                "GROUP_INVITE_ACCEPT",
                MarmotKitException.AccountWorkerBusy(),
                DiagnosticFormatter.ErrorReportContext("test", "17", "now"),
                technicalDetail = "stage=LOCAL_CONFIRMATION",
            )
        assertTrue(report.contains("detail=stage=LOCAL_CONFIRMATION"))
        assertFalse(report.contains("contention="))
    }

    private val legacyShortHexIdentity =
        DiagnosticIdentityPresentation(
            accountLabel = { label, _ -> label },
            publicIdentity = IdentityFormatter::short,
        )

    /** Keeps message content out of summaries while retaining useful sender and projection metadata. */
    @Test
    fun describesMessagesAndGroupUpdates() {
        val message =
            MarmotEventFfi.MessageReceived(
                RuntimeMessageReceivedFfi(
                    accountIdHex = "alice-account",
                    accountLabel = "alice",
                    message =
                        ReceivedMessageFfi(
                            messageIdHex = "message",
                            groupIdHex = "group",
                            sender = "0123456789abcdef",
                            senderDisplayName = null,
                            plaintext = "hello",
                            contentTokens =
                                mdDoc(),
                            kind = 9uL,
                            tags = emptyList(),
                            sourceEpoch = 0uL,
                            retentionSeconds = null,
                            retentionExpiresAt = null,
                            recordedAt = 1_779_926_400uL,
                            receivedAt = 1_779_926_400uL,
                            sticker = null,
                        ),
                ),
            )
        val group =
            MarmotEventFfi.GroupStateUpdated(
                accountIdHex = "alice-account",
                accountLabel = "alice",
                groupIdHex = "fedcba9876543210",
            )
        val projection = emptyProjectionUpdate()

        assertEquals(
            "[alice] msg from 01234567...cdef kind=9 len=5",
            DiagnosticFormatter.describe(message, legacyShortHexIdentity),
        )
        assertEquals("[alice] group state fedcba98...3210", DiagnosticFormatter.describe(group, legacyShortHexIdentity))
        assertEquals(
            "[alice] projection aaaabbbb...dddd (0 messages)",
            DiagnosticFormatter.describe(projection, legacyShortHexIdentity),
        )
    }

    /** Superseded changes use the existing group diagnostic without exposing identifiers or payloads. */
    @Test
    fun supersededGroupChangeUsesPrivateGroupDiagnostic() {
        val event =
            MarmotEventFfi.GroupChangeSuperseded(
                accountIdHex = "private-account",
                accountLabel = "alice",
                groupIdHex = "private-group",
                commitIdHex = "private-commit",
                kind = "group_profile",
                outcome = "conflict",
                reason = "private-payload",
            )

        assertEquals("[alice] group event", DiagnosticFormatter.describe(event, legacyShortHexIdentity))
    }

    /** History-notice changes name only the account; the notices themselves stay in the runtime. */
    @Test
    fun historyNoticesChangedNamesOnlyTheAccount() {
        val event =
            MarmotEventFfi.HistoryNoticesChanged(
                accountIdHex = "private-account",
                accountLabel = "alice",
            )

        assertEquals("[alice] history notices changed", DiagnosticFormatter.describe(event, legacyShortHexIdentity))
    }

    /** Device-group changes name only the account; the device list and refresh state stay in the runtime. */
    @Test
    fun deviceGroupChangesNameOnlyTheAccount() {
        val devices = MarmotEventFfi.LinkedDevicesChanged(accountIdHex = "private-account", accountLabel = "alice")
        val overdue =
            MarmotEventFfi.KeyPackageRefreshOverdueChanged(accountIdHex = "private-account", accountLabel = "alice")

        assertEquals("[alice] linked devices changed", DiagnosticFormatter.describe(devices, legacyShortHexIdentity))
        assertEquals(
            "[alice] key package refresh overdue changed",
            DiagnosticFormatter.describe(overdue, legacyShortHexIdentity),
        )
    }

    /** Device-link, sign-in and recovery events describe only the account, never their re-read state. */
    @Test
    fun laterDeviceGroupEventsNameOnlyTheAccount() {
        val expected =
            mapOf(
                MarmotEventFfi.PeerPqKeyAlertsChanged("account-id", "alice") to "peer key alerts changed",
                MarmotEventFfi.UnrecognizedSignInsChanged("account-id", "alice") to "unrecognized sign-ins changed",
                MarmotEventFfi.CompromiseWarningChanged("account-id", "alice") to "compromise warning changed",
                MarmotEventFfi.DeviceLinkChanged("account-id", "alice") to "device link changed",
                MarmotEventFfi.DeviceLinkActivityChanged("account-id", "alice") to "device link activity changed",
                MarmotEventFfi.ChatHistoryImportsChanged("account-id", "alice") to "chat history imports changed",
                MarmotEventFfi.RecoveryStatusChanged("account-id", "alice") to "recovery status changed",
                MarmotEventFfi.DeviceUnlinked("account-id", "alice") to "device unlinked",
            )

        expected.forEach { (event, summary) ->
            assertEquals("[alice] $summary", DiagnosticFormatter.describe(event, legacyShortHexIdentity))
        }
    }

    /** Redacts secrets before truncation so long native errors cannot expose their sensitive prefix. */
    @Test
    fun accountErrorsScrubSecretsBeforeTruncating() {
        val secretHex = "a".repeat(64)
        val longHex = "b".repeat(128)
        val event =
            MarmotEventFfi.AccountError(
                accountIdHex = "alice-account",
                accountLabel = "alice",
                message =
                    "failed nsec1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq " +
                        "token=abc123 https://user:pass@example.test $secretHex $longHex " +
                        "while syncing a verbose diagnostics payload that should be truncated",
            )
        val described = DiagnosticFormatter.describe(event, legacyShortHexIdentity)

        assertTrue(described.startsWith("[alice] error: failed [redacted] token=[redacted] https://[redacted]@example.test"))
        assertTrue(described.endsWith("…"))
        assertFalse(described.contains("nsec1"))
        assertFalse(described.contains("abc123"))
        assertFalse(described.contains("user:pass"))
        assertFalse(described.contains(secretHex))
        assertFalse(described.contains(longHex))
    }

    @Test
    fun redactError_scrubsBearerAuthorizationHeader() {
        val jwtLike = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N"
        val message = "request failed: Authorization: Bearer $jwtLike while contacting relay"
        val redacted = DiagnosticFormatter.redactError(message)

        assertEquals("request failed: Authorization: Bearer [redacted] while contacting relay", redacted)
        assertFalse(redacted.contains(jwtLike))
    }

    @Test
    fun redactError_scrubsBearerHeaderCaseInsensitively() {
        val token = "abc.def.ghi"
        val message = "error: authorization: bearer $token end"
        val redacted = DiagnosticFormatter.redactError(message)

        assertEquals("error: Authorization: Bearer [redacted] end", redacted)
        assertFalse(redacted.contains(token))
    }

    @Test
    fun redactError_scrubsEmbeddedNsecSeparatedHexAndBase64Secrets() {
        val nsec = "nsec1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq"
        val separatedHex = "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99"
        val base64 = "YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXoxMjM0NTY3ODkw"
        val redacted = DiagnosticFormatter.redactError("failed key$nsec seed=$separatedHex blob=$base64")

        assertFalse(redacted.contains(nsec))
        assertFalse(redacted.contains(separatedHex))
        assertFalse(redacted.contains(base64))
        assertEquals("failed key[redacted] seed=[redacted] blob=[redacted]", redacted)
    }

    @Test
    fun redactError_scrubsBase64PaddingAtBoundaryAndEndOfString() {
        // Regression: the trailing \b after `={0,2}` let the engine backtrack to
        // zero `=` when the padding ended the string or was followed by
        // whitespace/punctuation, leaking the trailing `=`/`==`.
        val padded = "YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXoxMjM0NTY3ODk="
        val doublePadded = "YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXoxMjM0NTY3OA=="

        // End of string.
        assertEquals("token [redacted]", DiagnosticFormatter.redactError("token $padded"))
        // Followed by whitespace, then punctuation.
        assertEquals("a [redacted] b", DiagnosticFormatter.redactError("a $doublePadded b"))
        assertEquals("[redacted].", DiagnosticFormatter.redactError("$padded."))
    }

    @Test
    fun errorReportUsesStableCodesWithoutExceptionMessages() {
        val secret = "a".repeat(64)
        val failure =
            IllegalStateException(
                "wrapper",
                java.io.IOException("https://user:pass@example.test token=abc $secret"),
            )

        val report =
            DiagnosticFormatter.errorReport(
                operationCode = "message send",
                throwable = failure,
                context =
                    DiagnosticFormatter.ErrorReportContext(
                        appVersion = "1.2.3 (45)",
                        androidVersion = "16 (API 36)",
                        occurredAtUtc = "2026-08-10T12:00:00Z",
                    ),
            )

        assertTrue(report.contains("operation=MESSAGE_SEND"))
        assertTrue(report.contains("error=CONNECTIVITY"))
        assertFalse(report.contains("IllegalStateException"))
        assertFalse(report.contains("wrapper"))
        assertFalse(report.contains("user:pass"))
        assertFalse(report.contains(secret))
        assertFalse(report.contains("detail="))
        assertTrue(report.length <= 600)
    }

    @Test
    fun errorReportRedactsExplicitTechnicalDetail() {
        val identifier = "123e4567-e89b-42d3-a456-426614174000"
        val report =
            DiagnosticFormatter.errorReport(
                operationCode = "attachment open",
                throwable = IllegalStateException("failed for message $identifier"),
                context = DiagnosticFormatter.ErrorReportContext("dev", "test", "now"),
                technicalDetail = "message $identifier from https://user:pass@example.test token=abc",
            )

        assertFalse(report.contains(identifier))
        assertTrue(report.contains("message [redacted]"))
        assertFalse(report.contains("user:pass"))
        assertTrue(report.contains("token=[redacted]"))
    }

    @Test
    fun errorReportUsesTypedInternalMetadataBeforeGenericCauseCategory() {
        val failure =
            object : java.io.IOException("private provider failure"), DiagnosticErrorMetadata {
                override val diagnosticErrorCode: String = "IO"
                override val diagnosticTechnicalDetail: String = "stage=MEDIASTORE_INSERT"
            }

        val report =
            DiagnosticFormatter.errorReport(
                operationCode = "message attachment save",
                throwable = failure,
                context = DiagnosticFormatter.ErrorReportContext("dev", "test", "now"),
            )

        assertTrue(report.contains("error=IO"))
        assertTrue(report.contains("detail=stage=MEDIASTORE_INSERT"))
        assertFalse(report.contains("private provider failure"))
    }

    @Test
    fun errorReportTruncatesUnboundedDetails() {
        val report =
            DiagnosticFormatter.errorReport(
                operationCode = "very long operation ${"x".repeat(200)}",
                throwable = RuntimeException("failure ${"y".repeat(2_000)}"),
                context = DiagnosticFormatter.ErrorReportContext("dev", "test", "now"),
                technicalDetail = "bounded ${"z".repeat(2_000)}",
            )

        assertTrue(report.length <= 600)
        assertTrue(report.contains("operation=VERY_LONG_OPERATION_"))
    }

    /** The report names MarmotKit's error variant, so a field report tells engine failures apart without data. */
    @Test
    fun reportNamesTheMarmotVariantWithoutItsMessage() {
        val report =
            DiagnosticFormatter.errorReport(
                operationCode = "CHAT_LIST_LOAD",
                throwable =
                    IllegalStateException("wrapped", MarmotKitException.ChatWindowQuery("group=abc detail")),
                context = DiagnosticFormatter.ErrorReportContext("dev", "test", "now"),
            )

        assertTrue(report.contains("error=WINDOW_QUERY"))
        assertTrue(report.contains("marmot=ChatWindowQuery"))
        assertFalse(report.contains("group=abc"))
        assertNull(DiagnosticFormatter.marmotVariant(IllegalStateException("plain")))
        assertTrue(DiagnosticFormatter.isNotReady(MarmotKitException.ChatPresentationNotReady()))
        assertFalse(DiagnosticFormatter.isNotReady(MarmotKitException.ChatWindowQuery("x")))
    }

    /** Preserve typed failure categories without relying on the exception text or its private fields. */
    @Test
    fun typedMarmotFailuresUseStableCategories() {
        val cases =
            listOf(
                MarmotKitException.Publish("relay") to "CONNECTIVITY",
                MarmotKitException.RatchetTreeBlobUploadFailed() to "CONNECTIVITY",
                MarmotKitException.StorageBusy("locked") to "RESOURCE_BUSY",
                MarmotKitException.InvalidIdentity("bad") to "INVALID_INPUT",
                MarmotKitException.UnknownGroup("a".repeat(64)) to "NOT_FOUND",
                MarmotKitException.ExternalSignerRejected() to "CANCELLED",
                MarmotKitException.ExternalSignerUnanswered("account") to "TIMEOUT",
                MarmotKitException.PeerPqKeyUnconfirmed() to "PERMISSION_DENIED",
                MarmotKitException.GroupDisbanding("group") to "RESOURCE_BUSY",
                MarmotKitException.KeystoreUnavailable("locked") to "PLATFORM_UNAVAILABLE",
                MarmotKitException.Io("disk") to "IO",
                MarmotKitException.EncryptionFailed("cipher") to "CRYPTO_FAILURE",
                MarmotKitException.MediaAttachmentRejected(MediaAttachmentRejectionKindFfi.MALFORMED_FIELD, "x") to
                    "INVALID_INPUT",
                MarmotKitException.MediaUnfetchable("policy") to "PERMISSION_DENIED",
                MarmotKitException.MediaDownloadFailed("hash mismatch") to "IO",
                MarmotKitException.UserBlocked() to "PERMISSION_DENIED",
                MarmotKitException.BlockListUnavailable() to "PLATFORM_UNAVAILABLE",
                MarmotKitException.BlockPublicationUncertain() to "CONNECTIVITY",
                MarmotKitException.ConversationWindowNotReady() to "NOT_READY",
                MarmotKitException.ChatPresentationNotReady() to "NOT_READY",
                MarmotKitException.DirectConversationIndexNotReady() to "NOT_READY",
                MarmotKitException.ConversationWindowTimedOut() to "TIMEOUT",
                MarmotKitException.ConversationWindowClosed() to "WINDOW_CLOSED",
                MarmotKitException.ChatWindowStale() to "STALE_WINDOW",
                MarmotKitException.ConversationWindowQuery("closed") to "WINDOW_QUERY",
                MarmotKitException.ChatWindowQuery("no such view") to "WINDOW_QUERY",
                // MarmotKit 0.25.0 refusals whose names mention relays, which would otherwise read as connectivity.
                MarmotKitException.RelayWarningNotDismissible() to "INVALID_INPUT",
                MarmotKitException.StaleRelayRepairProposal() to "INVALID_INPUT",
            )

        cases.forEach { (failure, expected) ->
            assertEquals(expected, DiagnosticFormatter.errorCode(failure))
        }
    }

    /** An empty snapshot-refresh projection update for alice's group `aaaabbbbccccdddd`. */
    private fun emptyProjectionUpdate() =
        MarmotEventFfi.ProjectionUpdated(
            RuntimeProjectionUpdateFfi(
                accountIdHex = "alice-account",
                accountLabel = "alice",
                update =
                    TimelineProjectionUpdateFfi(
                        groupIdHex = "aaaabbbbccccdddd",
                        messages = emptyList(),
                        changes = emptyList(),
                        chatListRow = null,
                        chatListTrigger = ChatListUpdateTriggerFfi.SNAPSHOT_REFRESH,
                    ),
            ),
        )
}
