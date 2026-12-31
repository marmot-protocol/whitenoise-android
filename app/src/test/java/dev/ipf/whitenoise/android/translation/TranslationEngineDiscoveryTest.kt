package dev.ipf.whitenoise.android.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import androidx.test.core.app.ApplicationProvider
import app.offlinetranslator.aidl.ITranslationCallback
import dev.ipf.whitenoise.android.appModuleFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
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
    fun switchingAwayAndBackAtBinderSubmissionStopsTheSelectedEngineFromReceivingText() =
        runBlocking {
            val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
            installEngine("1.7.1", 23L, publisherSignature("perfect-translator-public.crt"), provider = provider)
            val preferences = TranslationPreferences(context)
            preferences.selectProvider(provider)
            val service = BoundPerfectTranslatorRequestTest.TestService()
            val switchOnWorkerRead = AtomicBoolean(false)
            val boundContext =
                object : ContextWrapper(context) {
                    override fun getApplicationContext(): Context = this

                    override fun getSharedPreferences(
                        name: String,
                        mode: Int,
                    ): SharedPreferences {
                        // Earlier package and preference checks run on Dispatchers.IO.
                        if (Thread.currentThread().name == "offline-translator-binder" &&
                            switchOnWorkerRead.compareAndSet(true, false)
                        ) {
                            preferences.selectProvider(TranslationProvider.OFFLINE_TRANSLATOR)
                            preferences.selectProvider(provider)
                        }
                        return super.getSharedPreferences(name, mode)
                    }

                    override fun bindService(
                        intent: Intent,
                        connection: ServiceConnection,
                        flags: Int,
                    ): Boolean {
                        connection.onServiceConnected(checkNotNull(intent.component), service)
                        return true
                    }

                    override fun unbindService(connection: ServiceConnection) = Unit
                }

            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                withTimeout(5_000L) {
                    val engine = selectedTranslationEngine(boundContext)
                    assertEquals("你好", engine.translate("First", "en", "es"))
                    switchOnWorkerRead.set(true)
                    val failure = runCatching { engine.translate("Second", "en", "es") }.exceptionOrNull()
                    assertEquals(TranslationFailure.UNVERIFIED_ENGINE, (failure as? TranslationException)?.failure)
                    assertEquals(listOf("First", "en", "es"), service.submission)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** A silent provider stalls its own session. An expired queued message can retry on its next appearance. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(sdk = [36])
    fun perfectQueueDeadlineRetriesWhenTheRowReturnsAndFullBudgetTimeoutSurfaces() =
        runBlocking {
            val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
            installEngine("1.7.1", 23L, publisherSignature("perfect-translator-public.crt"), provider = provider)
            TranslationPreferences(context).selectProvider(provider)
            val binds = AtomicInteger()
            val unbinds = AtomicInteger()
            val slowSubmission = AtomicBoolean()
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
                            1 -> Unit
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
            val clock = TestCoroutineScheduler()
            val dispatcher = StandardTestDispatcher(clock)
            val requests = CoroutineScope(SupervisorJob() + dispatcher)
            val stalledSession = ConversationTranslationSession(requests, { client }, ownerCurrent = { true })
            val session = ConversationTranslationSession(requests, { client }, ownerCurrent = { true })
            val first = TranslationSource("first", "First message", "es")
            val waiting = TranslationSource("waiting", "Second message", "es")
            val later = TranslationSource("later", "Third message", "es")
            Dispatchers.setMain(dispatcher)
            try {
                stalledSession.requestAutomatic(listOf(first))
                clock.pumpIoUntil { binds.get() == 1 }
                val queuedMs = provider.requestTimeoutMs * 2 / 3
                clock.advanceTimeBy(queuedMs)
                session.requestAutomatic(listOf(waiting))
                clock.runCurrent()
                assertTrue(waiting in session.pendingSources)
                assertEquals(1, binds.get())
                clock.advanceTimeBy(provider.requestTimeoutMs - queuedMs)
                clock.pumpIoUntil { slowSubmission.get() }
                assertEquals(TranslationFailure.TIMEOUT, stalledSession.failure)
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
            } finally {
                requests.cancel()
                clock.runCurrent()
                Dispatchers.resetMain()
            }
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
        services: List<BoundPerfectTranslatorRequestTest.TestService>,
        binds: AtomicInteger,
    ): Context =
        object : ContextWrapper(context) {
            override fun bindService(
                intent: Intent,
                connection: ServiceConnection,
                flags: Int,
            ): Boolean {
                connection.onServiceConnected(checkNotNull(intent.component), services[binds.getAndIncrement()])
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
