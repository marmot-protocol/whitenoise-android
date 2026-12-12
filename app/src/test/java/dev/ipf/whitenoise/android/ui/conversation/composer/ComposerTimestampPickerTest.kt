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
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownTimestampStyleFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DateTimeDisplay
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
import java.time.ZoneId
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
        val overlap = resolveComposerTimestamp(LocalDate.of(2026, 11, 1), 1, 30, ny, Locale.US)
        assertFalse(overlap.dstAdjusted)
        assertEquals(1, overlap.zonedDateTime.hour)
        assertEquals(30, overlap.zonedDateTime.minute)
        assertEquals("-04:00", overlap.zonedDateTime.offset.id)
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
    fun closingChatOrSwitchingAccountOrRuntimePreventsLateInsertion() {
        val session = ComposerTimestampPickerSession()
        val chatA = ComposerTimestampOwner("draft-a", "acct-1", "group-a", 1)
        val chatB = ComposerTimestampOwner("draft-b", "acct-1", "group-b", 1)
        val acct2 = ComposerTimestampOwner("draft-a", "acct-2", "group-a", 1)
        val runtime2 = ComposerTimestampOwner("draft-a", "acct-1", "group-a", 2)
        var draft = TextFieldValue("Other chat draft", TextRange(5))

        session.open(chatA, TextRange(0))
        assertFalse(session.confirm(chatB, { true }, "<t:1:f>", draft) { draft = it })
        assertEquals("Other chat draft", draft.text)

        session.open(chatA, TextRange(0))
        assertFalse(session.confirm(acct2, { true }, "<t:1:f>", draft) { draft = it })
        assertEquals("Other chat draft", draft.text)

        session.open(chatA, TextRange(0))
        assertFalse(session.confirm(runtime2, { true }, "<t:1:f>", draft) { draft = it })
        assertEquals("Other chat draft", draft.text)

        session.open(chatA, TextRange(0))
        assertFalse(session.confirm(chatA, { false }, "<t:1:f>", draft) { draft = it })
        assertEquals("Other chat draft", draft.text)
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
