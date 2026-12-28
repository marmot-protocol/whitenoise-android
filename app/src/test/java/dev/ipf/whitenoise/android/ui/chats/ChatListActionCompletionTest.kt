package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.state.ChatListActionOwner
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.isConversationMuted
import dev.ipf.whitenoise.android.state.setConversationMuted
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class ChatListActionCompletionTest {
    @Test fun committedReadAndPinRefreshAfterPresentationRetires() = checkNativeCompletions(Retirement.PRESENTATION)

    @Test fun committedReadAndPinCannotPublishAcrossAccountChange() = checkNativeCompletions(Retirement.ACCOUNT)

    @Test fun committedReadAndPinCannotPublishAcrossRuntimeChange() = checkNativeCompletions(Retirement.RUNTIME)

    @Test fun committedReadAndPinCannotPublishAcrossBindingChange() = checkNativeCompletions(Retirement.BINDING)

    @Test fun queuedReadAndPinCannotPassRetiredPresentationAdmission() {
        Command.entries.forEach { command ->
            withFixture { scope, fixture ->
                val present = AtomicBoolean(true)
                val owner = fixture.controller.captureChatListActionOwner(present::get)!!
                val item = scope.now { fixture.controller.resolveChatListActionItem(ACTION_TARGET, owner) }!!
                val result = scope.async(start = CoroutineStart.UNDISPATCHED) { command.commit(fixture, item, owner) }
                assertTrue("the IO dispatcher must still hold the unstarted command", fixture.calls.isEmpty())
                present.set(false)
                assertFalse(scope.complete(result))
                assertTrue(fixture.calls.isEmpty())
            }
        }
    }

    @Test fun admittedArchiveSettlesOnlyItsSessionAfterPresentationChanges() {
        Retirement.entries.forEach { retirement ->
            withFixture { scope, fixture ->
                val present = AtomicBoolean(true)
                val owner = fixture.controller.captureChatListActionOwner(present::get)!!
                val entered = CompletableDeferred<Unit>().also { fixture.archiveEntered = it }
                val release = CompletableDeferred<Unit>().also { fixture.releaseArchive = it }
                val result =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        fixture.controller.setArchivedForOwner(listOf(ACTION_TARGET), true, false, owner)
                    }
                scope.testScheduler.runCurrent()
                assertTrue("the archive command must be admitted", entered.isCompleted)
                retire(scope, fixture, retirement, present)
                release.complete(Unit)
                assertEquals(if (retirement == Retirement.PRESENTATION) 1 else 0, scope.complete(result))
                assertTrue("the admitted native command committed", fixture.row.get().archived)
                assertEquals(listOf("archive:true"), fixture.calls.toList())
                assertFalse(fixture.controller.containsGroup(ACTION_TARGET))
            }
        }
    }

    @Test fun archiveBatchCompletesAdmittedRowButDoesNotStartRetiredScopeSuccessor() =
        withFixture { scope, fixture ->
            val present = AtomicBoolean(true)
            val owner = fixture.controller.captureChatListActionOwner(present::get)!!
            val entered = CompletableDeferred<Unit>().also { fixture.archiveEntered = it }
            val release = CompletableDeferred<Unit>().also { fixture.releaseArchive = it }
            val result =
                scope.async(start = CoroutineStart.UNDISPATCHED) {
                    fixture.controller.setArchivedForOwner(listOf(ACTION_TARGET, ACTION_SURVIVOR), true, false, owner)
                }
            scope.testScheduler.runCurrent()
            assertTrue("the first archive command must be admitted", entered.isCompleted)
            present.set(false)
            release.complete(Unit)
            assertEquals(1, scope.complete(result))
            assertTrue(fixture.row.get().archived)
            assertFalse("unstarted second row must not commit", fixture.retainedRow.get().archived)
            assertEquals(listOf("archive:true"), fixture.calls.toList())
            assertEquals(
                ACTION_SURVIVOR,
                fixture.controller.items
                    .single()
                    .id,
            )
        }

    @Test fun admittedMuteAndUnmuteCompleteOnlyForOriginalSession() {
        Retirement.entries.forEach { retirement ->
            listOf(true, false).forEach { muted ->
                withFixture { scope, fixture ->
                    fixture.row.updateAndGet { it.copy(muted = !muted) }
                    val present = AtomicBoolean(true)
                    val owner = fixture.controller.captureChatListActionOwner(present::get)!!
                    val committed = AtomicInteger()
                    fixture.duringNative = { retire(scope, fixture, retirement, present) }
                    fixture.state.setConversationMuted(
                        ACTION_TARGET,
                        muted,
                        onCommitted = { committed.incrementAndGet() },
                        isCurrent = { fixture.controller.chatListActionIsCurrent(owner) },
                        completionIsCurrent = { fixture.controller.chatListActionSessionIsCurrent(owner) },
                    )
                    drainUntil(scope) { pendingMuteCommands(fixture).isEmpty() }
                    val label = "$retirement mute:$muted"
                    val sameSession = retirement == Retirement.PRESENTATION
                    assertEquals(label, if (sameSession) 1 else 0, committed.get())
                    assertEquals(label, sameSession, muteOverrides(fixture).isNotEmpty())
                    if (sameSession) assertEquals(label, muted, fixture.state.isConversationMuted(ACTION_TARGET))
                    assertEquals(label, muted, fixture.row.get().muted)
                    assertEquals(label, listOf("mute:$muted"), fixture.calls.toList())
                }
            }
        }
    }

    @Test fun queuedMuteCannotPassRetiredPresentationAdmissionAndBothPendingCountersClear() =
        withFixture { scope, fixture ->
            fixture.duringNative = {
                fixture.duringNative = null
                val present = AtomicBoolean(true)
                val owner = fixture.controller.captureChatListActionOwner(present::get)!!
                fixture.state.setConversationMuted(
                    ACTION_TARGET,
                    false,
                    isCurrent = { fixture.controller.chatListActionIsCurrent(owner) },
                    completionIsCurrent = { fixture.controller.chatListActionSessionIsCurrent(owner) },
                )
                // Run the AppState launch until the repository waits behind the held first command.
                ShadowLooper.idleMainLooper()
                present.set(false)
            }
            fixture.state.setConversationMuted(ACTION_TARGET, true)
            drainUntil(scope) { pendingMuteCommands(fixture).isEmpty() }
            assertEquals(listOf("mute:true"), fixture.calls.toList())
            assertTrue(fixture.state.isConversationMuted(ACTION_TARGET))
        }

    /** A mute from chat details still waits for its turn while the user switches account or another one is wiped. */
    @Test fun aWaitingDetailsMuteIsSentAfterAnotherAccountTakesOver() {
        listOf(Retirement.ACCOUNT, Retirement.RUNTIME).forEach { retirement ->
            withFixture { scope, fixture ->
                val committed = AtomicInteger()
                queueDetailsUnmute(fixture, committed) { retire(scope, fixture, retirement, AtomicBoolean(true)) }
                drainUntil(scope) { pendingMuteCommands(fixture).isEmpty() }

                assertEquals("$retirement", listOf("mute:true", "mute:false"), fixture.calls.toList())
                assertFalse("$retirement: the last choice must be stored", fixture.row.get().muted)
                assertEquals("$retirement: a retired screen gets no result", 0, committed.get())
                assertNull("$retirement", fixture.state.toast)
            }
        }
    }

    /** Signing out or wiping the chat's own account drops a mute that has not been sent yet. */
    @Test fun aWaitingDetailsMuteIsDroppedWithItsOwnAccount() {
        val signedOut = UiOtherFixtures.account(ACTION_ACCOUNT, ACTION_ACCOUNT_ID).copy(signedOut = true)
        val endings =
            mapOf<String, (TestScope, OffWindowActionFixture) -> Unit>(
                "signed out" to { _, fixture ->
                    fixture.state.publishRefreshedAccountList(Result.success(listOf(signedOut)))
                },
                "being wiped" to { scope, fixture ->
                    val teardown = fixture.state.accountSession.teardownSuppression
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        teardown.suppressing(ACTION_ACCOUNT) { awaitCancellation() }
                    }
                },
            )
        endings.forEach { (label, end) ->
            withFixture { scope, fixture ->
                queueDetailsUnmute(fixture, AtomicInteger()) { end(scope, fixture) }
                drainUntil(scope) { pendingMuteCommands(fixture).isEmpty() }

                assertEquals(label, listOf("mute:true"), fixture.calls.toList())
                assertNull(label, fixture.state.toast)
            }
        }
    }

    /** Mutes from chat details, and queues an unmute behind it before [afterQueued] runs in the first native call. */
    private fun queueDetailsUnmute(
        fixture: OffWindowActionFixture,
        committed: AtomicInteger,
        afterQueued: () -> Unit,
    ) {
        fixture.duringNative = {
            fixture.duringNative = null
            fixture.state.setConversationMuted(ACTION_TARGET, false, onCommitted = { committed.incrementAndGet() })
            // Run the AppState launch until the repository waits behind the held first command.
            ShadowLooper.idleMainLooper()
            afterQueued()
        }
        fixture.state.setConversationMuted(ACTION_TARGET, true)
    }

    /** A native command runs inside the binding while its presentation, account, runtime or binding retires. */
    private fun checkNativeCompletions(retirement: Retirement) {
        Command.entries.forEach { command ->
            withFixture { scope, fixture ->
                val present = AtomicBoolean(true)
                val owner = fixture.controller.captureChatListActionOwner(present::get)!!
                val item = scope.now { fixture.controller.resolveChatListActionItem(ACTION_TARGET, owner) }!!
                var before = Long.MAX_VALUE
                fixture.duringNative = {
                    retire(scope, fixture, retirement, present)
                    ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
                    before = fixture.controller.forwardTargetsRevision
                }
                val result = scope.async(start = CoroutineStart.UNDISPATCHED) { command.commit(fixture, item, owner) }
                val sameSession = retirement == Retirement.PRESENTATION
                assertEquals("$command", sameSession, scope.complete(result))
                ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
                assertEquals(
                    "$command: only the original session may refresh",
                    sameSession,
                    fixture.controller.forwardTargetsRevision > before,
                )
                assertEquals(listOf(command.expectedCall), fixture.calls.toList())
                assertFalse(
                    "completion must not grow the retained window",
                    fixture.controller.containsGroup(ACTION_TARGET),
                )
            }
        }
    }

    private fun retire(
        scope: TestScope,
        fixture: OffWindowActionFixture,
        retirement: Retirement,
        present: AtomicBoolean,
    ) {
        when (retirement) {
            Retirement.PRESENTATION -> present.set(false)
            Retirement.ACCOUNT -> fixture.replaceAccount()
            Retirement.RUNTIME -> fixture.replaceRuntimeGeneration()
            Retirement.BINDING -> scope.now { fixture.controller.bind(null) }
        }
    }

    /** Runs [block] against a fresh fixture whose IO turns run only on its own test scheduler, then drains it. */
    private fun withFixture(block: (TestScope, OffWindowActionFixture) -> Unit) {
        val scope = TestScope()
        val fixture = OffWindowActionFixture(scope)
        val job = fixture.state.mutationsScope.coroutineContext[Job]!!
        try {
            block(scope, fixture)
        } finally {
            fixture.releaseArchive?.complete(Unit)
            fixture.state.mutationsScope.cancel()
            drainUntil(scope) { job.isCompleted }
            drainOnRealTime(scope, job)
            fixture.controller.onCleared()
            scope.cancel()
        }
        assertTrue("AppState mutation jobs must drain: ${job.children.toList()}", job.isCompleted)
    }

    /** Advances the IO scheduler and Android Main together until [done], within a fixed virtual-time budget. */
    private fun drainUntil(
        scope: TestScope,
        done: () -> Boolean,
    ) {
        repeat(DRAIN_TURNS) {
            if (done()) return
            scope.testScheduler.advanceTimeBy(DRAIN_STEP_MILLIS)
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper(DRAIN_STEP_MILLIS, TimeUnit.MILLISECONDS)
        }
    }

    /** Lets a cancelled child that finishes off the test scheduler (a real dispatcher thread) complete. */
    private fun drainOnRealTime(
        scope: TestScope,
        job: Job,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REAL_DRAIN_BOUND_MILLIS)
        while (!job.isCompleted && System.nanoTime() < deadline) {
            runBlocking { withTimeoutOrNull(1L) { job.join() } }
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper()
        }
    }

    /** Starts [block] on this scope and runs the IO turns it needs. */
    private fun <T> TestScope.now(block: suspend () -> T): T =
        complete(
            async(start = CoroutineStart.UNDISPATCHED) { block() },
        )

    /** Runs the IO turns the command needs and returns its result. */
    private fun <T> TestScope.complete(result: Deferred<T>): T {
        drainUntil(this) { result.isCompleted }
        assertTrue("the command must complete", result.isCompleted)
        return result.getCompleted()
    }

    private fun pendingMuteCommands(fixture: OffWindowActionFixture) = fixture.state.chatMuteOwner.pendingKeys

    private fun muteOverrides(fixture: OffWindowActionFixture): Set<String> = fixture.state.chatMuteOwner.committedKeys

    private enum class Retirement { PRESENTATION, ACCOUNT, RUNTIME, BINDING }

    private enum class Command(
        val expectedCall: String,
    ) {
        READ("read:false"),
        UNREAD("read:true"),
        PIN("pin:true"),
        UNPIN("pin:false"),
        ;

        suspend fun commit(
            fixture: OffWindowActionFixture,
            item: ChatListItem,
            owner: ChatListActionOwner,
        ): Boolean =
            when (this) {
                READ -> fixture.controller.markAllRead(item, owner)
                UNREAD -> fixture.controller.markUnread(item, owner)
                PIN -> fixture.controller.setPinned(item, true, owner)
                UNPIN -> fixture.controller.setPinned(item, false, owner)
            }
    }

    private companion object {
        const val DRAIN_TURNS = 250
        const val DRAIN_STEP_MILLIS = 20L
        const val REAL_DRAIN_BOUND_MILLIS = 5_000L
    }
}
