package dev.ipf.whitenoise.android.ui.navigation

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The chat list's host input follows shell Activities across stop, start, destruction and overlap. */
class ChatListHostStartsTest {
    private val reported = mutableListOf<Boolean>()
    private val hosts = ChatListHostStarts { reported += it }

    /** A shell with no Activity host never reports a stop, so it keeps publishing. */
    @Test
    fun noHostLeavesTheInputUnsetSoShellsWithoutAnActivityKeepPublishing() {
        assertNull(hosts.anyStarted)
        assertEquals(emptyList<Boolean>(), reported)
    }

    /** One host reports stopped on registration, started at ON_START and stopped again at ON_STOP. */
    @Test
    fun followsStopAndStartOfOneHostBeforeItResumes() {
        val host = TestHost()
        hosts.observe(host.lifecycle)
        assertEquals(listOf(false), reported)
        host.move(Lifecycle.Event.ON_START)
        assertEquals(listOf(false, true), reported)
        host.move(Lifecycle.Event.ON_RESUME, Lifecycle.Event.ON_PAUSE)
        assertEquals(listOf(false, true), reported)
        host.move(Lifecycle.Event.ON_STOP)
        assertEquals(false, hosts.anyStarted)
        host.move(Lifecycle.Event.ON_START)
        host.move(Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY)
        assertEquals(listOf(false, true, false, true, false), reported)
    }

    /** An old host stopping after its replacement started does not hide the list. */
    @Test
    fun aFinishingHostThatStopsAfterItsReplacementStartsKeepsTheListShown() {
        val old = TestHost().apply { move(Lifecycle.Event.ON_START) }
        hosts.observe(old.lifecycle)
        val replacement = TestHost()
        hosts.observe(replacement.lifecycle)
        replacement.move(Lifecycle.Event.ON_START)
        old.move(Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY)
        assertEquals(true, hosts.anyStarted)
        assertEquals(true, reported.last())
        replacement.move(Lifecycle.Event.ON_STOP)
        assertEquals(false, reported.last())
    }

    private class TestHost : LifecycleOwner {
        private val registry =
            LifecycleRegistry.createUnsafe(this).apply { handleLifecycleEvent(Lifecycle.Event.ON_CREATE) }
        override val lifecycle: Lifecycle = registry

        /** Applies lifecycle [events] in order. */
        fun move(vararg events: Lifecycle.Event) = events.forEach(registry::handleLifecycleEvent)
    }
}
