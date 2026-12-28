package dev.ipf.whitenoise.android.media.sandbox

import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Controlled callbacks exercise the real owner; these tests do not attest Android process death. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, shadows = [BorrowedDescriptorStatShadow::class])
@Suppress("LargeClass") // Automatic-lane regressions share one exact process/descriptor lifetime fixture.
internal class AutomaticMediaBindingRecoveryTest : AutomaticMediaBindingTestBase() {
    /** Automatic Media Owner Survives Reset Until Its Exact Worker Dies. */
    @Test
    fun automaticMediaOwnerSurvivesResetUntilItsExactWorkerDies() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        val fields =
            listOf(
                "transport",
                "mediaTransport",
                "installedContext",
                "imageOwner",
                "mediaOwner",
                "lastIsolation",
                "lastAvIsolation",
            ).associateWith { IsolatedMediaDecoder::class.java.getDeclaredField(it).apply { isAccessible = true } }
        val previous = fields.mapValues { (_, field) -> field.get(IsolatedMediaDecoder) }
        val file = java.io.File.createTempFile("av-binding-", ".bin")
        var owner: IsolatedAutomaticAvTransport? = null
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            fields.filterKeys { it != "lastIsolation" }.values.forEach { it.set(IsolatedMediaDecoder, null) }
            IsolatedMediaDecoder.install(context)
            val lane = fields.getValue("mediaOwner").get(IsolatedMediaDecoder) as IsolatedAutomaticAvTransport
            owner = lane
            lane.javaClass
                .getDeclaredField("processWitnessFactory")
                .apply { isAccessible = true }
                .set(lane, context::processWitness)
            val firstCall = startAutomatic { lane.probe(file, 1, false) }.also { calls += it }
            val first = context.next()
            assertEquals(MediaAvDecodeService::class.java.name, context.serviceClasses.single())
            deliverAutomaticReply(first, success = true, processGone = false)
            assertTrue(firstCall.thread.isAlive)
            IsolatedMediaDecoder.clear()
            IsolatedMediaDecoder.install(context)
            IsolatedMediaDecoder.resetForAccount()
            assertTrue(lane === fields.getValue("mediaOwner").get(IsolatedMediaDecoder))
            firstCall.interruptAndJoin()
            assertNull(firstCall.result.get())
            assertNull(lane.probe(file, 1, false))
            assertEquals(1, context.bindings.size)
            first.remote.die()
            assertTrue(awaitAutomaticRelease(lane))
            val next = startAutomatic { lane.probe(file, 1, false) }.also { calls += it }
            val second = context.next()
            deliverAutomaticReply(second, success = true)
            next.join()
            assertTrue(next.result.get() is MediaProbe)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            IsolatedMediaDecoder.clear()
            owner?.close()
            fields.forEach { (name, field) -> field.set(IsolatedMediaDecoder, previous[name]) }
            file.delete()
        }
    }

    /** Automatic Source Refusals Are Bounded By Revision And Expiry And Healthy Source Recovers. */
    @Test
    fun automaticSourceRefusalsAreBoundedByRevisionAndExpiryAndHealthySourceRecovers() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        var clock = 1L
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            ) {
                clock
            }
        val file = java.io.File.createTempFile("av-refusal-", ".bin")
        val calls = mutableListOf<AutomaticCall>()

        /** Start one scripted automatic probe and retain its thread so cleanup can join the exact request. */
        fun request() = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
        try {
            file.writeBytes(byteArrayOf(1))
            val first = request()
            val firstWorker = context.next()
            deliverAutomaticReply(firstWorker, success = false)
            first.join()
            assertTrue("Initial worker must retire before testing its refusal", awaitAutomaticRelease(transport))
            assertNull(first.result.get())
            assertNull(transport.probe(file, 1, false))
            assertEquals(1, context.bindings.size)
            file.writeBytes(byteArrayOf(1, 2))
            val revised = request()
            deliverAutomaticReply(context.next(), success = false)
            revised.join()
            assertTrue("Revised worker must retire before the clock advances", awaitAutomaticRelease(transport))
            assertNull(transport.probe(file, 1, false))
            assertEquals(2, context.bindings.size)
            clock += MediaDecodePolicy.REFUSAL_TTL_MS
            val recovered = request()
            deliverAutomaticReply(context.next(), success = true)
            recovered.join()
            assertTrue(recovered.result.get() is MediaProbe)
            assertEquals(3, context.bindings.size)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            file.delete()
        }
    }

    /** Automatic Byte And Waveform Refusals Do Not Create A Second Worker For The Same Revision. */
    @Test
    fun automaticByteAndWaveformRefusalsDoNotCreateASecondWorkerForTheSameRevision() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            )
        val file = java.io.File.createTempFile("waveform-refusal-", ".bin")
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            val bytes = byteArrayOf(7, 8)
            val probe = startAutomatic { transport.probeBytes(bytes, 1, false) }.also { calls += it }
            deliverAutomaticReply(context.next(), success = false)
            probe.join()
            assertNull(transport.probeBytes(bytes, 1, false))
            assertEquals(1, context.bindings.size)
            val waveform = startAutomatic { transport.waveform(file) }.also { calls += it }
            deliverAutomaticReply(context.next(), success = false)
            waveform.join()
            assertNull(transport.waveform(file))
            assertEquals(2, context.bindings.size)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            file.delete()
        }
    }

    /** Missing Attestation And Contention Do Not Quarantine And Account Reset Clears Confirmed Refusal. */
    @Test
    fun missingAttestationAndContentionDoNotQuarantineAndAccountResetClearsConfirmedRefusal() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        val transport =
            IsolatedAutomaticAvTransport(context, "automatic_av", processWitnessFactory = context::processWitness)
        val file = java.io.File.createTempFile("av-reset-refusal-", ".bin")
        val calls = mutableListOf<AutomaticCall>()

        /** Start one scripted automatic probe and retain its thread so cleanup can join the exact request. */
        fun request() = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
        try {
            file.writeBytes(byteArrayOf(1))
            val unknown = request()
            val first = context.next()
            assertTrue(first.remote.decoded.await(2, TimeUnit.SECONDS))
            // Same-UID fake reply is deliberately untrusted; no source failure is established.
            assertFalse(first.remote.deliverHeldReply(Bundle()))
            assertTrue(unknown.thread.isAlive)
            unknown.interruptAndJoin()
            assertTrue(first.remote.retired.await(2, TimeUnit.SECONDS))
            assertNull(transport.probe(file, 1, false)) // Held worker admission, never a source refusal.
            assertEquals(1, context.bindings.size)
            first.remote.die()
            assertTrue(awaitAutomaticRelease(transport))
            val confirmed = request()
            deliverAutomaticReply(context.next(), success = false, retirementTransport = transport)
            confirmed.join()
            assertTrue(awaitAutomaticRelease(transport))
            assertNull(transport.probe(file, 1, false))
            assertEquals(2, context.bindings.size)
            transport.invalidateSession()
            transport.activateSession()
            val reset = request()
            deliverAutomaticReply(context.next(), success = true)
            reset.join()
            assertTrue(reset.result.get() is MediaProbe)
            assertEquals(3, context.bindings.size)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            file.delete()
        }
    }

    /** Automatic Final Reply Requires Synchronous Exact Kernel Pid. */
    @Test
    fun automaticFinalReplyRequiresSynchronousExactKernelPid() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            )
        val file = java.io.File.createTempFile("av-final-identity-", ".bin")
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            val call = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            val worker = context.next()
            assertTrue(worker.remote.decoded.await(2, TimeUnit.SECONDS))
            val receipt = IsolatedMediaDecoder.lastAvIsolation
            for ((synchronous, pid) in listOf(
                false to worker.remote.identityPid,
                true to worker.remote.identityPid + 1,
            )) {
                val identity =
                    org.robolectric.shadows.ShadowBinder.CallingIdentity
                        .newBuilder()
                        .setUid(worker.remote.identityUid)
                        .setPid(pid)
                        .setUserHandle(android.os.Process.myUserHandle())
                        .build()
                val previous =
                    org.robolectric.shadows.ShadowBinder
                        .setCallingIdentityForCurrentThread(identity)
                try {
                    val outcome = runCatching { worker.remote.deliverHeldReply(Bundle(), synchronous = synchronous) }
                    assertTrue(outcome.isFailure || outcome.getOrNull() == false)
                    org.junit.Assert.assertSame(receipt, IsolatedMediaDecoder.lastAvIsolation)
                    assertTrue(call.thread.isAlive)
                } finally {
                    org.robolectric.shadows.ShadowBinder
                        .setCallingIdentityForCurrentThread(previous)
                }
            }
            deliverAutomaticReply(worker, success = true)
            call.join()
            assertTrue(call.result.get() is MediaProbe)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            file.delete()
        }
    }

    /** Selected Uri Close Must Finish Before Another Automatic Source Can Bind. */
    @Test
    @Config(shadows = [BorrowedDescriptorStatShadow::class, SelectedAssetCloseResolverShadow::class])
    fun selectedUriCloseMustFinishBeforeAnotherAutomaticSourceCanBind() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            )
        val file = java.io.File.createTempFile("av-held-uri-close-", ".bin")
        val provider =
            HeldSourceProvider(file).apply {
                holdClose = true
                release.countDown()
            }
        val authority = "held.automatic.close"
        provider.attachInfo(
            context,
            android.content.pm
                .ProviderInfo()
                .apply { this.authority = authority },
        )
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            val first =
                startAutomatic {
                    transport.probeUri(context.contentResolver, Uri.parse("content://$authority/source"), 1)
                }.also { calls += it }
            assertTrue(provider.closeEntered.await(2, TimeUnit.SECONDS))
            val second = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            assertNull("Selected URI cleanup still owns automatic admission", context.poll(250))
            provider.closeRelease.countDown()
            deliverAutomaticReply(context.next(), success = true, retirementTransport = transport)
            first.join()
            deliverAutomaticReply(context.next(), success = true)
            second.join()
            assertTrue(first.result.get() is MediaProbe)
            assertTrue(second.result.get() is MediaProbe)
        } finally {
            provider.closeRelease.countDown()
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            file.delete()
        }
    }

    /** Selected Uri Close Failure Holds Across Account Reset Without Another Source Open. */
    @Test
    @Config(shadows = [BorrowedDescriptorStatShadow::class, SelectedAssetCloseResolverShadow::class])
    @Suppress("LongMethod") // Failure, account replacement and exact synthetic capability teardown are one fixture.
    fun selectedUriCloseFailureHoldsAcrossAccountResetWithoutAnotherSourceOpen() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            )
        val file = java.io.File.createTempFile("av-failed-uri-close-", ".bin")
        val provider =
            HeldSourceProvider(file).apply {
                failClose = true
                release.countDown()
            }
        val authority = "failed.automatic.close"
        provider.attachInfo(
            context,
            android.content.pm
                .ProviderInfo()
                .apply { this.authority = authority },
        )
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            val first =
                startAutomatic {
                    transport.probeUri(context.contentResolver, Uri.parse("content://$authority/source"), 1)
                }.also { calls += it }
            val failure = first.joinFailure()
            assertTrue(failure.stackTraceToString(), failure is java.io.IOException)
            transport.activateSession()
            val held =
                startAutomatic {
                    transport.probeUri(context.contentResolver, Uri.parse("content://$authority/source"), 1)
                }.also { calls += it }
            held.join()
            assertNull(held.result.get())
            assertEquals(1, provider.openCount)
            assertEquals(0, context.bindings.size)
        } finally {
            provider.failClose = false
            // Teardown closes only synthetic capabilities; the production ledger remains failed, never reset.
            val field =
                IsolatedAutomaticAvTransport::class.java.getDeclaredField("parentResources").apply {
                    isAccessible =
                        true
                }
            val resources = field.get(transport) as MediaParentResources
            val held = MediaParentResources::class.java.getDeclaredField("held").apply { isAccessible = true }

            @Suppress("UNCHECKED_CAST")
            val owners = synchronized(resources) { (held.get(resources) as Set<MediaParentResource<*>>).toList() }
            owners.forEach { runCatching { it.value.close() } }
            calls.forEach {
                it.thread.interrupt()
                it.thread.join(2000)
            }
            transport.close()
            file.delete()
        }
    }

    /** Late Account Ready Cannot Hand Off Input And New Uid Waits For Old Process Absence. */
    @Test
    fun lateAccountReadyCannotHandOffInputAndNewUidWaitsForOldProcessAbsence() {
        val context =
            BindingFixture(ApplicationProvider.getApplicationContext(), reply = false).apply {
                holdIdentity =
                    true
            }
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            )
        val file = java.io.File.createTempFile("av-late-ready-", ".bin")
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            val old = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            val worker = context.next()
            assertTrue(worker.remote.identityRequested.await(2, TimeUnit.SECONDS))
            transport.activateSession()
            old.join() // Revoking the READY wait must not spend the old caller's full deadline.
            assertNull(old.result.get())
            assertFalse(worker.remote.deliverIdentity()) // Late identity is usable only for exact old-process cleanup.
            assertEquals(0, worker.remote.requests)
            val held = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            held.join()
            assertNull(held.result.get())
            assertEquals(1, context.bindings.size)
            worker.remote.die()
            assertTrue(awaitAutomaticRelease(transport))
            val next = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            val replacement = context.next()
            assertTrue(replacement.remote.identityRequested.await(2, TimeUnit.SECONDS))
            replacement.remote.identityUid += 1
            replacement.remote.identityPid += 1
            assertTrue(replacement.remote.deliverIdentity())
            deliverAutomaticReply(replacement, success = true)
            next.join()
            assertTrue(next.result.get() is MediaProbe)
            assertEquals(replacement.remote.identityUid, IsolatedMediaDecoder.lastAvIsolation?.uid)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            file.delete()
        }
    }

    /** Automatic False Bind Needs One Successful Unbind Before Replacement. */
    @Test
    fun automaticFalseBindNeedsOneSuccessfulUnbindBeforeReplacement() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        context.acceptBind = false
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            )
        val file = java.io.File.createTempFile("av-false-bind-", ".bin")
        try {
            file.writeBytes(byteArrayOf(1))
            repeat(2) {
                val call = startAutomatic { transport.probe(file, 1, false) }
                call.join()
                assertNull(call.result.get())
                assertTrue(awaitAutomaticRelease(transport))
            }
            assertEquals(2, context.bindings.size)
            assertEquals(2, context.unbound.size)
            assertTrue(context.bindings.all { it.remote.requests == 0 })
        } finally {
            transport.close()
            file.delete()
        }
    }

    /** Automatic Unbind Failure Holds Even After Confirmed Process Absence. */
    @Test
    fun automaticUnbindFailureHoldsEvenAfterConfirmedProcessAbsence() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        context.failUnbind = true
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            )
        val file = java.io.File.createTempFile("av-unbind-refusal-", ".bin")
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            val first = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            deliverAutomaticReply(context.next(), success = true)
            assertTrue(first.thread.isAlive)
            first.interruptAndJoin()
            assertNull(first.result.get())
            // Drain asynchronous unbinding while requiring the failed cleanup to retain ownership.
            assertAutomaticHeldAfterUnbind(transport, context)
            val held = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            held.join()
            assertNull(held.result.get())
            assertEquals(1, context.bindings.size)
            assertEquals(1, context.unbound.size)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            transport.close()
            stopAutomaticObserver(transport)
            file.delete()
        }
    }

    /** Missing Ready Remains Held Across Binder Death And Reset Until Late Exact Calibration And Process Absence. */
    @Test
    fun missingReadyRemainsHeldAcrossBinderDeathAndResetUntilLateExactCalibrationAndProcessAbsence() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        context.holdIdentity = true
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            )
        val file = java.io.File.createTempFile("av-no-ready-", ".bin")
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            val first = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            val worker = context.next()
            assertTrue(worker.remote.identityRequested.await(2, TimeUnit.SECONDS))
            assertEquals(0, worker.remote.requests)
            worker.remote.dieBinderOnly()
            first.join()
            assertNull(first.result.get())
            assertEquals("An already-dead endpoint receives no RETIRE RPC", 1L, worker.remote.retired.count)
            assertAutomaticCleanupAcknowledged(transport)
            assertEquals(1, context.unbound.size)
            assertFalse(transport.isRequestDispatchedForTest())
            assertAutomaticRequestHeld(transport, file, calls)
            transport.activateSession()
            context.kernelErrnoOverride = android.system.OsConstants.ESRCH
            assertAutomaticRequestHeld(transport, file, calls)
            assertEquals(1, context.bindings.size)
            assertEquals(0, worker.remote.requests)
            // With no calibrated identity, even an injected ESRCH cannot prove which worker disappeared.
            context.kernelErrnoOverride = null
            assertTrue(worker.remote.processAlive)
            assertFalse(worker.remote.deliverIdentity())
            assertEquals(0, worker.remote.requests)
            assertFalse(transport.isRequestDispatchedForTest())
            assertAutomaticRequestHeld(transport, file, calls)
            assertEquals(1, context.bindings.size)
            worker.remote.processAlive = false // The already-dead Binder sends no second death notification.
            assertTrue(awaitAutomaticRelease(transport))
            val next = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            val replacement = context.next()
            assertTrue(replacement.remote.identityRequested.await(2, TimeUnit.SECONDS))
            replacement.remote.identityUid += 1
            replacement.remote.identityPid += 1
            assertTrue(replacement.remote.deliverIdentity())
            deliverAutomaticReply(replacement, success = true)
            next.join()
            assertTrue(next.result.get() is MediaProbe)
            assertEquals(2, context.bindings.size)
            assertEquals(1, replacement.remote.requests)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            stopAutomaticObserver(transport)
            file.delete()
        }
    }

    /** A retired binding still identifies a late endpoint before asking it to exit. */
    @Test
    fun accountResetBeforeConnectionIdentifiesLateEndpointBeforeRetirement() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), connect = false, reply = false)
        val transport = IsolatedAutomaticAvTransport(context, processWitnessFactory = context::processWitness)
        val file = java.io.File.createTempFile("av-late-connection-", ".bin")
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            val first = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            val old = context.next()
            transport.activateSession()
            first.join()
            assertNull(first.result.get())

            old.connection.onServiceConnected(context.component, old.remote)
            assertTrue(old.remote.retired.await(2, TimeUnit.SECONDS))
            assertEquals(0L, old.remote.identityRequested.count)
            assertEquals(0, old.remote.requests)
            old.remote.die()
            assertTrue(awaitAutomaticRelease(transport))

            val second = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            val replacement = context.next()
            replacement.connection.onServiceConnected(context.component, replacement.remote)
            assertTrue(replacement.remote.decoded.await(2, TimeUnit.SECONDS))
            replacement.remote.die()
            second.join()
        } finally {
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            stopAutomaticObserver(transport)
            file.delete()
        }
    }

    /** Driver Flags Permit Synchronous Identity While Oneway Cannot Release An Uncalibrated Worker. */
    @Test
    fun driverFlagsPermitSynchronousIdentityWhileOnewayCannotReleaseAnUncalibratedWorker() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        context.holdIdentity = true
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            )
        val file = java.io.File.createTempFile("av-identity-flags-", ".bin")
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            val first = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            val worker = context.next()
            assertTrue(worker.remote.identityRequested.await(2, TimeUnit.SECONDS))
            assertFalse(worker.remote.deliverIdentity(0x10 or IBinder.FLAG_ONEWAY))
            first.join()
            assertNull(first.result.get())
            assertEquals(0, worker.remote.requests)
            worker.remote.dieBinderOnly()
            context.kernelErrnoOverride = android.system.OsConstants.ESRCH
            assertAutomaticRequestHeld(transport, file, calls)
            assertEquals(1, context.bindings.size)
            assertFalse(transport.isRequestDispatchedForTest())
            // A late synchronous callback calibrates only cleanup; it never revives the retired request.
            context.kernelErrnoOverride = null
            assertFalse(worker.remote.deliverIdentity(0x10))
            worker.remote.processAlive = false
            assertTrue(awaitAutomaticRelease(transport))
            assertEquals(0, worker.remote.requests)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            stopAutomaticObserver(transport)
            file.delete()
        }
    }

    /** Failed Live Calibration Cannot Hand Off Input Or Release An Unknown Process. */
    @Test
    fun failedLiveCalibrationCannotHandOffInputOrReleaseAnUnknownProcess() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        context.kernelErrnoOverride = android.system.OsConstants.ESRCH
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            )
        val file = java.io.File.createTempFile("av-calibration-refusal-", ".bin")
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            val first = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            val worker = context.next()
            first.join()
            assertNull(first.result.get())
            assertEquals(0, worker.remote.requests)
            assertFalse(transport.isRequestDispatchedForTest())
            worker.remote.die()
            val held = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            held.join()
            assertNull(held.result.get())
            assertEquals(1, context.bindings.size)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            transport.close()
            // The synthetic always-ESRCH vendor fault deliberately leaves production ownership held.
            // End only this fixture's private observer thread; do not manufacture admission release.
            stopAutomaticObserver(transport)
            file.delete()
        }
    }

    /** Automatic Binder Death Cannot Copy Or Replace While Kernel Process Is Alive. */
    @Test
    fun automaticBinderDeathCannotCopyOrReplaceWhileKernelProcessIsAlive() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        val transport =
            IsolatedAutomaticAvTransport(
                context,
                "automatic_av",
                processWitnessFactory = context::processWitness,
            )
        val file = java.io.File.createTempFile("av-process-witness-", ".bin")
        val calls = mutableListOf<AutomaticCall>()
        try {
            file.writeBytes(byteArrayOf(1))
            val first = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            val worker = context.next()
            deliverAutomaticReply(worker, success = true, processGone = false)
            // A successful primitive reply and Binder death still cannot publish output.
            assertTrue(first.thread.isAlive)
            first.interruptAndJoin()
            assertNull(first.result.get())
            val held = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            held.join()
            assertNull(held.result.get())
            assertEquals(1, context.bindings.size)
            assertTrue(worker.remote.processAlive)
            worker.remote.die() // Only injected ESRCH can retire this exact generation.
            assertTrue(awaitAutomaticRelease(transport))
            val next = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            deliverAutomaticReply(context.next(), success = true)
            next.join()
            assertTrue(next.result.get() is MediaProbe)
            assertEquals(2, context.bindings.size)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            file.delete()
        }
    }

    /**
     * The worker is gone and unbound while the RETIRE call to it has not ended yet, which is when the operation ahead
     * returns. The next request holds its turn until that call ends instead of being refused.
     */
    @Test
    fun theNextRequestWaitsForTheRetireCallToAWorkerThatIsAlreadyGone() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        val transport =
            IsolatedAutomaticAvTransport(context, "automatic_av", processWitnessFactory = context::processWitness)
        val file = java.io.File.createTempFile("av-retire-call-", ".bin")
        val calls = mutableListOf<AutomaticCall>()
        val retireCall = CountDownLatch(1)
        try {
            file.writeBytes(byteArrayOf(1))
            val first = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            val worker = context.next()
            worker.remote.beforeRetire.set {
                worker.remote.retired.countDown()
                check(retireCall.await(10, TimeUnit.SECONDS))
            }
            deliverAutomaticReply(worker, success = true)
            first.join()
            assertTrue(first.result.get() is MediaProbe)
            val next = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
            assertNull("The RETIRE call still owns automatic admission", context.poll(250))
            assertTrue("The next request must hold its turn, not be refused", next.thread.isAlive)
            retireCall.countDown()
            deliverAutomaticReply(context.next(), success = true)
            next.join()
            assertTrue(next.result.get() is MediaProbe)
            assertEquals(2, context.bindings.size)
        } finally {
            retireCall.countDown()
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            file.delete()
        }
    }

    /**
     * The first file of a pair is answered, the second never is, and the shared worker's cleanup outlasts the
     * exchange. Neither result can be used, so each file retries alone, and both retries wait for the confirmed
     * retirement instead of being refused by the worker still on its way out.
     */
    @Test
    fun aPairCutShortByDelayedRetirementRetriesBothFiles() {
        val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
        val transport =
            IsolatedAutomaticAvTransport(context, "automatic_av", processWitnessFactory = context::processWitness)
        val scope = MediaTrustDomain.Conversation("pair-account", "pair-chat")
        val domain = checkNotNull(AutomaticAvDomain.received(scope, "a".repeat(64)))
        val files = listOf(1, 2).map { java.io.File.createTempFile("av-pair-$it-", ".bin") }
        val calls = mutableListOf<AutomaticCall>()

        /** Start one probe of the numbered file, with or without the shared domain, and keep it for cleanup. */
        fun request(
            file: Int,
            shared: Boolean,
        ) = startAutomatic { transport.probe(files[file], 1, false, domain.takeIf { shared }) }.also { calls += it }
        try {
            files.forEachIndexed { index, file -> file.writeBytes(ByteArray(index + 1) { 1 }) }
            val blocker = request(0, shared = false)
            val occupied = context.next()
            val leader = request(0, shared = true).also { awaitTimedWait(it.thread) }
            val follower = request(1, shared = true).also { awaitTimedWait(it.thread) }
            deliverAutomaticReply(occupied, success = true)
            blocker.join()

            val sharedWorker = context.next()
            assertTrue(sharedWorker.remote.decoded.await(2, TimeUnit.SECONDS))
            // Leave the pair less than its retirement reserve, so the missing second reply ends the exchange
            // while the scripted process is still alive.
            ShadowSystemClock.advanceBy(Duration.ofMillis(MediaDecodePolicy.DEADLINE_MS - PAIR_BUDGET_LEFT_MS))
            assertTrue(deliverFirstOfPair(sharedWorker))
            // The process may only die once the exchange has given up on it, or the pair would simply succeed.
            awaitExchangeEnded(transport)
            assertNull("No worker may start while the shared one is still retiring", context.poll(HELD_RETRY_MS))
            assertTrue("The answered leader must wait for that retirement", leader.thread.isAlive)
            assertTrue("The follower's retry must wait for that retirement", follower.thread.isAlive)

            sharedWorker.remote.die()
            repeat(2) {
                val retried = awaitNextBinding(context, transport)
                deliverAutomaticReply(retried, success = true)
                assertEquals("Each retry runs alone", 1, retried.remote.requests)
            }
            leader.join()
            follower.join()
            assertTrue("The leader's answered file is decoded again", leader.result.get() is MediaProbe)
            assertTrue(follower.result.get() is MediaProbe)
            assertEquals(4, context.bindings.size)
        } finally {
            calls.forEach { it.interruptAndJoin() }
            context.dieAll()
            transport.close()
            files.forEach { it.delete() }
        }
    }
}
