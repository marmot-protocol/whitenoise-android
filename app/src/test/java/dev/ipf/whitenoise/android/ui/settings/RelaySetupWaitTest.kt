package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import dev.ipf.marmotkit.AccountRelayListsFfi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wait for a new account's receiving relays: how long it stays quiet, and when it reads. */
@OptIn(ExperimentalCoroutinesApi::class)
class RelaySetupWaitTest {
    private val states = mutableListOf<SupportRelayState>()
    private var reads = 0
    private val overdue = mutableStateOf(false)
    private val owner =
        object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }

    /** Unfinished setup is quiet for about a minute; then the missing list is reported while reading goes on. */
    @Test fun unfinishedSetupIsReportedAsMissingAfterAMinute() =
        runTest {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            val wait = backgroundScope.launchWatch()
            advanceTimeBy(55_000)
            assertEquals(setOf(SupportRelayState.Loading), states.toSet())
            advanceTimeBy(10_000)
            assertEquals(SupportRelayState.Missing, states.last())
            val before = reads
            advanceTimeBy(20_000)
            assertTrue(reads > before)
            assertTrue(wait.isActive)
        }

    /** A screen that has waited before does not hide the missing list again. */
    @Test fun aSecondWaitReportsTheMissingListAtOnce() =
        runTest {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            overdue.value = true
            backgroundScope.launchWatch()
            advanceTimeBy(1)
            assertEquals(listOf(SupportRelayState.Missing), states)
        }

    /** A failed read says nothing about the lists, so it keeps the warning; only a usable list settles it. */
    @Test fun onlyAUsableListSettlesTheWarning() =
        runTest {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            overdue.value = true
            backgroundScope.launchWatch { null }
            advanceTimeBy(1)
            assertEquals(listOf(SupportRelayState.Unavailable), states)
            assertTrue(overdue.value)
            backgroundScope.launchWatch { relayLists(emptyList(), listOf("wss://inbox.example.com")) }
            advanceTimeBy(1)
            assertEquals(SupportRelayState.Configured, states.last())
            assertFalse(overdue.value)
        }

    /** A screen in the background reads nothing until it is visible again. */
    @Test fun aHiddenScreenStopsReading() =
        runTest {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            backgroundScope.launchWatch()
            advanceTimeBy(5_000)
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            val before = reads
            advanceTimeBy(600_000)
            assertEquals(before, reads)
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            advanceTimeBy(1)
            assertTrue(reads > before)
        }

    /** Watches an account whose setup never finishes and whose inbox list never arrives. */
    private fun CoroutineScope.launchWatch(load: (String) -> AccountRelayListsFfi? = ::missingInbox) =
        launch {
            watchReceivingRelays("alice", load, { true }, owner.lifecycle, overdue) { states += it }
        }

    /** Counts a read of lists without an inbox relay. */
    private fun missingInbox(account: String): AccountRelayListsFfi {
        reads++
        return relayLists(emptyList(), emptyList()).also { check(account == "alice") }
    }
}
