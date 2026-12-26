package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A notice that replaces the composer mid-chat is announced from the bottom bar that was already on screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerNoticeLiveRegionTest {
    @get:Rule val rule = createComposeRule()

    private val blockedText = ApplicationProvider.getApplicationContext<Context>().getString(R.string.dm_send_blocked)
    private val gate = mutableStateOf(ComposerGate.COMPOSER)
    private val chat = mutableStateOf("chat-a")
    private val gateShown = mutableStateOf(true)
    private val settled = mutableStateOf(true)

    /** Blocking a chat whose composer was showing turns the same bar node into a polite live region over the notice. */
    @Test fun noticeReplacingTheComposerIsAnnouncedFromTheBarAlreadyOnScreen() {
        showBar()
        val composerBarId = rule.onNodeWithTag(BAR).fetchSemanticsNode().id
        assertNull(liveRegion())

        rule.runOnIdle { gate.value = ComposerGate.BLOCKED }

        assertEquals("the live region must be the bar that was already on screen", composerBarId, barId())
        assertEquals(LiveRegionMode.Polite, liveRegion())
        rule.onNode(hasText(blockedText) and hasAnyAncestor(hasTestTag(BAR)), useUnmergedTree = true).assertExists()
        rule.runOnIdle { gate.value = ComposerGate.COMPOSER }
        assertNull("the composer itself is never a live region, so typing is not announced", liveRegion())
    }

    /** Removed, frozen and disbanded notices that replace the composer are announced like a blocked one. */
    @Test fun everyNoticeGateIsAnnouncedAfterTheComposer() {
        showBar()
        listOf(ComposerGate.NOTICE, ComposerGate.FROZEN, ComposerGate.DISBANDED).forEach { notice ->
            rule.runOnIdle { gate.value = ComposerGate.COMPOSER }
            rule.runOnIdle { gate.value = notice }
            assertEquals("$notice must be announced", LiveRegionMode.Polite, liveRegion())
        }
    }

    /** A chat that opens blocked, directly or after the membership check, reads its notice in order and stays quiet. */
    @Test fun chatThatOpensWithANoticeStaysQuiet() {
        gate.value = ComposerGate.PENDING
        showBar()
        rule.runOnIdle { gate.value = ComposerGate.BLOCKED }
        assertNull(liveRegion())

        rule.runOnIdle {
            chat.value = "chat-b"
            gate.value = ComposerGate.COMPOSER
        }
        rule.runOnIdle {
            chat.value = "chat-c"
            gate.value = ComposerGate.BLOCKED
        }
        assertNull("a composer seen in another chat must not make this chat's notice speak", liveRegion())
    }

    /** A notice already spoken stays quiet when search or selection hides it and then shows it again. */
    @Test fun noticeIsAnnouncedOnceWhenSearchHidesAndShowsItAgain() {
        showBar()
        rule.runOnIdle { gate.value = ComposerGate.NOTICE }
        assertEquals(LiveRegionMode.Polite, liveRegion())

        rule.runOnIdle { gateShown.value = false }
        assertNull(liveRegion())
        rule.runOnIdle { gateShown.value = true }
        assertNull("the notice was already announced, so showing it again must not repeat it", liveRegion())

        rule.runOnIdle { gate.value = ComposerGate.COMPOSER }
        rule.runOnIdle { gate.value = ComposerGate.BLOCKED }
        assertEquals("a new notice after the composer came back is announced", LiveRegionMode.Polite, liveRegion())
    }

    /** A composer shown before membership is verified, then replaced by the removed notice, does not announce it. */
    @Test fun composerBeforeVerificationDoesNotMakeTheNoticeSpeak() {
        settled.value = false
        showBar()
        rule.runOnIdle { gate.value = ComposerGate.NOTICE }
        assertNull("the composer was only a placeholder until the member list was checked", liveRegion())
    }

    /** Selection, search or an error hiding the gate content leaves the bar quiet even while a notice applies. */
    @Test fun hiddenGateContentIsNotALiveRegion() {
        showBar()
        rule.runOnIdle {
            gateShown.value = false
            gate.value = ComposerGate.BLOCKED
        }
        assertNull(liveRegion())
    }

    /** Renders a stand-in bottom bar that switches between a composer, a pending slot and the real notices. */
    private fun showBar() {
        rule.setUiOtherContent {
            Column(
                Modifier
                    .fillMaxWidth()
                    .testTag(BAR)
                    .composerNoticeLiveRegion(
                        gate = gate.value,
                        gateShown = gateShown.value,
                        composerSettled = settled.value,
                        chatKey = chat.value,
                    ),
            ) {
                GateContent(gate.value)
            }
        }
    }

    /** The bottom bar's gate content, with a plain composer stand-in. */
    @Composable
    private fun GateContent(gate: ComposerGate) {
        when (gate) {
            ComposerGate.COMPOSER -> Text("composer")
            ComposerGate.PENDING, ComposerGate.INVITE -> Spacer(Modifier.fillMaxWidth().height(64.dp))
            ComposerGate.BLOCKED -> BlockedDmComposerNotice(unblockInFlight = false, onUnblock = {})
            ComposerGate.NOTICE -> RemovedMemberComposerNotice()
            ComposerGate.FROZEN, ComposerGate.DISBANDED -> FrozenGroupComposerNotice()
        }
    }

    /** The bar's semantics node id. */
    private fun barId(): Int = rule.onNodeWithTag(BAR).fetchSemanticsNode().id

    /** The bar's live-region mode, or null when it is not a live region. */
    private fun liveRegion(): LiveRegionMode? =
        rule
            .onNodeWithTag(BAR)
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.LiveRegion)

    private companion object {
        const val BAR = "test.bottom_bar"
    }
}
