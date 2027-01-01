package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Opening identity and pointer ownership are independent from recycled row IDs and account labels. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatContextMenuOwnerTest {
    @get:Rule val composeRule = createComposeRule()

    /** A drag can take over the hold before openAt. Accessibility opens without a preceding hold. */
    @Test fun eachAdmittedOpeningClaimsTheListOnce() {
        var claims = 0
        val owner = ChatContextMenuOwner { claims++ }
        val held = owner.open(held = true)
        assertEquals(1, claims)
        owner.openAt(22f, held)
        assertEquals(1, claims)
        owner.dismiss(held)
        owner.openAt(null, null)
        assertEquals(2, claims)
        owner.dispose()
        owner.open(held = true)
        owner.openAt(null, null)
        assertEquals(2, claims)
    }

    /** A moving list cancels the hold without a release. The menu stays open and can be used at once. */
    @Test fun aListThatStopsAcceptingInputHandsOverTheHeldMenu() {
        val owner = ChatContextMenuOwner()
        var acceptsInput by mutableStateOf(true)
        val accepts = { acceptsInput }
        composeRule.setContent { owner.CancelledHoldEffect(accepts) }
        val opening = composeRule.runOnIdle { owner.open(held = true) }
        composeRule.runOnIdle { assertTrue(owner.pointerHeld) }

        composeRule.runOnIdle { acceptsInput = false }
        composeRule.runOnIdle { acceptsInput = true }

        composeRule.runOnIdle {
            assertFalse(owner.pointerHeld)
            assertTrue(owner.isCurrent(opening))
        }
    }

    @Test fun olderHeldPointerCannotReleaseOrDismissNewOpening() {
        val owner = ChatContextMenuOwner()
        val first = owner.open(held = true)
        owner.dismiss(first)
        val second = owner.open(held = true)
        assertNotSame(first, second)
        owner.release(first)
        owner.dismiss(first)
        assertTrue(owner.pointerHeld)
        assertTrue(owner.isCurrent(second))
        owner.release(second)
        assertFalse(owner.pointerHeld)
        owner.dismiss(second)
        assertFalse(owner.isCurrent(second))
        assertTrue(owner.isLatest(second))
        assertFalse(owner.isLatest(first))
    }

    @Test fun disposedOwnerCannotReviveAfterAnotherOwnerIsCreated() {
        val previous = ChatContextMenuOwner()
        val stale = previous.open(held = true)
        previous.dispose()
        val replacement = ChatContextMenuOwner()
        val fresh = replacement.open(held = true)
        assertFalse(previous.isCurrent(stale))
        assertFalse(previous.isLatest(stale))
        assertFalse(replacement.isCurrent(stale))
        assertNotSame(stale, fresh)
        assertNull(previous.open(held = false))
        previous.release(stale)
        previous.dismiss(stale)
        assertTrue(replacement.isCurrent(fresh))
        assertTrue(replacement.pointerHeld)
    }
}
