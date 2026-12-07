package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.propertyInitializerCall
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #3780: chat-list changes that arrived while the app was in the background
 * are a resume baseline. The production list must feed that baseline to every
 * motion input gate so the first resumed frame accepts row taps.
 * Behaviour is exercised by [ChatListResumeBaselineTest].
 */
class ChatListResumeInputCoverageTest {
    private val chatsDir = "src/main/java/dev/ipf/whitenoise/android/ui/chats"
    private val screen = appModuleSource("$chatsDir/ChatsScreen.kt").functionBody("ChatsScreen")

    @Test
    fun chatsScreenFeedsTheResumeBaselineToEveryMotionGate() {
        assertTrue(
            "ChatsScreen must derive one resume baseline per composition",
            "val resumeBaseline = rememberChatListResumeBaseline()" in screen,
        )
        val headEffectStart = screen.indexOf("ChatListActiveHeadScrollEffect(")
        assertTrue("missing ChatListActiveHeadScrollEffect call", headEffectStart >= 0)
        val headEffect =
            screen.kotlinBlockFrom(
                openDelimiter = screen.indexOf('(', headEffectStart),
                description = "ChatListActiveHeadScrollEffect call",
                opening = '(',
                closing = ')',
            )
        val gatedCalls =
            mapOf(
                "head scroll correction" to headEffect,
                "head reorder input gate" to screen.propertyInitializerCall("headReorderInProgress"),
                "row placement duration" to screen.propertyInitializerCall("rowPlacementDurationMillis"),
            )
        gatedCalls.forEach { (owner, call) ->
            assertTrue("$owner must receive the resume baseline", "resumeBaseline = resumeBaseline" in call)
        }
        val placementGate = screen.propertyInitializerCall("rowPlacementInProgress")
        assertTrue(
            "the row placement gate must follow the baseline-aware duration",
            "placementDurationMillis = rowPlacementDurationMillis" in placementGate,
        )
        assertTrue(
            "a placement gate closed before the app was hidden must reset on return",
            "resumeEpoch = resumeBaseline.epoch" in placementGate,
        )
    }

    /**
     * A resume is recognised by its epoch even when the conflated head collector skipped the baseline frame. The other
     * motion-owner rules (zero-duration placement, snapped rows and fades, the head gate, the pre-layout head snap and
     * the skipped animated correction) are owned by [ChatListResumeBaselineTest].
     */
    @Test
    fun headCollectorRecognisesAResumeByItsEpoch() {
        val headEffect =
            appModuleSource("$chatsDir/ChatListHeadReorderMotion.kt").functionBody("ChatListActiveHeadScrollEffect")
        assertTrue(
            "a resume must be recognised by its epoch even when the collector skipped the baseline frame",
            "previous?.resumeEpoch" in headEffect,
        )
    }
}
