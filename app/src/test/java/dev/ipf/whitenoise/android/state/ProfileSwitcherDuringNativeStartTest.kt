package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.ui.account.ProfileSwitcherSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Exercises the profile picker's publication and automatic wipe while native startup changes the account list. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ProfileSwitcherDuringNativeStartTest : StoredChatsBeforeNativeStartTestBase() {
    @Test
    fun aPickerTargetUnlinkedByNativeStartNeverPublishes() {
        val readingRows = CountDownLatch(1)
        val releaseRows = CountDownLatch(1)
        val inventoryReads = AtomicInteger()
        val releaseInventory = CountDownLatch(1)
        val activated = AtomicInteger()
        val picker = ProfileSwitcherSelection()
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { stored ->
                stored.replaceAll { if (it.label == OTHER) it.copy(signedOut = true, unlinked = true) else it }
            },
            onRows = { account ->
                if (account == OTHER) {
                    readingRows.countDown()
                    releaseRows.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            },
            onAccountsAfterStart = {
                inventoryReads.incrementAndGet()
                releaseInventory.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            },
        ) { fixture, bootstrap ->
            // The picker mutation owns its cleanup independently of bootstrap.
            fixture.runOnMainLooperPumping {
                try {
                    awaitPhase(fixture, AppPhase.Ready)
                    picker.select(fixture.appState, OTHER) { activated.incrementAndGet() }
                    awaitMeanwhile("the picker is reading its target's rows") { readingRows.count == 0L }
                    fixture.allowRuntimeStart()
                    awaitMeanwhile("startup is reading the new inventory") { inventoryReads.get() >= 1 }
                    releaseRows.countDown()
                    awaitMeanwhile("the picker reaches publication while the inventory is held") {
                        inventoryReads.get() >= 2 || activated.get() != 0
                    }
                    assertEquals("no target was published using the stored list", 0, activated.get())
                    assertEquals(OTHER, picker.pendingLabel)
                    assertEquals(SELF, fixture.appState.activeAccountRef)
                    assertEquals(
                        SELF,
                        fixture.appState.preferences.getString(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY, null),
                    )
                } finally {
                    releaseRows.countDown()
                    releaseInventory.countDown()
                }
                bootstrap.await()
                awaitMeanwhile("the rejected selection is retired") { picker.pendingLabel == null }
                assertEquals(SELF, fixture.appState.activeAccountRef)
                assertEquals(0, activated.get())
            }
        }
    }

    @Test
    fun automaticUnlinkWipePreservesTheAdmittedPickerChoice() {
        val releaseRows = CountDownLatch(1)
        val opened = CopyOnWriteArrayList<String>()
        val wiped = CopyOnWriteArrayList<String>()
        val activated = AtomicInteger()
        val activationsAtWipe = AtomicInteger()
        val picker = ProfileSwitcherSelection()
        withHeldStart(
            listOf(account(), account(THIRD), account(OTHER)),
            onRuntimeStart = { stored ->
                stored.replaceAll { if (it.label == SELF) it.copy(signedOut = true, unlinked = true) else it }
            },
            onRows = {
                opened += it
                if (it == OTHER) releaseRows.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            },
            onWipe = {
                activationsAtWipe.set(activated.get())
                wiped += it
            },
            prepare = { it.appState.wipeWhenUnlinked = true },
        ) { fixture, bootstrap ->
            // The automatic wipe can continue on the mutation scope after bootstrap.
            fixture.runOnMainLooperPumping {
                try {
                    awaitPhase(fixture, AppPhase.Ready)
                    picker.select(fixture.appState, OTHER) { activated.incrementAndGet() }
                    awaitMeanwhile("the explicit profile's projection is held") { OTHER in opened }
                    fixture.emitRuntimeEvent(MarmotEventFfi.DeviceUnlinked(SELF, SELF))
                    fixture.allowRuntimeStart()
                    awaitMeanwhile("the open account ends while the explicit rows are held") {
                        fixture.appState.endedStartupChatsHidden || fixture.appState.wipeInProgress
                    }
                    assertFalse("automatic wipe does not claim the picker transition", fixture.appState.wipeInProgress)
                    assertTrue("native deletion waits for the choice to publish", wiped.isEmpty())
                } finally {
                    releaseRows.countDown()
                }
                bootstrap.await()
                awaitMeanwhile("the old copy is wiped after the choice lands") {
                    SELF in wiped &&
                        fixture.appState.accounts.none { it.label == SELF } &&
                        !fixture.appState.wipeInProgress
                }
                assertEquals(1, activated.get())
                assertEquals(1, activationsAtWipe.get())
                assertEquals(OTHER, fixture.appState.activeAccountRef)
                assertFalse("no fallback was opened", THIRD in opened)
            }
        }
    }
}
