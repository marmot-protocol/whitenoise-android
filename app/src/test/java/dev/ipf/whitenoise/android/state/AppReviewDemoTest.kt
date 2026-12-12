package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID

/** Checks the resume contract against a native-shaped projection with two independently selected accounts. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AppReviewDemoTest {
    private val original = ReviewDemoAccount("original", "a".repeat(64), localSigning = true, signedOut = false)
    private val johnny = ReviewDemoAccount("johnny", "b".repeat(64), localSigning = true, signedOut = false)
    private val group = "c".repeat(64)

    private inner class DemoRun(
        private val scope: TestScope,
        val backend: FakeBackend,
        val store: MemoryStore,
    ) {
        val demo = AppReviewDemo(backend, store, scope, StandardTestDispatcher(scope.testScheduler))

        fun startAndSettle() {
            demo.start()
            scope.advanceUntilIdle()
        }

        fun clearAndSettle() {
            demo.clearSavedSetup()
            scope.advanceUntilIdle()
        }

        fun assertFailed(
            stage: ReviewDemoStage,
            problem: ReviewDemoProblem,
        ) = assertEquals(ReviewDemoStatus.Failed(stage, problem), demo.status)
    }

    private fun TestScope.newRun(
        checkpoint: ReviewDemoCheckpoint? = null,
        configure: FakeBackend.() -> Unit = {},
    ) = DemoRun(this, FakeBackend().apply(configure), MemoryStore(checkpoint))

    private fun TestScope.runDemo(
        checkpoint: ReviewDemoCheckpoint? = null,
        configure: FakeBackend.() -> Unit = {},
    ) = newRun(checkpoint, configure).apply { startAndSettle() }

    @Test
    fun initialReceiptLoadsAsynchronouslyIntoSnapshotState() =
        runTest {
            val saved = checkpoint(groupId = group, demoRef = johnny.ref, demoId = johnny.id, completed = true)
            val run = newRun(saved)
            assertEquals(ReviewDemoStatus.Idle, run.demo.status)
            assertFalse(run.demo.hasSavedSetup)
            advanceUntilIdle()
            assertEquals(ReviewDemoStatus.Ready(original.ref, group), run.demo.status)
            assertTrue(run.demo.hasSavedSetup)
            run.clearAndSettle()
            assertFalse(run.demo.hasSavedSetup)
            assertEquals(ReviewDemoStatus.Idle, run.demo.status)
        }

    @Test
    fun setupCreatesOneConversationAndVerifiesBothAccounts() =
        runTest {
            val run = newRun()
            val openings = mutableListOf<Pair<String, String>>()
            repeat(2) { run.demo.start { account, groupId -> openings += account to groupId } }
            advanceUntilIdle()
            assertEquals(ReviewDemoStatus.Ready(original.ref, group), run.demo.status)
            assertEquals(listOf(original.ref to group), openings)
            assertEquals(original.ref, run.backend.activeAccountRef)
            assertEquals(1, run.backend.accountCreates)
            assertEquals(1, run.backend.groupCreates)
            assertEquals(5, run.backend.messages.size)
            assertEquals(2, run.backend.reactionCreates)
            assertEquals(1, run.backend.inviteAccepts)
            val distinctTokens =
                run.backend.messages
                    .mapNotNull { it.token }
                    .distinct()
            assertEquals(5, distinctTokens.size)
            assertTrue(run.store.checkpoint?.completed == true)
        }

    @Test
    fun processResumeReusesCreatedAccountGroupAndClientTokens() =
        runTest {
            val token = "review-demo:$RUN_ID:original_greeting"
            val run =
                runDemo(checkpoint(demoRef = johnny.ref, demoId = johnny.id, groupId = group)) {
                    accountList += johnny
                    groupExists = true
                    messages +=
                        ReviewDemoMessage(
                            "first",
                            token,
                            original.id,
                            "Hi Johnny! Welcome to White Noise. 👋",
                            null,
                            emptyList(),
                        )
                }
            assertTrue(run.demo.status is ReviewDemoStatus.Ready)
            assertEquals(0, run.backend.accountCreates)
            assertEquals(0, run.backend.groupCreates)
            assertEquals(1, run.backend.messages.count { it.token == token })
            assertEquals(5, run.backend.messages.size)
            assertEquals(original.ref, run.backend.activeAccountRef)
        }

    @Test
    fun uncertainReactionIsNeverReplayed() =
        runTest {
            val run =
                runDemo(checkpoint(johnny.ref, johnny.id, group, setOf("johnny_like"))) {
                    accountList += johnny
                    groupExists = true
                }
            run.assertFailed(ReviewDemoStage.SendingDemo, ReviewDemoProblem.ReactionUncertain)
            assertEquals(0, run.backend.reactionCreates)
            assertEquals(original.ref, run.backend.activeAccountRef)
        }

    @Test
    fun missingOriginalFailsWithoutCreatingOrTakingOverAnAccount() =
        runTest {
            val run = runDemo(checkpoint()) { accountList.clear() }
            run.assertFailed(ReviewDemoStage.Preparing, ReviewDemoProblem.OriginalMissing)
            assertEquals(0, run.backend.accountCreates)
            assertEquals(0, run.backend.groupCreates)
            assertEquals(original.ref, run.backend.activeAccountRef)
        }

    @Test
    fun missingCrossAccountDeliveryNeverReportsReady() =
        runTest {
            val run = runDemo { crossDeliveryEnabled = false }
            run.assertFailed(ReviewDemoStage.AcceptingInvitation, ReviewDemoProblem.DeliveryTimedOut)
            assertEquals(original.ref, run.backend.activeAccountRef)
            assertEquals(2, run.backend.messages.size)
        }

    @Test
    fun secondOriginalMessageMustReachJohnnyBeforeReady() =
        runTest {
            val run = runDemo { blockedDeliveryStep = "original_privacy" }
            run.assertFailed(ReviewDemoStage.AcceptingInvitation, ReviewDemoProblem.DeliveryTimedOut)
            assertEquals(original.ref, run.backend.activeAccountRef)
            assertEquals(2, run.backend.messages.size)
        }

    @Test
    fun resumedPreexistingAccountIsRefusedBeforeAnyDemoMutation() =
        runTest {
            val unfinished = ReviewDemoAccount("unfinished", "d".repeat(64), localSigning = true, signedOut = false)
            val run =
                runDemo {
                    accountList += unfinished
                    resumedAccount = unfinished
                }
            run.assertFailed(ReviewDemoStage.CreatingAccount, ReviewDemoProblem.AmbiguousAccount)
            assertEquals(1, run.backend.accountCreates)
            assertEquals(0, run.backend.profilePublishes)
            assertTrue(run.backend.qualifications.isEmpty())
            assertEquals(0, run.backend.groupCreates)
            assertTrue(run.backend.messages.isEmpty())
            assertEquals(original.ref, run.backend.activeAccountRef)
            assertEquals(null, run.store.checkpoint?.demoRef)
            run.startAndSettle()
            run.assertFailed(ReviewDemoStage.CreatingAccount, ReviewDemoProblem.AmbiguousAccount)
            assertEquals(1, run.backend.accountCreates)
            run.clearAndSettle()
            assertEquals(ReviewDemoStatus.Idle, run.demo.status)
            assertEquals(null, run.store.checkpoint)
        }

    @Test
    fun resumedIdentityUnderANewRefIsRefused() =
        runTest {
            val unfinished = ReviewDemoAccount("unfinished", "d".repeat(64), localSigning = true, signedOut = false)
            val run =
                runDemo {
                    accountList += unfinished
                    resumedAccount = unfinished.copy(ref = "resumed-ref", id = unfinished.id.uppercase())
                }
            run.assertFailed(ReviewDemoStage.CreatingAccount, ReviewDemoProblem.AmbiguousAccount)
            assertEquals(0, run.backend.profilePublishes)
            assertTrue(run.backend.qualifications.isEmpty())
            assertEquals(0, run.backend.groupCreates)
        }

    @Test
    fun unrelatedSoleNewAccountIsNeverAdoptedByAResumedDemo() =
        runTest {
            val run = runDemo(checkpoint()) { accountList += johnny }
            run.assertFailed(ReviewDemoStage.CreatingAccount, ReviewDemoProblem.AmbiguousAccount)
            assertEquals(0, run.backend.profilePublishes)
            assertEquals(0, run.backend.groupCreates)
            assertEquals(0, run.backend.accountCreates)
        }

    @Test
    fun lostAccountCreateReplyDoesNotCreateAgainBeforeAccountAppears() =
        runTest {
            val run =
                runDemo {
                    loseAccountCreateReply = true
                    hideCreatedAccount = true
                }
            assertEquals(1, run.backend.accountCreates)
            run.assertFailed(ReviewDemoStage.CreatingAccount, ReviewDemoProblem.OperationFailed)
            run.startAndSettle()
            assertEquals(1, run.backend.accountCreates)
            assertEquals(0, run.backend.profilePublishes)
        }

    @Test
    fun lostCreateReplyReusesTheProjectedConversation() =
        runTest {
            val run = runDemo { loseGroupCreateReply = true }
            assertTrue(run.demo.status is ReviewDemoStatus.Ready)
            assertEquals(1, run.backend.groupCreates)
        }

    @Test
    fun lostProfileReplyUsesTheCachedPublishedProfileOnResume() =
        runTest {
            val run = runDemo { loseProfileReply = true }
            run.assertFailed(ReviewDemoStage.PublishingProfile, ReviewDemoProblem.OperationFailed)
            assertEquals(1, run.backend.profilePublishes)
            run.startAndSettle()
            assertTrue(run.demo.status is ReviewDemoStatus.Ready)
            assertEquals(1, run.backend.profilePublishes)
        }

    @Test
    fun acceptedMessageWithLostReplyIsNotPublishedTwiceOnResume() =
        runTest {
            val run = runDemo { loseFirstMessageReply = true }
            assertTrue(run.demo.status is ReviewDemoStatus.Failed)
            assertEquals(1, run.backend.messages.size)
            run.startAndSettle()
            assertTrue(run.demo.status is ReviewDemoStatus.Ready)
            val expectedToken = run.store.checkpoint?.token("original_greeting")
            assertEquals(1, run.backend.messages.count { it.token == expectedToken })
            assertEquals(5, run.backend.messages.size)
        }

    @Test
    fun changedRuntimeOwnerStopsSetupWithoutSwitchingBack() =
        runTest {
            val run = runDemo { changeOwnerOnCreate = true }
            run.assertFailed(ReviewDemoStage.CreatingAccount, ReviewDemoProblem.OwnerChanged)
            assertEquals(0, run.backend.groupCreates)
            assertEquals("other", run.backend.activeAccountRef)
        }

    @Test
    fun resumeFromUnrelatedActiveAccountNeverTakesOver() =
        runTest {
            val run = runDemo(checkpoint(demoRef = johnny.ref, demoId = johnny.id)) { activeAccountRef = "other" }
            run.assertFailed(ReviewDemoStage.Preparing, ReviewDemoProblem.OwnerChanged)
            assertEquals("other", run.backend.activeAccountRef)
            assertEquals(0, run.backend.groupCreates)
        }

    @Test
    fun cancellationLeavesAResumableReceiptAndRestoresOriginal() =
        runTest {
            val run = newRun { accountReady = false }
            run.demo.start()
            runCurrent()
            run.demo.cancel()
            advanceUntilIdle()
            run.assertFailed(ReviewDemoStage.CreatingAccount, ReviewDemoProblem.Interrupted)
            assertTrue(run.store.hasRecord)
            assertEquals(original.ref, run.backend.activeAccountRef)
            assertEquals(1, run.backend.accountCreates)
        }

    @Test
    fun activationRefreshFailureStillRestoresOriginalAccount() =
        runTest {
            val run = runDemo { failAfterFirstActivation = true }
            run.assertFailed(ReviewDemoStage.AcceptingInvitation, ReviewDemoProblem.OperationFailed)
            assertEquals(original.ref, run.backend.activeAccountRef)
        }

    @Test
    fun clearDeletesOnlyTheReceipt() =
        runTest {
            val run = runDemo()
            run.clearAndSettle()
            assertFalse(run.store.hasRecord)
            assertEquals(ReviewDemoStatus.Idle, run.demo.status)
            assertEquals(2, run.backend.accountList.size)
            assertEquals(5, run.backend.messages.size)
        }

    @Test
    fun encryptedReceiptSurvivesRecreationAndRejectsInvalidData() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteSharedPreferences("review-demo-test-secure")
        val provider = fixedKeyProvider(testAesKey())

        fun secureStore() = KeystoreSecureStore(context, "review-demo-test-secure", provider)
        val first = SecureReviewDemoStore(secureStore())
        val saved = checkpoint(demoRef = johnny.ref, demoId = johnny.id, groupId = group)
        first.save(saved)
        assertEquals(saved, SecureReviewDemoStore(secureStore()).load())
        val preferences = context.privatePrefs("review-demo-test-secure")
        val raw = preferences.all.values.joinToString()
        assertFalse(raw.contains(saved.originalId))
        assertFalse(raw.contains(saved.demoId!!))
        preferences.edit().putString("payload", "corrupt ciphertext").commit()
        val problem = assertThrows(ReviewDemoFailure::class.java) { first.load() }.problem
        assertEquals(ReviewDemoProblem.InvalidCheckpoint, problem)
        first.clear()
        assertFalse(first.hasRecord)
    }

    @Test
    fun legacyPlaintextReceiptMovesToEncryptedStorageBeforeResume() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteSharedPreferences("review-demo-migration-secure")
        context.clearPrefs("review-demo-migration-legacy")
        val legacy = context.privatePrefs("review-demo-migration-legacy")
        val encrypted = KeystoreSecureStore(context, "review-demo-migration-secure", fixedKeyProvider(testAesKey()))
        val saved = checkpoint(demoRef = johnny.ref, demoId = johnny.id, groupId = group)
        SecureReviewDemoStore(encrypted).save(saved)
        val json = encrypted.readAll().getValue("review_demo_checkpoint_v1")
        encrypted.clearDurably()
        legacy.edit().putString("review_demo_checkpoint_v1", json).commit()
        val migrating = SecureReviewDemoStore(encrypted, legacy)
        assertEquals(saved, migrating.load())
        assertFalse(legacy.contains("review_demo_checkpoint_v1"))
        assertEquals(saved, SecureReviewDemoStore(encrypted).load())
    }

    private fun checkpoint(
        demoRef: String? = null,
        demoId: String? = null,
        groupId: String? = null,
        reactions: Set<String> = emptySet(),
        completed: Boolean = false,
    ): ReviewDemoCheckpoint {
        val refs = setOf(original.ref)
        val orig = original
        return ReviewDemoCheckpoint(
            RUN_ID,
            orig.ref,
            orig.id,
            refs,
            demoRef = demoRef,
            demoId = demoId,
            groupId = groupId,
            reactionAttempts = reactions,
            completed = completed,
        )
    }

    private inner class FakeBackend : ReviewDemoBackend {
        override var activeAccountRef: String? = original.ref
        override var runtimeGeneration = 1
        override val foregroundReady = true
        val accountList = mutableListOf(original)
        val messages = mutableListOf<ReviewDemoMessage>()
        val deliveredMessageIds = mutableSetOf<String>()
        val qualifications = mutableListOf<String>()
        var groupExists = false
        var accountCreates = 0
        var groupCreates = 0
        var reactionCreates = 0
        var inviteAccepts = 0
        var profilePublishes = 0
        var profileStored = false
        var accountReady = true
        var crossDeliveryEnabled = true
        var blockedDeliveryStep: String? = null
        var resumedAccount: ReviewDemoAccount? = null
        var loseGroupCreateReply = false
        var changeOwnerOnCreate = false
        var loseFirstMessageReply = false
        var failAfterFirstActivation = false
        var loseProfileReply = false
        var loseAccountCreateReply = false
        var hideCreatedAccount = false

        private fun idOf(ref: String) = accountList.first { it.ref == ref }.id

        override suspend fun accounts() = accountList.filter { !hideCreatedAccount || it.ref == original.ref }

        override suspend fun createAccount(): ReviewDemoAccount {
            accountCreates++
            resumedAccount?.let { return it }
            accountList += johnny
            if (loseAccountCreateReply) {
                loseAccountCreateReply = false
                error("lost account response")
            }
            if (changeOwnerOnCreate) {
                activeAccountRef = "other"
                runtimeGeneration++
            }
            return johnny
        }

        override suspend fun qualifyAccount(ref: String) {
            qualifications += ref
        }

        override suspend fun accountNetworkReady(ref: String) = accountReady

        override suspend fun profilePublished(id: String) = profileStored

        override suspend fun publishProfile(ref: String) {
            profilePublishes++
            profileStored = true
            if (loseProfileReply) {
                loseProfileReply = false
                error("lost profile response")
            }
        }

        override suspend fun existingDirectConversation(
            ref: String,
            peerId: String,
        ) = group.takeIf { groupExists }

        override suspend fun createDirectConversation(
            ref: String,
            peerId: String,
        ): String {
            groupCreates++
            groupExists = true
            if (loseGroupCreateReply) error("lost response")
            return group
        }

        override suspend fun invitation(
            ref: String,
            groupId: String,
        ) = when {
            !groupExists -> null
            inviteAccepts == 0 -> ReviewDemoInvitation.Pending
            else -> ReviewDemoInvitation.Accepted
        }

        override suspend fun acceptInvitation(
            ref: String,
            groupId: String,
        ) {
            inviteAccepts++
        }

        override suspend fun timeline(
            ref: String,
            groupId: String,
        ) = messages.filter { it.sender == idOf(ref) || it.id in deliveredMessageIds }

        override suspend fun submitMessage(
            ref: String,
            groupId: String,
            text: String,
            replyTo: String?,
            token: String,
        ) {
            messages += ReviewDemoMessage("message-${messages.size}", token, idOf(ref), text, replyTo, emptyList())
            if (loseFirstMessageReply) {
                loseFirstMessageReply = false
                error("lost response")
            }
        }

        override suspend fun submitReaction(
            ref: String,
            groupId: String,
            targetId: String,
            emoji: String,
        ) {
            reactionCreates++
            val index = messages.indexOfFirst { it.id == targetId }
            val prior = messages[index]
            messages[index] = prior.copy(reactions = prior.reactions + ReviewDemoReaction(idOf(ref), emoji))
        }

        override suspend fun catchUp() {
            if (crossDeliveryEnabled && inviteAccepts > 0) {
                val blocked = blockedDeliveryStep
                deliveredMessageIds += messages.filterNot { it.token?.endsWith(":$blocked") == true }.map { it.id }
            }
        }

        override suspend fun activate(
            ref: String,
            stillOwned: () -> Boolean,
        ): Boolean {
            if (!stillOwned()) return false
            activeAccountRef = ref
            if (failAfterFirstActivation) {
                failAfterFirstActivation = false
                error("post-activation refresh failed")
            }
            return true
        }
    }

    private class MemoryStore(
        var checkpoint: ReviewDemoCheckpoint? = null,
    ) : ReviewDemoStore {
        override val hasRecord get() = checkpoint != null

        override fun load() = checkpoint

        override fun save(checkpoint: ReviewDemoCheckpoint) {
            this.checkpoint = checkpoint
        }

        override fun clear() {
            checkpoint = null
        }
    }

    private companion object {
        val RUN_ID: String = UUID.randomUUID().toString()
    }
}
