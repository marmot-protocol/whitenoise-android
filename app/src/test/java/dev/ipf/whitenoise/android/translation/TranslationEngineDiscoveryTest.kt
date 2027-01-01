package dev.ipf.whitenoise.android.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import androidx.test.core.app.ApplicationProvider
import app.offlinetranslator.aidl.ITranslationCallback
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.REPLY_MESSAGE_ID
import dev.ipf.whitenoise.android.translation.BoundTranslatorRequestTest.FakeTranslator
import dev.ipf.whitenoise.android.translation.ProviderDictation.ComposerTransition
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.security.cert.CertificateFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Discovery rejects unsupported identities before any message can reach the service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36])
class TranslationEngineDiscoveryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun absentEngineFailsClosedOnBothPackageManagerApiFamilies() {
        assertFailure(TranslationFailure.MISSING_ENGINE)
    }

    /** The publisher's compatible service is discovered at the floor and on newer releases. */
    @Test
    fun compatiblePublisherReleasesRemainAvailableWithTheUiPrivacyWarning() {
        val releases =
            listOf(
                "0.8.3" to 282L,
                "0.8.4" to 292L,
                "0.8.5" to 302L,
                "0.8.6" to 312L,
                "0.8.7" to 322L,
                "0.8.10" to 352L,
                "1.0.0" to 402L,
            )
        for ((version, code) in releases) {
            installEngine(version, code)
            val service = discoverOfflineTranslator(context)
            assertEquals(OFFLINE_TRANSLATOR_PACKAGE, service.component.packageName)
            assertEquals(code, service.identity.version)
            assertEquals(version, service.engineVersion)
        }
    }

    /** The reviewed Zapstore APK must be accepted by installed-package discovery. */
    @Test
    fun reviewedZapstoreReleaseIsAccepted() {
        val release = offlineTranslatorZapstoreRelease
        assertEquals(OFFLINE_TRANSLATOR_SIGNER, release.signer)
        installEngine(release.versionName, 322L)
        assertEquals(release.versionName, discoverOfflineTranslator(context).engineVersion)
    }

    @Test
    fun futureVersionWithAnotherSignerIsRejected() {
        installEngine("0.8.10", 352L, Signature(byteArrayOf(1, 2, 3)))
        assertFailure(TranslationFailure.UNVERIFIED_ENGINE)
    }

    @Test
    fun missingOrUnusableReleaseNameIsRejectedDespiteThePublisherSigner() {
        for (version in listOf(null, "dev", "0.8.2", "0.8.3-rc.1")) {
            installEngine(version, 332L)
            assertFailure(TranslationFailure.INCOMPATIBLE_ENGINE)
        }
    }

    @Test
    fun aNonExportedServiceCannotReceiveText() {
        installEngine("0.8.10", 352L, exported = false)
        assertFailure(TranslationFailure.INCOMPATIBLE_ENGINE)
    }

    @Test
    fun perfectUsesItsOwnSignerComponentAndReleaseFloor() {
        val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
        val signature = publisherSignature("perfect-translator-public.crt")
        installEngine("1.5.7", 15L, signature, provider = provider)
        assertFailure(TranslationFailure.INCOMPATIBLE_ENGINE, provider)
        installEngine("1.5.8", 16L, signature, provider = provider)
        val service = discoverOfflineTranslator(context, provider)
        assertEquals("app.offlinetranslator.service.OfflineTranslationService", service.component.className)
        assertEquals(
            TranslationEngineIdentity(PERFECT_TRANSLATOR_PACKAGE, PERFECT_TRANSLATOR_SIGNER, 16L),
            service.identity,
        )
        assertFailure(TranslationFailure.MISSING_ENGINE)
    }

    @Test
    fun davidSignerAndAnotherServiceInThePerfectPackageAreRejected() {
        val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
        installEngine("1.7.1", 23L, provider = provider)
        assertFailure(TranslationFailure.UNVERIFIED_ENGINE, provider)
        installEngine(
            "1.7.1",
            23L,
            publisherSignature("perfect-translator-public.crt"),
            provider = provider,
            serviceName = "app.offlinetranslator.OtherService",
        )
        assertFailure(TranslationFailure.INCOMPATIBLE_ENGINE, provider)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(sdk = [36])
    fun lastBinderCheckBlocksReselectedProviderAndRecalledDictation() =
        runBlocking {
            val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
            installEngine("1.7.1", 23L, publisherSignature("perfect-translator-public.crt"), provider = provider)
            val preferences = TranslationPreferences(context)
            preferences.selectProvider(provider)
            val service = BoundPerfectTranslatorRequestTest.TestService()
            val boundContext = TranslationSubmissionContext(context, service, provider)

            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                withTimeout(5_000L) {
                    val engine = selectedTranslationEngine(boundContext)
                    assertEquals("你好", engine.translate("First", "en", "es"))
                    boundContext.beforeWorkerRead.set {
                        preferences.selectProvider(TranslationProvider.OFFLINE_TRANSLATOR)
                        preferences.selectProvider(provider)
                    }
                    val failure = runCatching { engine.translate("Second", "en", "es") }.exceptionOrNull()
                    assertEquals(TranslationFailure.UNVERIFIED_ENGINE, (failure as? TranslationException)?.failure)
                    assertEquals(listOf("First", "en", "es"), service.submission)

                    val reselected = selectedTranslationEngine(boundContext)
                    val dictated =
                        async(start = CoroutineStart.LAZY) {
                            translateWhileDictationOriginCurrent({ true }, { true }) {
                                reselected.translate("Recalled", "en", "es")
                            }
                        }
                    boundContext.beforeWorkerRead.set { dictated.cancel() }
                    dictated.join()
                    assertTrue(dictated.isCancelled)
                    awaitTranslatorBinderWorkers()
                    assertEquals(listOf("First", "en", "es"), service.submission)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** App Lock can revoke a dictated Send while the Binder worker reads the provider choice. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(sdk = [36])
    fun lockingDuringTheFinalProviderReadKeepsDictationOffBinder() =
        runBlocking {
            val perfect = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
            val legacy = TranslationProvider.OFFLINE_TRANSLATOR
            installEngine("1.7.1", 23L, publisherSignature("perfect-translator-public.crt"), provider = perfect)
            installEngine("0.8.10", 352L, provider = legacy)
            val perfectService = BoundPerfectTranslatorRequestTest.TestService()
            val legacyService = FakeTranslator { _, reply -> reply.onTranslationResult("Hola") }

            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                for ((provider, service) in listOf(perfect to perfectService, legacy to legacyService)) {
                    withTimeout(5_000L) {
                        TranslationPreferences(context).selectProvider(provider)
                        val boundContext = TranslationSubmissionContext(context, service, provider)
                        val engine = selectedTranslationEngine(boundContext)
                        val unlocked = AtomicBoolean(true)
                        boundContext.beforeWorkerRead.set { unlocked.set(false) }

                        val result =
                            translateWhileDictationOriginCurrent(unlocked::get, unlocked::get) {
                                engine.translate("Private words", "en", "es")
                            }

                        assertFalse(unlocked.get())
                        assertNull(result)
                    }
                }
                assertNull(perfectService.submission)
                assertTrue(legacyService.submissions.isEmpty())
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** Time spent connecting or queuing cannot pause a session before Perfect has had a full inference budget. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(sdk = [36])
    fun perfectConnectionAndQueueDeadlinesRetryWhenTheRowsReturn() =
        withScheduledMain { clock, requests ->
            val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
            installEngine("1.7.1", 23L, publisherSignature("perfect-translator-public.crt"), provider = provider)
            TranslationPreferences(context).selectProvider(provider)
            val binds = AtomicInteger()
            val unbinds = AtomicInteger()
            val finishConnecting = CompletableDeferred<() -> Unit>()
            val delayedSubmission = AtomicBoolean()
            val slowSubmission = AtomicBoolean()
            val delayedService = BoundPerfectTranslatorRequestTest.TestService(reply = { delayedSubmission.set(true) })
            val slowService = BoundPerfectTranslatorRequestTest.TestService(reply = { slowSubmission.set(true) })
            val service = BoundPerfectTranslatorRequestTest.TestService()
            val boundContext =
                object : ContextWrapper(context) {
                    override fun bindService(
                        intent: Intent,
                        connection: ServiceConnection,
                        flags: Int,
                    ): Boolean {
                        when (binds.incrementAndGet()) {
                            1 ->
                                finishConnecting.complete {
                                    connection.onServiceConnected(checkNotNull(intent.component), delayedService)
                                }
                            2 -> connection.onServiceConnected(checkNotNull(intent.component), slowService)
                            else -> connection.onServiceConnected(checkNotNull(intent.component), service)
                        }
                        return true
                    }

                    override fun unbindService(connection: ServiceConnection) {
                        unbinds.incrementAndGet()
                    }
                }
            val client = OfflineTranslatorClient(boundContext)
            val deadline = { PerfectTranslationDeadline(clock.timeSource) }
            val stalledSession =
                ConversationTranslationSession(requests, { client }, { true }, perfectDeadline = deadline)
            val session = ConversationTranslationSession(requests, { client }, { true }, perfectDeadline = deadline)
            val first = TranslationSource("first", "First message", "es")
            val waiting = TranslationSource("waiting", "Second message", "es")
            val later = TranslationSource("later", "Third message", "es")
            stalledSession.requestAutomatic(listOf(first))
            clock.pumpIoUntil { finishConnecting.isCompleted }
            val queuedMs = provider.requestTimeoutMs * 2 / 3
            clock.advanceTimeBy(queuedMs)
            session.requestAutomatic(listOf(waiting))
            clock.runCurrent()
            assertTrue(waiting in session.pendingSources)
            assertEquals(1, binds.get())
            finishConnecting.getCompleted().invoke()
            clock.pumpIoUntil { delayedSubmission.get() }
            clock.advanceTimeBy(provider.requestTimeoutMs - queuedMs)
            clock.pumpIoUntil { slowSubmission.get() }
            assertNull(stalledSession.failure)
            assertNull(stalledSession.renditions[first])
            assertEquals(listOf(first.text, "", first.target), delayedService.submission)
            assertEquals(listOf(waiting.text, "", waiting.target), slowService.submission)

            clock.advanceTimeBy(queuedMs)
            clock.runCurrent()
            assertTrue(session.pendingSources.isEmpty())
            assertEquals(2, binds.get())
            assertEquals(2, unbinds.get())
            assertNull(session.failure)

            session.requestAutomatic(listOf(waiting))
            session.requestAutomatic(listOf(later))
            clock.pumpIoUntil { session.renditions[later] != null }
            assertEquals("你好", session.renditions[later]?.text)
            assertEquals(listOf(later.text, "", later.target), service.submission)
            assertNull(session.renditions[waiting])
            assertEquals(3, binds.get())

            session.rowExited(waiting)
            session.requestAutomatic(listOf(waiting))
            clock.pumpIoUntil { session.renditions[waiting] != null }
            assertEquals("你好", session.renditions[waiting]?.text)
            assertEquals(listOf(waiting.text, "", waiting.target), service.submission)
        }

    /** A bound service that never connects reports a timeout and pauses automatic translation. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(sdk = [36])
    fun neverConnectedPerfectProviderPausesAutomaticTranslationWithATimeout() =
        withScheduledMain { clock, requests ->
            val binds = AtomicInteger()
            val client = installedPerfectClient(listOf(null), binds)
            val session =
                ConversationTranslationSession(
                    requests,
                    { client },
                    { true },
                    perfectDeadline = { PerfectTranslationDeadline(clock.timeSource) },
                )
            val source = TranslationSource("stalled", "Original message", "es")
            session.requestAutomatic(listOf(source))
            clock.pumpIoUntil { binds.get() == 1 }
            assertTrue(source in session.pendingSources)

            clock.advanceTimeBy(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR.requestTimeoutMs)
            clock.runCurrent()
            assertEquals(TranslationFailure.TIMEOUT, session.failure)
            assertTrue(session.pendingSources.isEmpty())
            assertNull(session.renditions[source])

            session.requestAutomatic(listOf(TranslationSource("next", "Next message", "es")))
            clock.runCurrent()
            assertTrue(session.pendingSources.isEmpty())
            assertEquals(1, binds.get())
        }

    /** The third message uses its original budget and can retry when it scrolls back into view. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(sdk = [36])
    fun thirdMessageUsesOneDeadlineAcrossBothPerfectQueues() =
        withScheduledMain { clock, requests ->
            val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
            installEngine("1.7.1", 23L, publisherSignature("perfect-translator-public.crt"), provider = provider)
            TranslationPreferences(context).selectProvider(provider)
            val callbacks = List(3) { CompletableDeferred<ITranslationCallback>() }
            val services =
                callbacks.map { callback ->
                    BoundPerfectTranslatorRequestTest.TestService { callback.complete(it) }
                }
            val respondingService = BoundPerfectTranslatorRequestTest.TestService()
            val binds = AtomicInteger()
            val client = OfflineTranslatorClient(bindTestServices(services + respondingService, binds))
            val session =
                ConversationTranslationSession(
                    requests,
                    { client },
                    ownerCurrent = { true },
                    perfectDeadline = { PerfectTranslationDeadline(clock.timeSource) },
                )
            val first = TranslationSource("one", "First message", "es")
            val second = TranslationSource("two", "Second message", "es")
            val third = TranslationSource("three", "Third message", "es")
            session.requestAutomatic(listOf(first))
            clock.pumpIoUntil { callbacks[0].isCompleted }
            session.requestAutomatic(listOf(second))
            session.requestAutomatic(listOf(third))
            clock.runCurrent()
            assertEquals(setOf(first, second, third), session.pendingSources)
            assertEquals(1, binds.get())

            clock.finishPair(callbacks)
            assertEquals("Uno", session.renditions[first]?.text)
            assertEquals("Dos", session.renditions[second]?.text)
            assertEquals(listOf(third.text, "", third.target), services[2].submission)

            clock.advanceTimeBy(provider.requestTimeoutMs - clock.currentTime - 1L)
            assertEquals(setOf(third), session.pendingSources)
            clock.advanceTimeBy(1L)
            clock.runCurrent()
            assertTrue("The third message remains pending at 150 seconds", session.pendingSources.isEmpty())
            clock.pumpIoUntil { services[2].cancelled.isCompleted }
            assertEquals("active", services[2].cancelled.getCompleted())
            callbacks[2].getCompleted().onTranslationResult("active", "Late", "en")
            clock.runCurrent()
            assertNull(session.renditions[third])
            assertNull(session.failure)

            session.requestAutomatic(listOf(third))
            assertTrue(session.pendingSources.isEmpty())
            clock.runCurrent()
            assertEquals(3, binds.get())
            session.rowExited(third)
            session.requestAutomatic(listOf(third))
            clock.pumpIoUntil { session.renditions[third] != null }
            assertEquals(4, binds.get())
        }

    /** A dictated message waiting for Perfect's slot must still own its origin at Binder submission. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(sdk = [36])
    fun queuedDictationKeepsItsTextWhenTheOriginLocksBeforeSubmission() =
        withScheduledMain { clock, requests ->
            val blockerReply = CompletableDeferred<ITranslationCallback>()
            val blocker = BoundPerfectTranslatorRequestTest.TestService { blockerReply.complete(it) }
            val service = BoundPerfectTranslatorRequestTest.TestService()
            val binds = AtomicInteger()
            val client = installedPerfectClient(listOf(blocker, service), binds)
            val running = requests.async { client.translate("First", "", "es") }
            clock.pumpIoUntil { blockerReply.isCompleted }
            val dictation = ProviderDictation(requests, client)
            clock.pumpIoUntil { dictation.started }
            assertEquals(1, binds.get())

            dictation.originCurrent.set(false)
            blockerReply.getCompleted().onTranslationResult("active", "Uno", "en")
            clock.pumpIoUntil { dictation.blocked }
            assertEquals("Uno", running.await())
            dictation.assertKeptInDraft()
            assertNull(service.submission)
        }

    /** A queued Send survives a pause, an unmount, or a remount that still shows the captured translation choice. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(sdk = [36])
    fun queuedDictationSendsOnceAfterPauseUnmountOrRemount() =
        withScheduledMain { clock, requests ->
            for (transition in ComposerTransition.entries) {
                val blockerReply = CompletableDeferred<ITranslationCallback>()
                val blocker = BoundPerfectTranslatorRequestTest.TestService { blockerReply.complete(it) }
                val service = BoundPerfectTranslatorRequestTest.TestService()
                val binds = AtomicInteger()
                val client = installedPerfectClient(listOf(blocker, service), binds)
                val running = requests.async { client.translate("First", "", "es") }
                clock.pumpIoUntil { blockerReply.isCompleted }
                val dictation = ProviderDictation(requests, client, initialReply = REPLY_MESSAGE_ID)
                clock.pumpIoUntil { dictation.started }
                assertEquals(1, binds.get())

                dictation.leave(transition)
                blockerReply.getCompleted().onTranslationResult("active", "Uno", "en")
                clock.pumpIoUntil { dictation.sent.isNotEmpty() || dictation.blocked }
                assertEquals("Uno", running.await())
                assertEquals(transition.name, listOf("你好"), dictation.sent)
                assertEquals(listOf("Dictation", "", "es"), service.submission)
                assertEquals(2, binds.get())
            }
        }

    /** Dismissing a reply in the mounted composer leaves queued dictation in the draft before Binder submission. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(sdk = [36])
    fun queuedDictationKeepsItsTextWhenTheMountedReplyIsDismissed() =
        withScheduledMain { clock, requests ->
            val blockerReply = CompletableDeferred<ITranslationCallback>()
            val blocker = BoundPerfectTranslatorRequestTest.TestService { blockerReply.complete(it) }
            val submitted = CompletableDeferred<Unit>()
            val service = BoundPerfectTranslatorRequestTest.TestService { submitted.complete(Unit) }
            val binds = AtomicInteger()
            val client = installedPerfectClient(listOf(blocker, service), binds)
            val running = requests.async { client.translate("First", "", "es") }
            clock.pumpIoUntil { blockerReply.isCompleted }
            val dictation = ProviderDictation(requests, client, initialReply = REPLY_MESSAGE_ID)
            clock.pumpIoUntil { dictation.started }
            assertEquals(1, binds.get())

            dictation.currentReply.set(null)
            blockerReply.getCompleted().onTranslationResult("active", "Uno", "en")
            clock.pumpIoUntil { dictation.blocked || submitted.isCompleted }
            assertEquals("Uno", running.await())
            assertFalse("The translator received the abandoned reply", submitted.isCompleted)
            dictation.assertKeptInDraft()
        }

    /** The legacy Binder rechecks the detached origin when Android finally connects the service. */
    @Test
    @Config(sdk = [36])
    fun detachedDictationDoesNotSubmitToLegacyProviderAfterOriginChangesDuringBind() =
        withScheduledMain { clock, requests ->
            installEngine("0.8.10", 352L)
            TranslationPreferences(context).selectProvider(TranslationProvider.OFFLINE_TRANSLATOR)
            val connection = CompletableDeferred<(FakeTranslator) -> Unit>()
            val client = OfflineTranslatorClient(delayLegacyConnection(connection))
            val service = FakeTranslator { _, reply -> reply.onTranslationResult("Traducción") }
            val dictation = ProviderDictation(requests, client, mounted = false)
            clock.pumpIoUntil { connection.isCompleted }

            dictation.originCurrent.set(false)
            connection.await()(service)
            clock.pumpIoUntil { dictation.blocked }
            dictation.assertKeptInDraft()
            assertTrue(service.submissions.isEmpty())
        }

    /** Holds legacy service discovery at the Android connection callback without advancing virtual time. */
    private fun delayLegacyConnection(pending: CompletableDeferred<(FakeTranslator) -> Unit>): Context =
        object : ContextWrapper(context) {
            override fun bindService(
                intent: Intent,
                connection: ServiceConnection,
                flags: Int,
            ): Boolean {
                val component = checkNotNull(intent.component)
                pending.complete { service -> connection.onServiceConnected(component, service) }
                return true
            }

            override fun unbindService(connection: ServiceConnection) = Unit
        }

    /** Brief queueing must not hide an unresponsive provider that held the slot for the full inference budget. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(sdk = [36])
    fun silentProviderAfterAShortQueueSurfacesAsATimeout() =
        withScheduledMain { clock, requests ->
            val first = CompletableDeferred<ITranslationCallback>()
            val stalled = CompletableDeferred<ITranslationCallback>()
            val silent = BoundPerfectTranslatorRequestTest.TestService { stalled.complete(it) }
            val binds = AtomicInteger()
            val client =
                installedPerfectClient(
                    listOf(
                        BoundPerfectTranslatorRequestTest.TestService { first.complete(it) },
                        silent,
                    ),
                    binds,
                )
            val deadline = { PerfectTranslationDeadline(clock.timeSource) }
            val session = ConversationTranslationSession(requests, { client }, { true }, perfectDeadline = deadline)
            session.requestAutomatic(listOf(TranslationSource("one", "First", "es")))
            clock.pumpIoUntil { first.isCompleted }
            session.requestAutomatic(listOf(TranslationSource("two", "Second", "es")))
            clock.runCurrent()
            clock.advanceTimeBy(10_000L)
            first.getCompleted().onTranslationResult("active", "Uno", "en")
            clock.pumpIoUntil { stalled.isCompleted }

            clock.advanceTimeBy(119_999L)
            assertNull(session.failure)
            assertFalse(silent.cancelled.isCompleted)
            clock.advanceTimeBy(1L)
            clock.runCurrent()
            assertEquals(TranslationFailure.TIMEOUT, session.failure)
            clock.pumpIoUntil { silent.cancelled.isCompleted }
            assertEquals("active", silent.cancelled.getCompleted())
        }

    /** Exhausting the shared budget across multiple calls leaves only the current message untranslated. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(sdk = [36])
    fun protectedSpanFallbackCanExpireWithoutStoppingAutomaticTranslation() =
        withScheduledMain { clock, requests ->
            val callbacks = List(3) { CompletableDeferred<ITranslationCallback>() }
            val services =
                callbacks.map { callback -> BoundPerfectTranslatorRequestTest.TestService { callback.complete(it) } }
            val client =
                installedPerfectClient(services + BoundPerfectTranslatorRequestTest.TestService(), AtomicInteger())
            val session =
                ConversationTranslationSession(
                    requests,
                    { client },
                    { true },
                    perfectDeadline = { PerfectTranslationDeadline(clock.timeSource) },
                )
            val source = TranslationSource("one", "Visit https://example.com today", "es")
            session.requestAutomatic(listOf(source))
            clock.pumpIoUntil { callbacks[0].isCompleted }
            clock.advanceTimeBy(60_000L)
            callbacks[0].getCompleted().onTranslationResult("active", "No placeholder", "en")
            clock.pumpIoUntil { callbacks[1].isCompleted }
            clock.advanceTimeBy(60_000L)
            callbacks[1].getCompleted().onTranslationResult("active", "Visita", "en")
            clock.pumpIoUntil { callbacks[2].isCompleted }

            clock.advanceTimeBy(30_001L)
            assertTrue(session.pendingSources.isEmpty())
            assertNull(session.renditions[source])
            assertNull(session.failure)
            val next = TranslationSource("two", "Next message", "es")
            session.requestAutomatic(listOf(next))
            clock.pumpIoUntil { session.renditions[next] != null }
        }

    /** Installs the provider metadata and controls whether and how each bind completes. */
    private fun installedPerfectClient(
        services: List<BoundPerfectTranslatorRequestTest.TestService?>,
        binds: AtomicInteger,
    ): OfflineTranslatorClient {
        val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
        installEngine("1.7.1", 23L, publisherSignature("perfect-translator-public.crt"), provider = provider)
        TranslationPreferences(context).selectProvider(provider)
        return OfflineTranslatorClient(bindTestServices(services, binds))
    }

    /** Run only the session and its service connection on virtual Main so the Binder workers can make progress. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun withScheduledMain(test: suspend (TestCoroutineScheduler, CoroutineScope) -> Unit) =
        runBlocking {
            val clock = TestCoroutineScheduler()
            val dispatcher = StandardTestDispatcher(clock)
            val requests = CoroutineScope(SupervisorJob() + dispatcher)
            Dispatchers.setMain(dispatcher)
            try {
                test(clock, requests)
            } finally {
                requests.cancel()
                clock.runCurrent()
                Dispatchers.resetMain()
            }
        }

    /** Free the conversation slot at 100 seconds and Perfect's provider slot at 130 seconds. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestCoroutineScheduler.finishPair(callbacks: List<CompletableDeferred<ITranslationCallback>>) {
        advanceTimeBy(100_000L)
        callbacks[0].getCompleted().onTranslationResult("active", "Uno", "en")
        pumpIoUntil { callbacks[1].isCompleted }
        advanceTimeBy(30_000L)
        callbacks[1].getCompleted().onTranslationResult("active", "Dos", "en")
        pumpIoUntil { callbacks[2].isCompleted }
    }

    /** Bind successive requests to separate callbacks so the test can finish or stall each one independently. */
    private fun bindTestServices(
        services: List<BoundPerfectTranslatorRequestTest.TestService?>,
        binds: AtomicInteger,
    ): Context =
        object : ContextWrapper(context) {
            override fun bindService(
                intent: Intent,
                connection: ServiceConnection,
                flags: Int,
            ): Boolean {
                val service = services[binds.getAndIncrement()]
                if (service != null) connection.onServiceConnected(checkNotNull(intent.component), service)
                return true
            }

            override fun unbindService(connection: ServiceConnection) = Unit
        }

    /** Discovery and Binder use real workers. Pump Main without advancing simulated request deadlines. */
    private suspend fun TestCoroutineScheduler.pumpIoUntil(done: () -> Boolean) {
        withTimeout(5_000L) {
            while (!done()) {
                runCurrent()
                delay(10L)
            }
        }
    }

    private fun assertFailure(
        expected: TranslationFailure,
        provider: TranslationProvider = TranslationProvider.OFFLINE_TRANSLATOR,
    ) {
        val failure = assertThrows(TranslationException::class.java) { discoverOfflineTranslator(context, provider) }
        assertEquals(expected, failure.failure)
    }

    private fun installEngine(
        version: String?,
        code: Long,
        signature: Signature = publisherSignature(),
        exported: Boolean = true,
        provider: TranslationProvider = TranslationProvider.OFFLINE_TRANSLATOR,
        serviceName: String =
            when (provider) {
                TranslationProvider.OFFLINE_TRANSLATOR -> "$OFFLINE_TRANSLATOR_PACKAGE.AidlTranslationService"
                TranslationProvider.PERFECT_OFFLINE_TRANSLATOR ->
                    "$PERFECT_TRANSLATOR_PACKAGE.service.OfflineTranslationService"
            },
    ) {
        val application =
            ApplicationInfo().apply {
                packageName = provider.packageName
                enabled = true
            }
        val packages = shadowOf(context.packageManager)
        val intent = Intent(provider.action).setPackage(provider.packageName)
        packages.installPackage(
            PackageInfo().apply {
                packageName = provider.packageName
                versionName = version
                setLongVersionCode(code)
                applicationInfo = application
                signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
            },
        )
        packages.removeResolveInfosForIntent(intent, provider.packageName)
        packages.addResolveInfoForIntent(
            intent,
            ResolveInfo().apply {
                serviceInfo =
                    ServiceInfo().apply {
                        packageName = provider.packageName
                        name = serviceName
                        enabled = true
                        this.exported = exported
                        applicationInfo = application
                    }
            },
        )
    }
}

/** Use the actual public release certificate from the checked-in fixture. */
internal fun publisherSignature(file: String = "offline-translator-public.crt"): Signature =
    appModuleFile("src/test/resources/translation/$file").inputStream().use {
        Signature(CertificateFactory.getInstance("X.509").generateCertificate(it).encoded)
    }
