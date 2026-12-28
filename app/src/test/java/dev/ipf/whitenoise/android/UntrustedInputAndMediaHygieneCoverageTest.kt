package dev.ipf.whitenoise.android

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.core.AgentOperationProjector
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemBodyParser
import dev.ipf.whitenoise.android.core.agent.MAX_AGENT_APPROVAL_CHOICES
import dev.ipf.whitenoise.android.core.agent.MAX_AGENT_QUESTIONS
import dev.ipf.whitenoise.android.core.formatAgentOperationArguments
import dev.ipf.whitenoise.android.media.ImageSearchCache
import dev.ipf.whitenoise.android.media.ImageSearchResult
import dev.ipf.whitenoise.android.media.OutgoingMediaNames
import dev.ipf.whitenoise.android.media.stripJpegMetadata
import dev.ipf.whitenoise.android.ui.conversation.media.ANDROID_PACKAGE_MIME
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentOpenClassification
import dev.ipf.whitenoise.android.ui.conversation.media.classifyAttachmentOpen
import dev.ipf.whitenoise.android.ui.conversation.nostr.safeExcerpt
import dev.ipf.whitenoise.android.ui.conversation.nostr.safeField
import dev.ipf.whitenoise.android.ui.conversation.share.parseSharedContactFromText
import dev.ipf.whitenoise.android.ui.conversation.share.parseSingleVCard
import dev.ipf.whitenoise.android.ui.shouldConfirmMarkdownLink
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.color.ColorSpace
import java.awt.color.ICC_Profile

/**
 * Invariant gate for Issue #5055 untrusted-input, secret-surface, Play-build APK, cache-hygiene,
 * and JPEG metadata boundaries. Every assertion fails if its corresponding remediation is reverted.
 */
class UntrustedInputAndMediaHygieneCoverageTest {
    @Test
    fun markdownLinkSafetyClosesBoundarySingleLabelAndZeroWidthBypasses() {
        assertTrue(shouldConfirmMarkdownLink("https://apple.com_", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("_apple.com", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("-apple.com", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("apple.com-", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("https://apple.com1/login", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("https://localhost/admin", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("http\u200C://localhost", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("https\u200B://localhost", "https://evil.example"))
        val asciiPunctuation =
            (0x21..0x2F).map(Int::toChar) +
                (0x3A..0x40).map(Int::toChar) +
                (0x5B..0x60).map(Int::toChar) +
                (0x7B..0x7E).map(Int::toChar)
        asciiPunctuation.forEach { ch ->
            assertTrue(shouldConfirmMarkdownLink("${ch}apple.com", "https://evil.example"))
            assertTrue(shouldConfirmMarkdownLink("apple.com$ch", "https://evil.example"))
        }
        assertTrue(shouldConfirmMarkdownLink("Verify your device", "https://phish.example"))
        assertTrue(shouldConfirmMarkdownLink("Click here", "https://example.com"))
        assertTrue(shouldConfirmMarkdownLink("https://example.com/a", "https://example.com/b"))
        assertFalse(shouldConfirmMarkdownLink("https://example.com/a", "https://example.com/a"))
        assertFalse(shouldConfirmMarkdownLink("HTTPS://EXAMPLE.COM/Path", "https://example.com/Path"))
    }

    @Test
    fun kind1201AgentItemsSanitizeAllUntrustedTextAndCapArrays() {
        val readerBody = appModuleSource(AGENT_ITEM_READER).functionBody("read")
        assertTrue("AgentItemSanitizer.singleLine" in readerBody)
        assertTrue("AgentItemSanitizer.multiline" in readerBody)

        val parserSource = appModuleSource(AGENT_ITEM_BODY_PARSER)
        assertTrue("AgentItemSanitizer" in parserSource)

        val choices = JSONArray()
        repeat(MAX_AGENT_APPROVAL_CHOICES + 10) { i ->
            choices.put(JSONObject().put("id", "c$i").put("label", "Allow\u202E\u200B$i").put("effect", "allow"))
        }
        val approval =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "approval").put("body", JSONObject().put("choices", choices)),
            ) as AgentItemBody.Approval
        assertEquals(MAX_AGENT_APPROVAL_CHOICES, approval.choices.size)
        assertEquals("Allow0", approval.choices.first().label)

        val questions = JSONArray()
        repeat(MAX_AGENT_QUESTIONS + 5) { i ->
            questions.put(JSONObject().put("id", "q$i").put("text", "Prompt\u202E\n$i"))
        }
        val question =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "question").put("body", JSONObject().put("questions", questions)),
            ) as AgentItemBody.Question
        assertEquals(MAX_AGENT_QUESTIONS, question.questions.size)
        assertEquals("Prompt\n0", question.questions.first().text)

        val largeDiff = "+".repeat(20_000)
        val change = JSONObject().put("path", "a.kt").put("diff", largeDiff)
        val tool =
            AgentItemBodyParser.parse(
                JSONObject().put("type", "tool").put("body", JSONObject().put("changes", JSONArray().put(change))),
            ) as AgentItemBody.Tool
        assertEquals(largeDiff, tool.changes.single().diff)
    }

    @Test
    fun secretAgentQuestionInputRetainsSecureSurfaceHiddenMaskAndLifecycleClearing() {
        val cardBody = appModuleSource(AGENT_QUESTION_CARD).functionBody("AgentQuestionCard")
        val fieldBody = appModuleSource(AGENT_QUESTION_CARD).functionBody("AgentAskedTextField")
        assertTrue("if (mode.hasSecretTextInput) SecureSecretSurface()" in cardBody)
        assertTrue("TextObfuscationMode.Hidden" in fieldBody)

        val sendSource = appModuleSource(AGENT_QUESTION_SEND)
        val rememberBody = sendSource.functionBody("rememberQuestionFields")
        assertTrue("Lifecycle.Event.ON_STOP" in rememberBody)
        assertTrue("onDispose" in rememberBody)
        assertTrue("clearSecretText()" in sendSource)
    }

    @Test
    fun nostrTextSanitizerAndContactParsersStripUnsafeBidiAndControls() {
        val nostrSource = appModuleSource(NOSTR_EVENT_TEXT_SANITIZER)
        assertTrue(
            "fun String.sanitizedText(): String = ProfileSanitizer.stripUnsafeDisplayText(this).trim()" in nostrSource,
        )

        val poisoned = "Ada\u202E\u200B\u0007\uDB40\uDC01" + "\u0301".repeat(12)
        val expected = "Ada" + "\u0301".repeat(4)
        assertEquals(expected, poisoned.safeField())
        assertEquals("$expected\nline2", "$poisoned\nline2".safeExcerpt())

        val vcard = "BEGIN:VCARD\nVERSION:4.0\nFN:$poisoned\nTEL:+1 555 0100\nEND:VCARD\n"
        assertEquals(expected, parseSingleVCard(vcard.toByteArray())?.name)
        assertEquals(expected, parseSharedContactFromText("$poisoned\n+1 555 0100")?.name)
    }

    @Test
    fun playBuildsGateZipFileParsingBeforeApkValidation() {
        var archiveChecks = 0
        val result =
            classifyAttachmentOpen(
                mediaType = ANDROID_PACKAGE_MIME,
                fileName = "untrusted.apk",
                selfUpdateEnabled = false,
                isValidAndroidPackage = {
                    archiveChecks += 1
                    true
                },
            )
        assertEquals(AttachmentOpenClassification.UnsupportedAndroidPackage, result)
        assertEquals(0, archiveChecks)

        val openBody = appModuleSource(ATTACHMENT_EXTERNAL_OPEN).functionBody("openAttachmentExternally")
        val selfUpdateGateIndex = openBody.indexOf("!selfUpdateEnabled")
        val archiveCheckIndex = openBody.indexOf("isValidAndroidPackage(")
        assertTrue("Play selfUpdateEnabled gate missing", selfUpdateGateIndex >= 0)
        assertTrue("Archive check call missing", archiveCheckIndex > selfUpdateGateIndex)
    }

    @Test
    fun outgoingMediaFilenamesImageSearchCacheAndJpegMetadataStayHardened() {
        val recompressBody =
            appModuleSource(CONVERSATION_ATTACHMENT_READER).functionBody("readRecompressedImageAttachment")
        assertTrue("safeRecompressedJpegFileName" in recompressBody)
        assertEquals("photo.jpg", OutgoingMediaNames.safeRecompressedJpegFileName("../../\u202E\nphoto.png"))

        val appStateSource = appModuleSource(APP_STATE)
        assertTrue("clearProcessImageCaches()" in appStateSource.functionBody("clearCrossAccountCaches"))
        assertTrue("ImageSearchCache.shared.clear()" in appStateSource.functionBody("clearSignedOutAccountMemory"))
        val residueSource = appModuleSource(ACCOUNT_RESIDUE_CLEANUP)
        assertTrue("ImageSearchCache.shared.clear()" in residueSource.functionBody("clearProcessImageCaches"))
        assertTrue("ImageSearchCache.shared.clear()" in residueSource.functionBody("clearSignedOutAccountResidue"))
        assertTrue("ImageSearchCache.shared.clear()" in residueSource.functionBody("clearWipedAccountResidue"))

        val sample =
            listOf(
                ImageSearchResult(
                    imageUrl = "https://example.com/1.png",
                    thumbnailUrl = "https://example.com/1t.png",
                    sourceHost = "example.com",
                    dimensionsLabel = null,
                    title = "One",
                ),
            )
        val cache = ImageSearchCache(nowMillis = { 1_000L })
        cache.put("account-a-query", sample)
        cache.clear()
        assertNull(cache.get("account-a-query"))

        val scan = byteArrayOf(0x11, 0x22, 0xff.toByte(), 0xd9.toByte())
        val standardJfif = "JFIF\u0000".encodeToByteArray() + byteArrayOf(1, 1, 0, 0, 1, 0, 1, 0, 0)
        val realIcc = ICC_Profile.getInstance(ColorSpace.CS_sRGB).data
        val validIcc = "ICC_PROFILE\u0000\u0001\u0001".encodeToByteArray() + realIcc
        val validAdobe = "Adobe".encodeToByteArray() + byteArrayOf(0, 100, 0, 0, 0, 0, 1)
        val jpeg =
            byteArrayOf(0xff.toByte(), 0xd8.toByte()) +
                jpegSegment(0xe0, standardJfif) +
                jpegSegment(0xe2, validIcc) +
                jpegSegment(0xe2, "MPF\u0000app2-mpf".encodeToByteArray()) +
                jpegSegment(0xeb, "APP11-C2PA".encodeToByteArray()) +
                jpegSegment(0xee, validAdobe) +
                jpegSegment(0xef, "APP15-VENDOR".encodeToByteArray()) +
                jpegSegment(0xda, byteArrayOf(0, 1, 2, 3)) +
                scan
        val stripped = requireNotNull(stripJpegMetadata(jpeg))
        val ascii = String(stripped, Charsets.ISO_8859_1)
        assertTrue("JFIF" in ascii)
        assertTrue("acsp" in ascii)
        assertTrue("Adobe" in ascii)
        assertFalse("app2-mpf" in ascii)
        assertFalse("APP11-C2PA" in ascii)
        assertFalse("APP15-VENDOR" in ascii)

        val invalidIccJpeg =
            byteArrayOf(0xff.toByte(), 0xd8.toByte()) +
                jpegSegment(0xe2, "ICC_PROFILE\u0000\u0001\u0001not-an-icc".encodeToByteArray()) +
                jpegSegment(0xda, byteArrayOf(0, 1, 2, 3)) +
                scan
        val strippedInvalidIcc = requireNotNull(stripJpegMetadata(invalidIccJpeg))
        assertFalse("not-an-icc" in String(strippedInvalidIcc, Charsets.ISO_8859_1))
    }

    /** Legacy agent operation projection strips BiDi/control characters and bounds every displayed field (#5136). */
    @Test fun agentOperationProjectorSanitizesAndBoundsUntrustedFields() {
        val bidi = "\u202E"
        val record =
            AppMessageRecordFfi(
                invalidated = false,
                messageIdHex = "aa".repeat(32),
                direction = "received",
                groupIdHex = "11".repeat(32),
                sender = "bb".repeat(32),
                plaintext =
                    """{"event_type":"tool${bidi}call","name":"run${bidi}cmd","status":"ok\u0007",""" +
                        """"preview":"pre\u200Bview","text":"body${bidi}text",""" +
                        """"details":{"args":{"cmd":"echo ${bidi}hi"}}}""",
                contentTokens = EMPTY_MARKDOWN_DOCUMENT,
                kind = 1202uL,
                tags = emptyList(),
                sourceEpoch = null,
                retentionSeconds = null,
                retentionExpiresAt = null,
                recordedAt = 1uL,
                receivedAt = 1uL,
                sticker = null,
            )
        val projected = requireNotNull(AgentOperationProjector.project(record))
        listOfNotNull(
            projected.eventType,
            projected.name,
            projected.status,
            projected.preview,
            projected.text,
            projected.argumentsJson,
            projected.argumentsJson?.let(::formatAgentOperationArguments),
        ).forEach { field ->
            assertFalse("BiDi override must be stripped: $field", '\u202E' in field)
            assertFalse("control characters must be stripped: $field", '\u0007' in field)
            assertFalse("zero-width characters must be stripped: $field", '\u200B' in field)
        }
        assertEquals("toolcall", projected.eventType)
        assertEquals("runcmd", projected.name)
        assertEquals("ok", projected.status)
        assertEquals("preview", projected.preview)
        assertEquals("bodytext", projected.text)
    }

    /** Legacy agent rows, reaction details, delete prompts, and widgets scope lookups to the exact account (#5136). */
    @Test fun conversationDetailAndWidgetSurfacesScopeLookupsToExactAccount() {
        val agentRow = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/AgentOperationRow.kt")
        assertTrue("appState.displayNameForAccount(accountRef, record.sender)" in agentRow)
        assertTrue("conversationSenderAvatarUrl(record.sender, controller, appState)" in agentRow)
        val senderAvatar =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageSenderInlinePhoto.kt",
            )
        assertTrue("val account = controller.boundAccountRef" in senderAvatar)
        assertTrue("if (account != appState.activeAccountRef) return null" in senderAvatar)
        assertTrue("appState.contactAvatarSource(sender, account)" in senderAvatar)
        assertTrue("accountRef = controller.boundAccountRef" in senderAvatar)

        val reactionHost =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/reactions/CompleteReactionDetailsSheet.kt",
            )
        assertTrue("viewerAccountRef = controller.conversationAccountRef," in reactionHost)
        val reactions =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/reactions/Reactions.kt")
        assertTrue("appState.displayNameForAccount(accountRef, participant.sender)" in reactions)
        assertTrue("appState.contactAvatarSource(participant.sender, accountRef = accountRef)" in reactions)

        val overlays =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleOverlays.kt",
            )
        assertTrue("appState.displayNameForAccount(controller.conversationAccountRef, record.sender)" in overlays)

        val widgetProvider =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/widget/ConversationWidgetProvider.kt")
        assertFalse("\"\${row.account}:" in widgetProvider)
        assertTrue("IdentityFormatter::isNostrIdentityFallback" in widgetProvider)

        val widgetConfig =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/widget/ConversationWidgetConfigureActivity.kt")
        assertTrue("IdentityFormatter::isNostrIdentityFallback" in widgetConfig)

        val widgetSignal =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/widget/WidgetRefreshSignal.kt")
        assertTrue("warmProfilePresentationsBlocking" in widgetSignal)
        assertTrue("chatMemberNameCached" in widgetSignal)

        val agentDetails =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentActivityDetails.kt")
        assertTrue("formatAgentToolInputJson(input)" in agentDetails)

        val shell = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/navigation/MainShell.kt")
        assertTrue(
            "contentKey = { content -> content?.let { it.accountRef to it.chat.id } ?: MAIN_SHELL_ROUTE_KEY }" in shell,
        )
        val screen =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt")
        assertTrue(
            "val attachmentRouteStates = rememberAttachmentRouteStates(attachmentOrigin, composerGate)" in screen,
        )
    }

    private fun jpegSegment(
        marker: Int,
        payload: ByteArray,
    ): ByteArray {
        val length = payload.size + 2
        return byteArrayOf(
            0xff.toByte(),
            marker.toByte(),
            ((length ushr 8) and 0xff).toByte(),
            (length and 0xff).toByte(),
        ) + payload
    }

    private companion object {
        const val AGENT_ITEM_READER = "src/main/java/dev/ipf/whitenoise/android/core/agent/AgentItemReader.kt"
        const val AGENT_ITEM_BODY_PARSER = "src/main/java/dev/ipf/whitenoise/android/core/agent/AgentItemBodyParser.kt"
        const val AGENT_QUESTION_CARD =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentQuestionCard.kt"
        const val AGENT_QUESTION_SEND =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentQuestionSend.kt"
        const val NOSTR_EVENT_TEXT_SANITIZER =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/nostr/NostrEventTextSanitizer.kt"
        const val ATTACHMENT_EXTERNAL_OPEN =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/AttachmentExternalOpen.kt"
        const val CONVERSATION_ATTACHMENT_READER =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationAttachmentReader.kt"
        const val APP_STATE = "src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"
        const val ACCOUNT_RESIDUE_CLEANUP = "src/main/java/dev/ipf/whitenoise/android/state/AccountResidueCleanup.kt"
    }
}
