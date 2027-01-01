package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.state.ChatListItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises ownership around the actual canonical lookup/create/read state machine. */
@OptIn(ExperimentalCoroutinesApi::class)
class NewMessageSessionTest {
    @Test fun preparationCriticalPathIsMaximumOfParallelOperations() =
        runTest {
            val preparation =
                NewMessageRecipientPreparationCoordinator(this).prepare(
                    this,
                    preparationKey("target"),
                    prewarm = { delay(5_000) },
                    lookup = {
                        delay(5_000)
                        NewMessageDirectChatResolution(null, true)
                    },
                )
            advanceUntilIdle()
            assertEquals(5_000L, currentTime)
            assertTrue(preparation.directChatResolution().createRequired)
        }

    /**
     * Prevents duplicate work for an identical recipient key, confirming that preparing it twice returns the
     * same preparation with prewarm and lookup already running before either finishes and neither launched more
     * than once.
     */
    @Test fun stableRecipientStartsPrewarmAndLookupExactlyOnceInParallel() =
        runTest {
            val coordinator = NewMessageRecipientPreparationCoordinator(backgroundScope)
            val key = preparationKey("target")
            val prewarmStarted = CompletableDeferred<Unit>()
            val lookupStarted = CompletableDeferred<Unit>()
            val releasePrewarm = CompletableDeferred<Unit>()
            val releaseLookup = CompletableDeferred<Unit>()
            var prewarms = 0
            var lookups = 0
            val first =
                coordinator.prepare(
                    backgroundScope,
                    key,
                    prewarm = {
                        prewarms++
                        prewarmStarted.complete(Unit)
                        releasePrewarm.await()
                    },
                    lookup = {
                        lookups++
                        lookupStarted.complete(Unit)
                        releaseLookup.await()
                        NewMessageDirectChatResolution(null, true)
                    },
                )
            val second =
                coordinator.prepare(
                    backgroundScope,
                    key,
                    prewarm = { error("stable key must not restart prewarm") },
                    lookup = { error("stable key must not restart lookup") },
                )
            runCurrent()
            assertTrue(prewarmStarted.isCompleted)
            assertTrue(lookupStarted.isCompleted)
            assertSame(first, second)
            assertEquals(1, prewarms)
            assertEquals(1, lookups)
            releaseLookup.complete(Unit)
            assertTrue(first.directChatResolution().createRequired)
            releasePrewarm.complete(Unit)
            first.awaitCompletion()
        }

    /**
     * Verifies that advancing the chat-list revision invalidates a completed lookup requiring chat creation and
     * triggers a fresh lookup returning a known direct chat.
     */
    @Test fun newChatProjectionRevisionDiscardsCompletedNegativeLookup() =
        runTest {
            val coordinator = NewMessageRecipientPreparationCoordinator(backgroundScope)
            val key = preparationKey("target")
            val old =
                coordinator.prepare(backgroundScope, key, prewarm = {}, lookup = {
                    NewMessageDirectChatResolution(null, true)
                })
            runCurrent()
            val fresh =
                coordinator.prepare(backgroundScope, key.copy(chatRevision = 1L), prewarm = {}, lookup = {
                    NewMessageDirectChatResolution(item(), false)
                })
            runCurrent()
            assertNotSame(old, fresh)
            assertEquals("canonical", fresh.directChatResolution().item?.id)
        }

    /** A display-reference update and chat revisions preserve the recipient's pending or completed prewarm. */
    @Test fun chatRevisionRefreshesExistingChatWithoutRestartingRecipientPrewarm() =
        runTest {
            val coordinator = NewMessageRecipientPreparationCoordinator(backgroundScope)
            val key = preparationKey("target-hex")
            val releasePrewarm = CompletableDeferred<Unit>()
            var prewarms = 0
            var prewarmFinished = false
            var lookups = 0

            for (revision in 0L..3L) {
                val target = if (revision == 0L) key.targetReference else "target-npub"
                val ready = CompletableDeferred<NewMessageRecipientPreparation>()
                val lookupEffect =
                    backgroundScope.launch {
                        val preparation =
                            coordinator.prepare(
                                this,
                                key.copy(targetReference = target, chatRevision = revision),
                                prewarm = {
                                    prewarms++
                                    releasePrewarm.await()
                                    prewarmFinished = true
                                },
                                lookup = {
                                    lookups++
                                    NewMessageDirectChatResolution(item(), false)
                                },
                            )
                        ready.complete(preparation)
                        preparation.awaitCompletion()
                    }
                runCurrent()
                val preparation = ready.await()
                assertEquals(1, prewarms)
                assertEquals(revision.toInt() + 1, lookups)
                assertEquals("canonical", preparation.directChatResolution().item?.id)
                if (revision == 1L) {
                    releasePrewarm.complete(Unit)
                    preparation.awaitCompletion()
                }
                lookupEffect.cancelAndJoin()
            }
            assertTrue(prewarmFinished)
        }

    /**
     * Prevents a speculative prepared lookup that throws from failing user selection, confirming that selection
     * recovers via one fresh authoritative lookup returning the existing chat.
     */
    @Test fun failedPreparedLookupRetriesAuthoritativeLookupOnTap() =
        runTest {
            val preparation =
                NewMessageRecipientPreparationCoordinator(backgroundScope).prepare(
                    backgroundScope,
                    preparationKey("target"),
                    prewarm = {},
                    lookup = { error("transient lookup failure") },
                )
            runCurrent()
            var freshLookups = 0
            val result =
                preparedLookupOrFresh(preparation) {
                    freshLookups++
                    NewMessageDirectChatResolution(item(), false)
                }
            assertEquals(1, freshLookups)
            assertEquals("canonical", result.item?.id)
        }

    @Test fun retryChatRechecksAfterPreparedAndFirstTapLookupsAreUncertain() =
        runTest {
            val preparation =
                NewMessageRecipientPreparationCoordinator(backgroundScope).prepare(
                    backgroundScope,
                    preparationKey("target"),
                    prewarm = {},
                    lookup = { error("transient preparation failure") },
                )
            runCurrent()
            var freshLookups = 0
            val authoritativeLookup: suspend () -> NewMessageDirectChatResolution = {
                freshLookups++
                if (freshLookups == 1) {
                    NewMessageDirectChatResolution(null, false)
                } else {
                    NewMessageDirectChatResolution(item(), false)
                }
            }
            val firstTap = preparedLookupOrFresh(preparation, fresh = authoritativeLookup)
            val retryTap = preparedLookupOrFresh(preparation, fresh = authoritativeLookup)
            assertFalse(firstTap.createRequired)
            assertNull(firstTap.item)
            assertEquals("canonical", retryTap.item?.id)
            assertEquals(2, freshLookups)
        }

    @Test fun projectionChangesWhilePreparedLookupAwaitsSoTapUsesFreshLookup() =
        runTest {
            val release = CompletableDeferred<Unit>()
            var revision = 0L
            val preparation =
                NewMessageRecipientPreparationCoordinator(backgroundScope).prepare(
                    backgroundScope,
                    preparationKey("target"),
                    prewarm = {},
                    lookup = {
                        release.await()
                        NewMessageDirectChatResolution(null, true)
                    },
                )
            val attempt =
                async {
                    preparedLookupOrFresh(preparation, revisionMatches = { revision == 0L }) {
                        NewMessageDirectChatResolution(item(), false)
                    }
                }
            runCurrent()
            revision = 1L
            release.complete(Unit)
            assertEquals("canonical", attempt.await().item?.id)
        }

    /**
     * Protects an active caller when clearing the preparation cancels its pending lookup, confirming that the
     * caller survives the cancellation and recovers via one fresh lookup of an existing chat.
     */
    @Test fun canceledPreparationRetriesLookupWhileTapRemainsActive() =
        runTest {
            val coordinator = NewMessageRecipientPreparationCoordinator(backgroundScope)
            val preparation =
                coordinator.prepare(
                    backgroundScope,
                    preparationKey("target"),
                    prewarm = {},
                    lookup = { awaitCancellation() },
                )
            var freshLookups = 0
            val attempt =
                async {
                    preparedLookupOrFresh(preparation) {
                        freshLookups++
                        NewMessageDirectChatResolution(item(), false)
                    }
                }
            runCurrent()
            coordinator.clear()
            runCurrent()
            assertEquals("canonical", attempt.await().item?.id)
            assertEquals(1, freshLookups)
        }

    /** Resolving the same query to a different recipient cancels the previous prewarm and lookup. */
    @Test fun changedRecipientCancelsOldPreparationBeforeItsResultCanApply() =
        runTest {
            val coordinator = NewMessageRecipientPreparationCoordinator(backgroundScope)
            val oldKey = preparationKey("old")
            val oldPrewarmCancelled = CompletableDeferred<Unit>()
            val old =
                coordinator.prepare(
                    backgroundScope,
                    oldKey,
                    prewarm = {
                        try {
                            awaitCancellation()
                        } finally {
                            oldPrewarmCancelled.complete(Unit)
                        }
                    },
                    lookup = { awaitCancellation() },
                )
            runCurrent()
            val current =
                coordinator.prepare(
                    backgroundScope,
                    oldKey.copy(recipientId = "new", targetReference = "new"),
                    prewarm = {},
                    lookup = { NewMessageDirectChatResolution(item(), false) },
                )
            runCurrent()
            assertTrue(oldPrewarmCancelled.isCompleted)
            assertTrue(runCatching { old.directChatResolution() }.exceptionOrNull() is CancellationException)
            assertEquals("canonical", current.directChatResolution().item?.id)
        }

    /** A stale lookup cannot fall through to creation under the newly active account. */
    @Test fun accountSwitchDuringLookupNeverCreates() =
        runTest {
            var current = true
            val owner = NewMessageSession { current }
            val release = CompletableDeferred<Unit>()
            var creates = 0
            val attempt =
                async {
                    ownedAttempt(owner, lookup = {
                        release.await()
                        NewMessageDirectChatResolution(null, true)
                    }, create = {
                        creates++
                        "created"
                    })
                }
            try {
                runCurrent()
                current = false
                release.complete(Unit)
                assertTrue(runCatching { attempt.await() }.exceptionOrNull() is CancellationException)
                assertEquals(0, creates)
            } finally {
                release.complete(Unit)
                attempt.cancel()
                attempt.join()
            }
        }

    /** Leaving the screen does not stop a creation, but takes away its right to open the chat. */
    @Test fun leavingDuringCreateFinishesItWithoutOpening() =
        runTest {
            val owner = NewMessageSession { true }
            val release = CompletableDeferred<Unit>()
            val mayOpen = owner.captureOpening()
            var creates = 0
            var reads = 0
            val attempt =
                async {
                    ownedAttempt(owner, create = {
                        creates++
                        release.await()
                        "created"
                    }, read = {
                        reads++
                        item()
                    })
                }
            try {
                runCurrent()
                owner.dispose()
                release.complete(Unit)
                assertTrue(attempt.await() is StartChatAttemptResult.Open)
                assertEquals(1, creates)
                assertEquals(1, reads)
                assertFalse(mayOpen())
            } finally {
                release.complete(Unit)
                attempt.cancel()
                attempt.join()
            }
        }

    /** Late authoritative reads cannot produce an Open result after runtime teardown. */
    @Test fun teardownDuringProjectionCannotOpen() =
        runTest {
            var current = true
            val owner = NewMessageSession { current }
            val release = CompletableDeferred<Unit>()
            val attempt =
                async {
                    ownedAttempt(owner, read = {
                        release.await()
                        item()
                    })
                }
            try {
                runCurrent()
                current = false
                release.complete(Unit)
                assertTrue(runCatching { attempt.await() }.exceptionOrNull() is CancellationException)
            } finally {
                release.complete(Unit)
                attempt.cancel()
                attempt.join()
            }
        }

    /** Existing authoritative DM reuse does not reach create or projection callbacks. */
    @Test fun knownChatReusesNativeLookupResult() =
        runTest {
            val existing = item()
            val result =
                ownedAttempt(
                    NewMessageSession { true },
                    lookup = { NewMessageDirectChatResolution(existing, false) },
                    create = { error("existing DM must not create") },
                    read = { error("existing DM must not reload newly created projection") },
                ) as StartChatAttemptResult.Open
            assertEquals(existing, result.item)
            assertFalse(result.newlyCreated)
        }

    /** A projection retry preserves canonical ID and cannot create another group. */
    @Test fun canonicalProjectionRetrySkipsLookupAndCreate() =
        runTest {
            val ids = mutableListOf<String>()
            val result =
                ownedAttempt(
                    NewMessageSession { true },
                    retryId = "canonical",
                    lookup = { error("retry must use retained canonical ID") },
                    create = { error("retry must not create again") },
                    read = {
                        ids += it
                        item()
                    },
                )
            assertTrue(result is StartChatAttemptResult.Open)
            assertEquals(listOf("canonical"), ids)
        }

    /** Closing Friends leaves a chat started there, so it no longer opens, while New message stays usable. */
    @Test fun closingFriendsWithdrawsTheChatStartedThere() {
        val owner = NewMessageSession { true }
        owner.friendsOpen = true
        val mayOpen = owner.captureOpening()
        assertTrue(mayOpen())
        assertTrue(owner.closeFriends())
        assertFalse(mayOpen())
        assertTrue(owner.captureOpening()())
        assertFalse(owner.closeFriends())
    }

    /** An attempt queued before the account changed does not even look up a chat. */
    @Test fun replacedAccountBeforeAttemptDoesNoNativeWork() =
        runTest {
            val owner = NewMessageSession { false }
            val result = runCatching { ownedAttempt(owner, lookup = { error("must not lookup") }) }
            assertTrue(result.exceptionOrNull() is CancellationException)
        }

    /** Compose uses these same wrappers around existing lookup, native create and authoritative read. */
    private suspend fun ownedAttempt(
        owner: NewMessageSession,
        retryId: String? = null,
        lookup: suspend () -> NewMessageDirectChatResolution = { NewMessageDirectChatResolution(null, true) },
        create: suspend (String) -> String = { "canonical" },
        read: suspend (String) -> ChatListItem = { item() },
    ): StartChatAttemptResult {
        val creation = owner.captureCreation()
        return attemptOpenOrStartProfileChat(
            npub = "npub1target",
            progressHex = "b".repeat(64),
            recipientName = "Recipient",
            retryGroupIdHex = retryId,
            resolveDirectChat = { creation.value(lookup) },
            createGroup = { target -> creation.value { create(target) } },
            loadCreatedChatListItem = { id -> creation.value { read(id) } },
            displayName = { it },
        )
    }

    /** Reuses the existing native-projection fixture used by recipient-resolution regression tests. */
    private fun item() = dmChatItem("canonical", "a".repeat(64), null)

    /** A preparation key whose query and recipient are both [target]. */
    private fun preparationKey(target: String) =
        NewMessageRecipientPreparationKey(
            accountRef = "account",
            runtimeGeneration = 1,
            query = target,
            targetReference = target,
        )
}
