package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.ui.onboarding.SignUpController
import dev.ipf.whitenoise.android.ui.onboarding.SignUpProfileDraft
import dev.ipf.whitenoise.android.ui.onboarding.SignUpStage
import dev.ipf.whitenoise.android.ui.onboarding.setup.SETUP_TEST_ACCOUNT
import dev.ipf.whitenoise.android.ui.onboarding.setup.relayDecision
import dev.ipf.whitenoise.android.ui.onboarding.setup.relayPreviewSnapshot
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Exercises terminal failure with the production bootstrap, account lifetime, setup commands and profile form. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class StartupFailureOrderingTest : StoredChatsBeforeNativeStartTestBase() {
    /** Back detaches a held preview. Two finishers and bootstrap must wait for its discard before closing MDK. */
    @Test fun readinessFailureJoinsAnAlreadyClosingRelayPreviewBeforeShutdown() {
        val probe = StartupLifecycleProbe()
        withHeldStart(
            listOf(account(), account(SETUP_TEST_ACCOUNT)),
            onboarding = probe::snapshot,
            prepare = {
                it.startupProbe = probe
                failTheFirstStepBehindNativeStart(it)
            },
        ) { fixture, bootstrap ->
            val app = fixture.appState
            awaitPhase(fixture, AppPhase.Ready)
            val controller = openSetup(fixture)
            try {
                fixture.onMain {
                    withTimeout(TIMEOUT_MS) { controller.state.first { it.snapshot != null && !it.busy } }
                    controller.edit(OnboardingStepFfi.RELAYS, OnboardingActionFfi.EDIT_RELAYS, 3uL)
                }
                awaitMeanwhile("relay proposal entered native") { probe.previewEntered.count == 0L }
                val waiters =
                    fixture.onMain {
                        app.mutationsScope.launch(start = CoroutineStart.UNDISPATCHED) { app.accountSetup.close() }
                        assertNull(app.accountSetup.controller)
                        List(2) {
                            app.mutationsScope.async(start = CoroutineStart.UNDISPATCHED) {
                                runCatching { app.finishNativeStart() }
                            }
                        }
                    }
                fixture.allowRuntimeStart()
                awaitMeanwhile("start returned during the held preview") { app.nativeStart.hasReturned() }
                fixture.onMain { assertTrue(app.nativeStart.result().isSuccess) }
                assertFalse(waiters.any { it.isCompleted })
                probe.releasePreview.countDown()
                withTimeout(TIMEOUT_MS) { bootstrap.await() }
                fixture.onMain { withTimeout(TIMEOUT_MS) { waiters.forEach { assertTrue(it.await().isFailure) } } }
                assertEquals(listOf("preview", "discard", "shutdown"), probe.events)
                assertNull(probe.checkpoint.proposal)
                assertNull(app.marmotOrNull())
                assertTrue(app.phase is AppPhase.Failed)
            } finally {
                probe.releasePreview.countDown()
            }
        }
    }

    /** Inventory failure leaves MDK open. A new pending selection must not win while the old subscription drains. */
    @Test fun inventoryFailureRejectsSetupDuringDrainAndUntilExplicitRetry() {
        val probe = StartupLifecycleProbe()
        val failOnce = AtomicBoolean(true)
        probe.holdSubscriptionClose = true
        withHeldStart(
            listOf(account(), account(SETUP_TEST_ACCOUNT)),
            onboarding = probe::snapshot,
            onAccountsAfterStart = { if (failOnce.getAndSet(false)) error("inventory failed") },
            prepare = { it.startupProbe = probe },
        ) { fixture, bootstrap ->
            val app = fixture.appState
            awaitPhase(fixture, AppPhase.Ready)
            val controller = openSetup(fixture)
            fixture.onMain { withTimeout(TIMEOUT_MS) { controller.state.first { it.snapshot != null && !it.busy } } }
            try {
                fixture.allowRuntimeStart()
                awaitMeanwhile("setup reader is draining") { probe.closing.count == 0L }
                assertNull(app.accountSetup.controller)
                assertFalse(bootstrap.isCompleted)
                assertFalse(withTimeout(TIMEOUT_MS) { select(fixture, SETUP_TEST_ACCOUNT) })
            } finally {
                probe.releaseClose.countDown()
            }
            withTimeout(TIMEOUT_MS) { bootstrap.await() }
            assertSame(fixture.marmot, app.marmotOrNull())
            assertFalse(select(fixture, SETUP_TEST_ACCOUNT))
            assertNull(app.accountSetup.controller)
            assertTrue(app.phase is AppPhase.Failed)
            fixture.retryBootstrap()
            select(fixture, SETUP_TEST_ACCOUNT)
            assertEquals(SETUP_TEST_ACCOUNT, app.accountSetup.controller?.account)
            fixture.onMain { app.accountSetup.close() }
        }
    }

    /** Rows requested during subscription close cannot replace Retry once the failure is on screen. */
    @Test fun readyAccountChosenDuringDrainCannotPublishAfterFailure() {
        val probe = StartupLifecycleProbe()
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val failOnce = AtomicBoolean(true)
        probe.holdSubscriptionClose = true
        withHeldStart(
            listOf(account(), account(OTHER), account(SETUP_TEST_ACCOUNT)),
            onboarding = probe::snapshot,
            onAccountsAfterStart = { if (failOnce.getAndSet(false)) error("inventory failed") },
            prepare = { it.startupProbe = probe },
            onRows = {
                if (it == OTHER) {
                    reading.countDown()
                    check(resume.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                }
            },
        ) { fixture, bootstrap ->
            val app = fixture.appState
            awaitPhase(fixture, AppPhase.Ready)
            val controller = openSetup(fixture)
            fixture.onMain { withTimeout(TIMEOUT_MS) { controller.state.first { it.snapshot != null && !it.busy } } }
            try {
                fixture.allowRuntimeStart()
                awaitMeanwhile("setup reader is draining") { probe.closing.count == 0L }
                val selection = async { select(fixture, OTHER) }
                awaitMeanwhile("the ready account's rows are held") { reading.count == 0L }
                probe.releaseClose.countDown()
                withTimeout(TIMEOUT_MS) { bootstrap.await() }
                assertTrue(app.phase is AppPhase.Failed)
                resume.countDown()
                assertFalse(withTimeout(TIMEOUT_MS) { selection.await() })
                assertEquals(SELF, app.activeAccountRef)
                assertTrue(app.phase is AppPhase.Failed)
            } finally {
                probe.releaseClose.countDown()
                resume.countDown()
            }
        }
    }

    /** Without an upload service, only the accepted account should offer to retry its photo. */
    private suspend fun assertPhotoRetryBelongsToNewAccount(app: WhiteNoiseAppState) {
        awaitMeanwhile("the submitted photo can be retried") {
            app.signUpProfileDelivery.notice(OTHER) == SignUpProfileNotice.Retry
        }
        assertNull(app.signUpProfileDelivery.notice(SELF))
    }

    /** Reopen the saved selection without the first process's form, photo, or delivery owner. */
    private fun assertReopenedPhotoNotice(app: WhiteNoiseAppState) {
        assertNull(app.signUpProfileDelivery.notice(OTHER))
        val reopened =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = app.accounts,
                activeAccountRef = null,
            )
        assertEquals(OTHER, reopened.activeAccountRef)
        assertEquals(SignUpProfileNotice.Lost, reopened.signUpProfileDelivery.notice(OTHER))
        assertNull(reopened.signUpProfileDelivery.notice(SELF))
    }

    /** The stale form must leave the startup error visible while its accepted account retains the photo. */
    @Test fun acceptedIdentityCannotHideRetryAfterDelayedLinkCancellation() = delayedPhoto(retryFirst = false)

    /** Retry may clear the startup error before the accepted account can take over its photo. */
    @Test fun retryWhileLinkCancellationIsHeldKeepsTheAcceptedPhoto() = delayedPhoto(retryFirst = true)

    /** Submit a photo while a previous account still owns an unfinished link. */
    private fun submitLinkedProfilePhoto(app: WhiteNoiseAppState): SignUpController {
        app.unconfirmedLinkOwner = SELF to app.runtimeGeneration
        app.beginProfileSignUp()
        val photo = ImageUploadDraft(byteArrayOf(1, 2, 3), "image/jpeg", null, null, null)
        return checkNotNull(app.profileSignUpForPresentation).also {
            it.submit(SignUpProfileDraft("New", "", photo = photo))
        }
    }

    /** Exercise both orderings of Retry and link cleanup with the production form and startup coordinator. */
    private fun delayedPhoto(retryFirst: Boolean) {
        val probe = StartupLifecycleProbe()
        val reading = CountDownLatch(1)
        val failRead = CountDownLatch(1)
        val failOnce = AtomicBoolean(true)
        lateinit var stored: MutableList<AccountSummaryFfi>
        withHeldStart(
            listOf(account()),
            onRuntimeStart = { stored = it },
            onAccountsAfterStart = {
                if (failOnce.getAndSet(false)) {
                    reading.countDown()
                    check(failRead.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                    error("inventory failed after sign-up")
                }
            },
            prepare = { it.startupProbe = probe },
        ) { fixture, bootstrap ->
            val app = fixture.appState
            awaitPhase(fixture, AppPhase.Ready)
            fixture.createNamedIdentity = { account(OTHER).also { stored += it } }
            try {
                fixture.allowRuntimeStart()
                awaitMeanwhile("startup is reading inventory") { reading.count == 0L }
                val form = fixture.onMain { submitLinkedProfilePhoto(app) }
                awaitMeanwhile("previous link cancellation entered native") { probe.linkEntered.count == 0L }
                assertEquals(SELF, probe.cancelledAccount)
                assertEquals(OTHER, app.activeAccountRef)
                failRead.countDown()
                withTimeout(TIMEOUT_MS) { bootstrap.await() }
                assertTrue(app.phase is AppPhase.Failed)
                val retry = if (retryFirst) async { fixture.retryBootstrap() } else null
                if (retryFirst) {
                    awaitMeanwhile("Retry entered bootstrap") { !app.accountSetup.blockedUntilRetry }
                    assertNull(app.profileSignUpForPresentation)
                }
                assertReopenedPhotoNotice(app)
                probe.releaseLink.countDown()
                fixture.onMain { withTimeout(TIMEOUT_MS) { while (form.stage.busy) delay(1L) } }
                assertEquals(SignUpStage.OwnerChanged, form.stage)
                assertEquals(OTHER, form.acceptedIdentity?.label)
                assertEquals(OTHER, app.activeAccountRef)
                assertNull(app.profileSignUpForPresentation)
                assertPhotoRetryBelongsToNewAccount(app)
                if (retry == null) {
                    assertTrue(app.phase is AppPhase.Failed)
                    fixture.retryBootstrap()
                } else {
                    withTimeout(TIMEOUT_MS) { retry.await() }
                }
                assertEquals(SignUpProfileNotice.Retry, app.signUpProfileDelivery.notice(OTHER))
                assertEquals(AppPhase.Ready, app.phase)
                assertEquals(OTHER, app.activeAccountRef)
                assertEquals(1, app.accounts.count { it.label == OTHER })
            } finally {
                failRead.countDown()
                probe.releaseLink.countDown()
            }
        }
    }
}

/** Native boundaries held only by tests that explicitly attach this probe to the bootstrap fixture. */
internal class StartupLifecycleProbe {
    @Volatile var checkpoint = relayDecision()
    val events = CopyOnWriteArrayList<String>()
    val previewEntered = CountDownLatch(1)
    val releasePreview = CountDownLatch(1)
    val closing = CountDownLatch(1)
    val releaseClose = CountDownLatch(1)
    val linkEntered = CountDownLatch(1)
    val releaseLink = CountDownLatch(1)

    @Volatile var holdSubscriptionClose = false

    @Volatile var cancelledAccount: String? = null

    /** Supplies only the pending profile's native checkpoint. */
    fun snapshot(label: String): OnboardingSnapshotFfi? = checkpoint.takeIf { label == SETUP_TEST_ACCOUNT }

    /** Simulates a command accepted by MDK whose return has not reached the editor. */
    fun preview(): OnboardingSnapshotFfi {
        checkpoint = relayPreviewSnapshot()
        events += "preview"
        previewEntered.countDown()
        check(releasePreview.await(15, TimeUnit.SECONDS))
        return checkpoint
    }

    /** Records the actual native cancellation requested by the setup client. */
    fun discard(): OnboardingSnapshotFfi {
        events += "discard"
        checkpoint = relayDecision().copy(revision = 5uL)
        return checkpoint
    }

    /** Captures shutdown ordering against proposal cancellation. */
    fun shutdown() {
        events += "shutdown"
    }

    /** Allows a new picker selection while the previous controller is detached. */
    fun subscriptionClosed() {
        if (!holdSubscriptionClose) return
        closing.countDown()
        check(releaseClose.await(15, TimeUnit.SECONDS))
    }

    /** Holds accepted identity completion while the startup account inventory fails independently. */
    fun cancelLink(account: String): DeviceLinkSnapshotFfi {
        cancelledAccount = account
        linkEntered.countDown()
        check(releaseLink.await(15, TimeUnit.SECONDS))
        return DeviceLinkSnapshotFfi(null, emptyList(), emptyList(), false)
    }
}
