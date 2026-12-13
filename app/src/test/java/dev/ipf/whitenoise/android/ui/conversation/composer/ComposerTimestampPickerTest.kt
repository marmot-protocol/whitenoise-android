package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownTimestampStyleFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DateTimeDisplay
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.code
import dev.ipf.whitenoise.android.ui.markdownTimestampToken
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
class ComposerTimestampPickerTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun resolvesAcrossTimezonesIncludingHalfHourOffset() {
        val date = LocalDate.of(2026, 6, 15)
        val utc = resolveComposerTimestamp(date, 12, 0, ZoneId.of("UTC"), Locale.US)
        val newYork = resolveComposerTimestamp(date, 8, 0, ZoneId.of("America/New_York"), Locale.US)
        val tokyo = resolveComposerTimestamp(date, 21, 0, ZoneId.of("Asia/Tokyo"), Locale.US)
        val kolkata = resolveComposerTimestamp(date, 17, 30, ZoneId.of("Asia/Kolkata"), Locale.US)

        assertEquals(utc.epochSeconds, newYork.epochSeconds)
        assertEquals(utc.epochSeconds, tokyo.epochSeconds)
        assertEquals(utc.epochSeconds, kolkata.epochSeconds)
        assertFalse(utc.dstAdjusted)
        assertTrue(newYork.zoneDisplayLabel.contains("America/New_York"))
    }

    @Test
    fun handlesSpringForwardDstGapAndFallBackDstOverlap() {
        val ny = ZoneId.of("America/New_York")
        // 2026-03-08 02:00 springs forward to 03:00 EDT in America/New_York.
        val gap = resolveComposerTimestamp(LocalDate.of(2026, 3, 8), 2, 30, ny, Locale.US)
        assertTrue(gap.dstAdjusted)
        assertEquals(3, gap.zonedDateTime.hour)
        assertEquals(30, gap.zonedDateTime.minute)
        assertEquals("-04:00", gap.zonedDateTime.offset.id)

        // 2026-11-01 02:00 falls back to 01:00 EST in America/New_York.
        val overlapDefault = resolveComposerTimestamp(LocalDate.of(2026, 11, 1), 1, 30, ny, Locale.US)
        assertFalse(overlapDefault.dstAdjusted)
        assertEquals(1, overlapDefault.zonedDateTime.hour)
        assertEquals(30, overlapDefault.zonedDateTime.minute)
        assertEquals("-04:00", overlapDefault.zonedDateTime.offset.id)
        assertEquals(2, overlapDefault.overlapOptions.size)

        val overlapSecond =
            resolveComposerTimestamp(
                date = LocalDate.of(2026, 11, 1),
                hour = 1,
                minute = 30,
                zoneId = ny,
                locale = Locale.US,
                preferredOffset = ZoneOffset.ofHours(-5),
            )
        assertEquals("-05:00", overlapSecond.zonedDateTime.offset.id)
        assertEquals(overlapDefault.epochSeconds + 3_600L, overlapSecond.epochSeconds)
    }

    @Test
    fun sameSentInstantRendersAccuratelyOnTwoDifferentlyConfiguredDevices() {
        val resolved =
            resolveComposerTimestamp(
                date = LocalDate.of(2026, 7, 4),
                hour = 14,
                minute = 30,
                zoneId = ZoneId.of("America/New_York"),
                locale = Locale.US,
            )
        val token = markdownTimestampToken(resolved.epochSeconds, MarkdownTimestampStyleFfi.SHORT_DATE_TIME.code())
        assertEquals("<t:${resolved.epochSeconds}:f>", token)

        val la12h =
            previewComposerTimestamp(
                epochSeconds = resolved.epochSeconds,
                style = MarkdownTimestampStyleFfi.SHORT_DATE_TIME,
                locale = Locale.US,
                zoneId = ZoneId.of("America/Los_Angeles"),
                display = DateTimeDisplay.LocaleDefault.copy(use24Hour = false),
            )
        val berlin24h =
            previewComposerTimestamp(
                epochSeconds = resolved.epochSeconds,
                style = MarkdownTimestampStyleFfi.SHORT_DATE_TIME,
                locale = Locale.GERMANY,
                zoneId = ZoneId.of("Europe/Berlin"),
                display = DateTimeDisplay.LocaleDefault.copy(use24Hour = true),
            )

        assertNotEquals(la12h, berlin24h)
        assertTrue("Expected 11:30 AM in Los Angeles, got: $la12h", la12h.contains("11:30"))
        assertTrue("Expected 20:30 in Berlin, got: $berlin24h", berlin24h.contains("20:30"))
    }

    @Test
    fun insertsAtCaretReplacesForwardAndBackwardSelectionAndPreservesSurroundingDraft() {
        val token = "<t:1781524800:f>"
        val caretInsert =
            insertTimestampAtSelection(
                value = TextFieldValue("Meet at  sharp.", TextRange(8)),
                savedSelection = TextRange(8),
                token = token,
            )
        assertEquals("Meet at $token sharp.", caretInsert.text)
        assertEquals(TextRange(8 + token.length), caretInsert.selection)

        val replaced =
            insertTimestampAtSelection(
                value = TextFieldValue("Call at TBD tomorrow", TextRange(8, 11)),
                savedSelection = TextRange(8, 11),
                token = token,
            )
        assertEquals("Call at $token tomorrow", replaced.text)
        assertEquals(TextRange(8 + token.length), replaced.selection)

        val backwardReplaced =
            insertTimestampAtSelection(
                value = TextFieldValue("Call at TBD tomorrow", TextRange(11, 8)),
                savedSelection = TextRange(11, 8),
                token = token,
            )
        assertEquals("Call at $token tomorrow", backwardReplaced.text)
        assertEquals(TextRange(8 + token.length), backwardReplaced.selection)
    }

    @Test
    fun closingChatOrSwitchingAccountOrRuntimeOrMutatingEditorPreventsLateInsertion() {
        val session = ComposerTimestampPickerSession()
        val chatA = ComposerTimestampOwner("draft-a", "acct-1", "group-a", 1)
        val chatB = ComposerTimestampOwner("draft-b", "acct-1", "group-b", 1)
        val acct2 = ComposerTimestampOwner("draft-a", "acct-2", "group-a", 1)
        val runtime2 = ComposerTimestampOwner("draft-a", "acct-1", "group-a", 2)
        val editorA = ComposerTextState(TextFieldValue("Hello world", TextRange(6, 11)))
        var applied: TextFieldValue? = null

        session.open(chatA, editorA)
        assertFalse(session.confirm(chatB, { true }, "<t:1:f>", editorA) { _, next -> applied = next })
        session.open(chatA, editorA)
        assertFalse(session.confirm(acct2, { true }, "<t:1:f>", editorA) { _, next -> applied = next })
        session.open(chatA, editorA)
        assertFalse(session.confirm(runtime2, { true }, "<t:1:f>", editorA) { _, next -> applied = next })
        session.open(chatA, editorA)
        assertFalse(session.confirm(chatA, { false }, "<t:1:f>", editorA) { _, next -> applied = next })

        // Dictation paste-on-silence replacing the editor instance must reject Insert without touching the transcript.
        session.open(chatA, editorA)
        val replacedEditor = ComposerTextState(TextFieldValue("Dictated transcript arrived", TextRange(27)))
        assertFalse(session.confirm(chatA, { true }, "<t:1:f>", replacedEditor) { _, next -> applied = next })
        assertEquals("Dictated transcript arrived", replacedEditor.valueState.value.text)

        // Mutating content revision on the same editor must also reject stale selection insertion.
        session.open(chatA, editorA)
        editorA.updateValue(TextFieldValue("Hello updated transcript", TextRange(24)))
        assertFalse(session.confirm(chatA, { true }, "<t:1:f>", editorA) { _, next -> applied = next })
        assertEquals("Hello updated transcript", editorA.valueState.value.text)
        assertNull(applied)
    }

    @Test
    fun invalidTimeInputDisablesPreviewAndInsertUntilCorrected() {
        val zone = ZoneId.of("UTC")
        val initial = ZonedDateTime.of(2026, 6, 15, 14, 30, 0, 0, zone)
        var inserted: String? = null

        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.width(360.dp).height(760.dp)) {
                    ComposerTimestampPickerContent(
                        onDismiss = {},
                        onInsert = { inserted = it },
                        zoneId = zone,
                        initialDateTime = initial,
                        nowEpochSeconds = initial.toEpochSecond(),
                        locale = Locale.US,
                        display = DateTimeDisplay.LocaleDefault.copy(use24Hour = true),
                    )
                }
            }
        }

        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_TIME_BUTTON_TAG).performScrollTo().performClick()
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_MINUTE_INPUT_TAG).performTextReplacement("75")
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_INVALID_TIME_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_TOKEN_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_INSERT_TAG).performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_INSERT_TAG).performClick()
        assertNull(inserted)

        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_MINUTE_INPUT_TAG).performScrollTo().performTextReplacement("45")
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_INVALID_TIME_TAG).assertDoesNotExist()
        val expectedEpoch = ZonedDateTime.of(2026, 6, 15, 14, 45, 0, 0, zone).toEpochSecond()
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_TOKEN_TAG).performScrollTo().assertIsDisplayed()
        composeRule
            .onNodeWithTag(COMPOSER_TIMESTAMP_INSERT_TAG)
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals("<t:$expectedEpoch:f>", inserted)
    }

    @Test
    fun fallBackDstOverlapPreservesOpeningOffsetAndAllowsSwitchingBetweenBothOffsets() {
        val ny = ZoneId.of("America/New_York")
        val localOverlap = LocalDateTime.of(2026, 11, 1, 1, 30)
        val firstInstant = ZonedDateTime.ofLocal(localOverlap, ny, ZoneOffset.ofHours(-4))
        val secondInstant = ZonedDateTime.ofLocal(localOverlap, ny, ZoneOffset.ofHours(-5))
        var inserted: String? = null

        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.width(360.dp).height(760.dp)) {
                    ComposerTimestampPickerContent(
                        onDismiss = {},
                        onInsert = { inserted = it },
                        zoneId = ny,
                        initialDateTime = secondInstant,
                        nowEpochSeconds = secondInstant.toEpochSecond(),
                        locale = Locale.US,
                        display = DateTimeDisplay.LocaleDefault.copy(use24Hour = false),
                    )
                }
            }
        }

        // Opening at the second 1:30 a.m. (-05:00) preserves -05:00 instead of jumping an hour earlier.
        composeRule.onNodeWithText("<t:${secondInstant.toEpochSecond()}:f>").assertIsDisplayed()
        composeRule
            .onNodeWithTag(composerTimestampOverlapOptionTag(ZoneOffset.ofHours(-5)))
            .performScrollTo()
            .assertIsSelected()

        // Selecting the earlier offset (-04:00) switches the emitted instant to the first 1:30 a.m.
        composeRule
            .onNodeWithTag(composerTimestampOverlapOptionTag(ZoneOffset.ofHours(-4)))
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_TOKEN_TAG).performScrollTo()
        composeRule.onNodeWithText("<t:${firstInstant.toEpochSecond()}:f>").assertIsDisplayed()
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_INSERT_TAG).performScrollTo().performClick()
        assertEquals("<t:${firstInstant.toEpochSecond()}:f>", inserted)
    }

    @Test
    fun composerTimestampInsertionRepairsBackwardSelectionInsideMentionChip() {
        val mention = "@npub1" + "q".repeat(58)
        val draft = "Ping $mention meet soon"
        val chipStart = draft.indexOf(mention)
        val chipEnd = chipStart + mention.length
        // Preserved backward selection starting inside the mention chip and extending into " meet".
        val backwardSelection = TextRange(start = chipEnd + 5, end = chipStart + 8)
        val textState = ComposerTextState(TextFieldValue(draft, backwardSelection))
        val candidate = MentionComposer.Candidate("1".padStart(64, '0'), "npub1" + "q".repeat(58), "Alice")
        val context = ApplicationProvider.getApplicationContext<Context>()

        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.width(360.dp).height(700.dp)) {
                    ComposerBar(
                        draftAccountRef = "acct-1",
                        draftGroupIdHex = "group-1",
                        replyingTo = null,
                        mentionCandidates = listOf(candidate),
                        mentionPickerEnabled = true,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { _, _ -> },
                        textState = textState,
                        onPickFromGallery = {},
                        onPickDocument = {},
                    )
                }
            }
        }

        composeRule.onNodeWithContentDescription(context.getString(R.string.attach_options)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.composer_insert_date_time)).performClick()
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_INSERT_TAG).performScrollTo().performClick()

        val updated = textState.valueState.value.text
        assertTrue("Expected inserted timestamp token in '$updated'", updated.contains("<t:"))
        assertTrue("Expected trailing text preserved in '$updated'", updated.endsWith(" soon"))
        assertFalse("Raw mention fragment must not remain in '$updated'", updated.contains("@npub1"))
        assertFalse("Raw mention prefix must not remain in '$updated'", updated.contains("npub1"))
    }

    @Test
    fun pickerUiPreviewsAbsoluteAndRelativeStylesAndRespectsCancelAndInsert() {
        val zone = ZoneId.of("America/New_York")
        val initial = ZonedDateTime.of(2026, 6, 15, 14, 30, 0, 0, zone)
        val now = initial.minusHours(2).toEpochSecond()
        var inserted: String? = null
        var dismissed = 0

        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.width(360.dp).height(760.dp)) {
                    ComposerTimestampPickerContent(
                        onDismiss = { dismissed++ },
                        onInsert = { inserted = it },
                        zoneId = zone,
                        initialDateTime = initial,
                        nowEpochSeconds = now,
                        locale = Locale.US,
                        display = DateTimeDisplay.LocaleDefault.copy(use24Hour = false),
                    )
                }
            }
        }

        val expectedSeconds = initial.toEpochSecond()
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_TOKEN_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("<t:$expectedSeconds:f>").assertIsDisplayed()

        composeRule.onNodeWithTag(composerTimestampStyleTag(MarkdownTimestampStyleFfi.RELATIVE)).performScrollTo()
        composeRule.onNodeWithTag(composerTimestampStyleTag(MarkdownTimestampStyleFfi.RELATIVE)).performClick()
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_TOKEN_TAG).performScrollTo()
        composeRule.onNodeWithText("<t:$expectedSeconds:R>").assertIsDisplayed()
        composeRule
            .onNodeWithTag(COMPOSER_TIMESTAMP_PREVIEW_TAG)
            .assertIsDisplayed()
            .assertTextContains("in 2 hours", substring = true)

        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_CANCEL_TAG).performScrollTo().performClick()
        assertEquals(1, dismissed)
        assertNull(inserted)

        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_INSERT_TAG).performScrollTo().performClick()
        assertEquals("<t:$expectedSeconds:R>", inserted)
    }

    @Test
    fun pickerUiProvidesTalkBackSemanticsAndScrollsAtLargeFont() {
        val zone = ZoneId.of("UTC")
        val initial = ZonedDateTime.of(2026, 9, 1, 9, 0, 0, 0, zone)
        var inserted: String? = null

        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
                WhiteNoiseTheme {
                    Box(Modifier.width(360.dp).height(640.dp)) {
                        ComposerTimestampPickerContent(
                            onDismiss = {},
                            onInsert = { inserted = it },
                            zoneId = zone,
                            initialDateTime = initial,
                            nowEpochSeconds = initial.minusMinutes(30).toEpochSecond(),
                            locale = Locale.US,
                            display = DateTimeDisplay.LocaleDefault.copy(use24Hour = true),
                        )
                    }
                }
            }
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule
            .onNodeWithText(context.getString(R.string.composer_timestamp_picker_title))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeRule
            .onNodeWithTag(COMPOSER_TIMESTAMP_DATE_BUTTON_TAG)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription))
        composeRule
            .onNodeWithTag(COMPOSER_TIMESTAMP_TIME_BUTTON_TAG)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription))
        composeRule
            .onNodeWithTag(composerTimestampStyleTag(MarkdownTimestampStyleFfi.SHORT_DATE_TIME))
            .performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsSelected()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription))

        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_INSERT_TAG).performScrollTo().performClick()
        assertEquals("<t:${initial.toEpochSecond()}:f>", inserted)
    }
}
