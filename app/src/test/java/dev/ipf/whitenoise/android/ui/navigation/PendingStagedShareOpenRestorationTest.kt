package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A staged share's cross-account chat open survives lock disposal and process recreation only while it
 * still belongs to that share — a newer share or a long-delayed restore must never reopen the chat.
 */
@RunWith(RobolectricTestRunner::class)
class PendingStagedShareOpenRestorationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app =
        UiOtherFixtures.appState(context, "share-account")
    private val holders = mutableListOf<MainShellStateHolder>()

    /** Releases every holder and the app-owned coroutines this test created. */
    @After
    fun tearDown() {
        holders.forEach(MainShellStateHolder::release)
        app.mutationsScope.cancel()
    }

    /** A fresh token round-trips through a holder rebuilt from the same saved state. */
    @Test fun freshTokenRoundTripsThroughARebuiltHolder() {
        val saved = SavedStateHandle()
        val token = token(stagedAt = SystemClock.elapsedRealtime())
        holder(saved).pendingStagedShareOpen = token
        assertEquals(token, holder(saved).pendingStagedShareOpen)
    }

    /** A handoff is live only for its original runtime and signing identity, even after restoring the token. */
    @Test fun removedAccountReusedLabelAndChangedRuntimeCannotCompleteAHandoff() {
        val account = UiOtherFixtures.account("share-account", "share-id")
        val owner = UiOtherFixtures.appState(context, account.label, listOf(account))
        try {
            val current = token(SystemClock.elapsedRealtime()).copy(runtimeGeneration = owner.runtimeGeneration)
            val state = SavedStateHandle()
            holder(state).pendingStagedShareOpen = current
            val restored = requireNotNull(holder(state).pendingStagedShareOpen)
            assertTrue(restored.isCurrentFor(owner))
            assertFalse("removed account", restored.isCurrentFor(app))
            assertFalse("same label, other key", restored.copy(accountIdHex = "other-id").isCurrentFor(owner))
            val retired = restored.copy(runtimeGeneration = owner.runtimeGeneration + 1)
            assertFalse("retired runtime", retired.isCurrentFor(owner))
        } finally {
            owner.mutationsScope.cancel()
        }
    }

    /** A token restored after the handoff window is dropped and removed from saved state. */
    @Test fun expiredTokenIsDroppedOnRestore() {
        val saved = SavedStateHandle()
        val stagedAt = SystemClock.elapsedRealtime() - STAGED_SHARE_OPEN_MAX_AGE_MILLIS - 1L
        holder(saved).pendingStagedShareOpen = token(stagedAt = stagedAt)
        assertNull(holder(saved).pendingStagedShareOpen)
        assertNull("an expired token must not survive another restore", holder(saved).pendingStagedShareOpen)
    }

    /** A token from a later boot clock (a reboot reset elapsed time) is never trusted. */
    @Test fun tokenFromTheFutureIsDroppedOnRestore() {
        val saved = SavedStateHandle()
        holder(saved).pendingStagedShareOpen = token(stagedAt = SystemClock.elapsedRealtime() + 60_000L)
        assertNull(holder(saved).pendingStagedShareOpen)
    }

    /** A saved token without its share request identity (an older build's format) is discarded. */
    @Test fun tokenWithoutRequestIdentityIsDiscarded() {
        val legacy =
            Bundle().apply {
                putString("account", "share-account")
                putString("group", "share-group")
                putInt("other_count", 0)
            }
        assertNull(restoreStagedShareOpen(legacy))
    }

    /** A newer share request retires the older share's deferred chat open, while the same request keeps it. */
    @Test fun newerShareRequestRetiresTheOlderToken() {
        val holder = holder(SavedStateHandle())
        val token = token(stagedAt = SystemClock.elapsedRealtime())
        holder.pendingStagedShareOpen = token
        holder.acceptInboundShareRequest(request("share-request"))
        assertEquals("redelivery of the same share keeps its handoff", token, holder.pendingStagedShareOpen)
        holder.acceptInboundShareRequest(request("newer-request"))
        assertNull(holder.pendingStagedShareOpen)
    }

    /** The live freshness check that the shell effect applies before opening the chat. */
    @Test fun freshnessBoundsTheHandoffWindow() {
        val token = token(stagedAt = 1_000L)
        assertEquals(true, token.isFresh(1_000L + STAGED_SHARE_OPEN_MAX_AGE_MILLIS))
        assertEquals(false, token.isFresh(1_000L + STAGED_SHARE_OPEN_MAX_AGE_MILLIS + 1L))
        assertEquals(false, token.isFresh(999L))
    }

    /** A destination removed after staging reports the missing account without trying to switch. */
    @Test fun missingAccountReportsUnavailableAfterStaging() {
        val holder = holder(SavedStateHandle())
        holder.openAfterStagedShare(app, "share-request", "removed", listOf("share-group"))
        assertNull(holder.pendingStagedShareOpen)
        assertEquals(AppText.Resource(R.string.toast_notification_account_unavailable), app.toast?.title)
    }

    private enum class Handoff { CURRENT, REPLACED, EXPIRED }

    /** Production activation must recheck the handoff after loading the destination's local rows. */
    @Test fun delayedShareSwitchActivatesTheDestination() = verifyShareSwitch(Handoff.CURRENT)

    /** A replacement intent retires an activation still loading local rows. */
    @Test fun newerSharePreventsADelayedAccountSwitch() = verifyShareSwitch(Handoff.REPLACED)

    /** Expiry must stop activation even when the exact same pending token still owns the handoff. */
    @Test fun expiredSharePreventsADelayedAccountSwitch() = verifyShareSwitch(Handoff.EXPIRED)

    /** Pauses the destination read so the pending intent can be replaced or expire. */
    private fun verifyShareSwitch(handoff: Handoff) =
        runTest {
            val source = UiOtherFixtures.account("source", "b2".repeat(32))
            val target = UiOtherFixtures.account("target", "a1".repeat(32))
            val reading = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(source, target),
                    emitStartupNotification = false,
                    onPresentedChatList = { account ->
                        if (account == target.label) {
                            reading.complete(Unit)
                            check(release.await(15, TimeUnit.SECONDS))
                        }
                        emptyList()
                    },
                )
            val session = fixture.appState
            val holder = MainShellStateHolder(session, SavedStateHandle())
            try {
                fixture.bootstrap()
                assertEquals(source.label, session.activeAccountRef)
                val activation =
                    fixture.runOnMainLooperPumping {
                        val scope = session.mutationsScope.coroutineContext.job
                        val prior = scope.children.toSet()
                        holder.openAfterStagedShare(session, "share-request", target.label, listOf("de".repeat(16)))
                        scope.children.first { it !in prior }
                    }
                fixture.runOnMainLooperPumping {
                    reading.await()
                    assertEquals(source.label, session.activeAccountRef)
                    if (handoff == Handoff.REPLACED) holder.acceptInboundShareRequest(request("newer"))
                    if (handoff == Handoff.EXPIRED) {
                        val token = requireNotNull(holder.pendingStagedShareOpen)
                        ShadowSystemClock.advanceBy(STAGED_SHARE_OPEN_MAX_AGE_MILLIS + 1L, TimeUnit.MILLISECONDS)
                        assertTrue(holder.pendingStagedShareOpen === token)
                        assertFalse(token.isFresh())
                    }
                }
                release.countDown()
                fixture.runOnMainLooperPumping { activation.join() }
                val switched = handoff == Handoff.CURRENT
                assertEquals(if (switched) target.label else source.label, session.activeAccountRef)
                assertEquals(if (switched) "de".repeat(16) else null, holder.pendingStagedShareOpen?.groupIdHex)
            } finally {
                release.countDown()
                holder.release()
                fixture.close()
            }
        }

    /** Builds a holder over [saved], as the Activity's ViewModel factory does after recreation. */
    private fun holder(saved: SavedStateHandle) = MainShellStateHolder(app, saved).also(holders::add)

    /** A cross-account open for the fixture share, staged at [stagedAt]. */
    private fun token(stagedAt: Long) =
        PendingStagedShareOpen(
            requestId = "share-request",
            accountRef = "share-account",
            groupIdHex = "share-group",
            otherChatCount = 1,
            accountIdHex = "share-id",
            runtimeGeneration = 3,
            stagedAtElapsedMillis = stagedAt,
        )

    /** An inbound text share with [requestId]. */
    private fun request(requestId: String): ShareRequest {
        val payload = SharePayload("shared text", emptyList(), null, true)
        return ShareRequest(payload, null, requestId)
    }
}
