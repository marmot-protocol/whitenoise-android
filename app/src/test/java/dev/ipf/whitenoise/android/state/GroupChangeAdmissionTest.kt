package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotKitException.GroupCatchingUp
import dev.ipf.marmotkit.MarmotKitException.GroupCommitUndelivered
import dev.ipf.marmotkit.MarmotKitException.NotGroupAdmin
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupChangeAnswer.Continue
import dev.ipf.whitenoise.android.state.GroupChangeAnswer.Unavailable
import dev.ipf.whitenoise.android.state.GroupChangeAnswer.Wait
import dev.ipf.whitenoise.android.state.GroupChangeCaution.CatchingUp
import dev.ipf.whitenoise.android.state.GroupChangeCaution.Undelivered
import dev.ipf.whitenoise.android.ui.group.groupChangeConfirmationText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** #3289: MDK refuses changes while catching up or undelivered; the user decides once per caution. */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupChangeAdmissionTest {
    private val asked = mutableListOf<GroupChangeCaution>()
    private val acknowledged = mutableListOf<GroupChangeCaution>()
    private val sessions = mutableListOf<List<GroupChangeCaution>>()

    @Test
    fun catchingUpRefusalIsAcknowledgedAndRetriedWhenTheUserContinues() =
        runTest {
            val attempts = scripted(GroupCatchingUp(GROUP))
            assertEquals("done", admit(proceed = true, attempts))
            assertEquals(listOf(CatchingUp), asked)
            assertEquals(listOf(CatchingUp), acknowledged)
            assertEquals(2, attempts.count)
        }

    @Test
    fun aChangeCanNeedBothAcknowledgements() =
        runTest {
            val attempts = scripted(GroupCatchingUp(GROUP), GroupCommitUndelivered(GROUP))
            assertEquals("done", admit(proceed = true, attempts))
            val both = listOf(CatchingUp, Undelivered)
            assertEquals(both, asked)
            assertEquals(both, acknowledged)
            assertEquals(3, attempts.count)
        }

    @Test
    fun waitingAcknowledgesNothingAndEndsQuietly() =
        runTest {
            val attempts = scripted(GroupCommitUndelivered(GROUP))
            val failure = runCatching { admit(proceed = false, attempts) }.exceptionOrNull()
            assertTrue("$failure", failure is GroupChangeDeclinedException)
            assertTrue(
                "a flow with a committed earlier step needs the refusal the user waited on",
                (failure as GroupChangeDeclinedException).refusal is GroupCommitUndelivered,
            )
            assertTrue(failure is CancellationException)
            assertEquals(listOf(Undelivered), asked)
            assertTrue(acknowledged.isEmpty())
            assertEquals(1, attempts.count)
        }

    @Test
    fun theSameRefusalTwiceIsReportedNotAskedAgain() =
        runTest {
            val second = GroupCatchingUp(GROUP)
            val attempts = scripted(GroupCatchingUp(GROUP), second)
            assertSame(second, runCatching { admit(proceed = true, attempts) }.exceptionOrNull())
            assertEquals(listOf(CatchingUp), asked)
            assertEquals(2, attempts.count)
        }

    @Test
    fun aHiddenCautionIsAskedBeforeAnythingIsAcknowledged() =
        runTest {
            val attempts = scripted(GroupCatchingUp(GROUP))
            val failure = runCatching { admitHiding(listOf(Wait), attempts) }.exceptionOrNull()
            assertTrue("$failure", failure is GroupChangeDeclinedException)
            assertEquals(listOf(listOf(CatchingUp, Undelivered)), sessions)
            assertTrue("consent was spent before every question was answered", acknowledged.isEmpty())
            assertEquals(1, attempts.count)
        }

    @Test
    fun continuingPastAHiddenCautionAcknowledgesBothBeforeOneRetry() =
        runTest {
            val attempts = scripted(GroupCatchingUp(GROUP))
            assertEquals("done", admitHiding(listOf(Continue), attempts))
            val both = listOf(CatchingUp, Undelivered)
            assertEquals(listOf(both), sessions)
            assertEquals(both, acknowledged)
            assertEquals(2, attempts.count)
        }

    @Test
    fun aCautionThatAppearsWhileTheUserAnswersIsAskedFirst() =
        runTest {
            val attempts = scripted(GroupCatchingUp(GROUP))
            var reads = 0
            val failure =
                runCatching {
                    admitHiding(listOf(Continue, Wait), attempts) {
                        if (++reads > 1) listOf(Undelivered) else emptyList()
                    }
                }.exceptionOrNull()
            assertTrue("$failure", failure is GroupChangeDeclinedException)
            assertEquals(listOf(listOf(CatchingUp), listOf(Undelivered)), sessions)
            assertTrue("the first answer was acknowledged before the second question", acknowledged.isEmpty())
            assertEquals(1, attempts.count)
        }

    @Test
    fun aChangeThatStoppedApplyingAcknowledgesNothing() =
        runTest {
            val attempts = scripted(GroupCatchingUp(GROUP))
            var wanted = true
            val failure =
                runCatching {
                    admitGroupChange(
                        ask = {
                            wanted = false
                            Continue
                        },
                        acknowledge = { acknowledged += it },
                        stillWanted = { wanted },
                        change = { attempts.attempt() },
                    )
                }.exceptionOrNull()
            assertTrue("$failure", failure is GroupChangeDeclinedException)
            assertTrue(acknowledged.isEmpty())
            assertEquals(1, attempts.count)
        }

    @Test
    fun onlyTheRetryAfterAcknowledgingIsMarkedAdmitted() =
        runTest {
            val attempts = scripted(GroupCatchingUp(GROUP))
            val admitted = mutableListOf<Boolean>()
            admitGroupChange(
                ask = { Continue },
                acknowledge = { acknowledged += it },
                change = {
                    admitted += isAdmittedGroupChange()
                    attempts.attempt()
                },
            )
            assertEquals(listOf(false, true), admitted)
            assertEquals("the marker leaked out of the retry", false, isAdmittedGroupChange())
        }

    @Test
    fun anUnaskableQuestionReportsTheRefusal() =
        runTest {
            val refusal = GroupCatchingUp(GROUP)
            val attempts = scripted(refusal)
            val failure =
                runCatching {
                    admitGroupChange({ Unavailable }, { acknowledged += it }) { attempts.attempt() }
                }.exceptionOrNull()
            assertSame(refusal, failure)
            assertTrue(acknowledged.isEmpty())
            assertEquals(1, attempts.count)
        }

    @Test
    fun acknowledgementAndRetryFinishTogetherDespiteCancellation() =
        runTest {
            val attempts = scripted(GroupCatchingUp(GROUP))
            val acknowledging = CompletableDeferred<Unit>()
            val run =
                async(start = CoroutineStart.UNDISPATCHED) {
                    admitGroupChange(
                        ask = { Continue },
                        acknowledge = {
                            acknowledging.await()
                            acknowledged += it
                        },
                        change = { attempts.attempt() },
                    )
                }
            run.cancel()
            acknowledging.complete(Unit)
            runCatching { run.await() }
            assertEquals(listOf(CatchingUp), acknowledged)
            assertEquals("the acknowledgement was left for some later change", 2, attempts.count)
        }

    @Test
    fun otherFailuresPassThroughWithoutAQuestion() =
        runTest {
            val other = NotGroupAdmin(GROUP)
            val attempts = scripted(other)
            assertSame(other, runCatching { admit(proceed = true, attempts) }.exceptionOrNull())
            assertTrue(asked.isEmpty())
            assertEquals(1, attempts.count)
        }

    @Test
    fun onlyTheAdvisoryRefusalsCarryACaution() {
        assertEquals(CatchingUp, GroupCatchingUp(GROUP).groupChangeCaution())
        assertEquals(Undelivered, GroupCommitUndelivered(GROUP).groupChangeCaution())
        assertNull(NotGroupAdmin(GROUP).groupChangeCaution())
    }

    @Test
    fun questionIsShownUntilAnsweredAndWithdrawnOnCancellation() =
        runTest {
            val confirmations = GroupChangeConfirmations()
            val answered = async(start = CoroutineStart.UNDISPATCHED) { confirmations.ask(CatchingUp, true, TARGET) }
            val question = checkNotNull(confirmations.pending)
            assertTrue(question.invite)
            assertEquals("the question names the change it is about", TARGET, question.target)
            question.answer(proceed = true)
            question.answer(proceed = false)
            assertTrue(answered.await())
            assertNull(confirmations.pending)
            val abandoned =
                async(start = CoroutineStart.UNDISPATCHED) { confirmations.ask(Undelivered, false, TARGET) }
            assertEquals(Undelivered, confirmations.pending?.caution)
            abandoned.cancel()
            yield()
            assertNull("a cancelled change left its question on screen", confirmations.pending)
        }

    @Test
    fun anotherChangeNeverAsksBetweenOneChangesQuestions() =
        runTest {
            val confirmations = GroupChangeConfirmations()
            val both = listOf(CatchingUp, Undelivered)
            val first = async(start = CoroutineStart.UNDISPATCHED) { confirmations.askAll(both, false, TARGET) }
            val other = TARGET.copy(title = "Book club")
            val second = async(start = CoroutineStart.UNDISPATCHED) { confirmations.ask(CatchingUp, false, other) }
            checkNotNull(confirmations.pending).answer(proceed = true)
            runCurrent()
            val next = checkNotNull(confirmations.pending)
            assertEquals(TARGET to Undelivered, next.target to next.caution)
            next.answer(proceed = false)
            runCurrent()
            assertEquals(other, confirmations.pending?.target)
            checkNotNull(confirmations.pending).answer(proceed = true)
            assertEquals(false, first.await())
            assertEquals(true, second.await())
        }

    @Test
    fun invitesGetTheStrongerCatchingUpWording() {
        val invite = groupChangeConfirmationText(CatchingUp, invite = true)
        val other = groupChangeConfirmationText(CatchingUp, invite = false)
        val undelivered = groupChangeConfirmationText(Undelivered, invite = true)
        assertEquals(R.string.group_change_catching_up_invite_message, invite.second)
        assertEquals(R.string.group_change_invite_anyway, invite.third)
        assertEquals(R.string.group_change_catching_up_message, other.second)
        assertEquals(R.string.group_change_undelivered_message, undelivered.second)
        assertEquals(R.string.group_change_continue_anyway, undelivered.third)
    }

    @Test
    fun aLastingRefusalGetsItsOwnUndeliveredWording() {
        val refused = groupChangeConfirmationText(Undelivered, invite = false, refused = true)
        val catchingUp = groupChangeConfirmationText(CatchingUp, invite = false, refused = true)
        assertEquals(R.string.group_change_refused_title, refused.first)
        assertEquals(R.string.group_change_refused_message, refused.second)
        assertEquals(R.string.group_change_continue_anyway, refused.third)
        assertEquals(R.string.group_change_catching_up_message, catchingUp.second)
    }

    private class Scripted(
        private val refusals: List<MarmotKitException>,
    ) {
        var count = 0
            private set

        fun attempt(): String {
            val refusal = refusals.getOrNull(count)
            count += 1
            if (refusal != null) throw refusal
            return "done"
        }
    }

    private fun scripted(vararg refusals: MarmotKitException) = Scripted(refusals.toList())

    private suspend fun admit(
        proceed: Boolean,
        attempts: Scripted,
    ): String =
        admitGroupChange(
            ask = { cautions ->
                asked += cautions
                if (proceed) Continue else Wait
            },
            acknowledge = { acknowledged += it },
            change = { attempts.attempt() },
        )

    private suspend fun admitHiding(
        answers: List<GroupChangeAnswer>,
        attempts: Scripted,
        hidden: (GroupChangeCaution) -> List<GroupChangeCaution> = {
            if (it == CatchingUp) listOf(Undelivered) else emptyList()
        },
    ): String =
        admitGroupChange(
            ask = { cautions ->
                sessions += listOf(cautions)
                answers[sessions.size - 1]
            },
            acknowledge = { acknowledged += it },
            hiddenBehind = { hidden(it) },
            change = { attempts.attempt() },
        )

    private companion object {
        const val GROUP = "0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a"
        val TARGET = GroupChangeTarget("alice", GROUP, runtimeGeneration = 0, title = "Weekend hikers")
    }
}
