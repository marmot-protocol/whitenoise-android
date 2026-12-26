package dev.ipf.whitenoise.android.media.sandbox

import android.system.ErrnoException
import android.system.OsConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Injected kernel results prove the admission rule, not real Android process termination. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class KernelProcessWitnessTest {
    /** Only Calibrated Esrch Releases The Exact Process. */
    @Test
    fun onlyCalibratedEsrchReleasesTheExactProcess() {
        var errno = OsConstants.EPERM
        val witness =
            KernelProcessWitness(100, 200) { pid, signal ->
                assertEquals(201, pid)
                assertEquals(0, signal)
                if (errno != 0) throw ErrnoException("kill", errno)
            }
        assertTrue(witness.admit(101, 201))
        assertTrue(witness.acceptsUid(101))
        assertTrue(witness.acceptsCaller(101, 201))
        assertFalse(witness.acceptsCaller(101, 0))
        assertFalse(witness.acceptsCaller(101, 202))
        assertFalse(witness.acceptsUid(102))
        for (held in listOf(0, OsConstants.EPERM, OsConstants.EACCES, OsConstants.ENOSYS, OsConstants.EINVAL)) {
            errno = held
            assertFalse(witness.confirmedGone())
        }
        errno = OsConstants.ESRCH
        assertTrue(witness.confirmedGone())
        errno = OsConstants.EPERM // A reused PID cannot resurrect the original process after witnessed absence.
        assertTrue(witness.confirmedGone())
        assertFalse(witness.admit(102, 202))
    }

    /** Calibration Refuses Vendor Always Esrch And Unknown Syscalls. */
    @Test
    fun calibrationRefusesVendorAlwaysEsrchAndUnknownSyscalls() {
        for (errno in listOf(OsConstants.ESRCH, OsConstants.ENOSYS, OsConstants.EINVAL)) {
            val witness = KernelProcessWitness(100, 200) { _, _ -> throw ErrnoException("kill", errno) }
            assertFalse(witness.admit(101, 201))
            assertFalse(witness.acceptsUid(101))
            assertFalse(witness.confirmedGone())
        }
    }

    /** Invalid And Own Identities Never Invoke A Kernel Signal. */
    @Test
    fun invalidAndOwnIdentitiesNeverInvokeAKernelSignal() {
        var calls = 0
        val witness = KernelProcessWitness(100, 200) { _, _ -> calls++ }
        for ((uid, pid) in listOf(100 to 201, 101 to 200, 101 to 0, 101 to -1, 0 to 201)) {
            assertFalse(witness.admit(uid, pid))
        }
        assertEquals(0, calls)
        assertFalse(witness.confirmedGone())
    }

    /** A worker that never named itself is observed by the PIDs Android recorded, and may never answer a request. */
    @Test
    fun recordedProcessesAreWatchedUntilNoneIsLeft() {
        val present = mutableSetOf(1, 201, 202)
        val witness = witnessOf(present)
        assertTrue(witness.watchStopped(listOf(201, 202)))
        assertFalse(witness.identified())
        assertFalse(witness.acceptsUid(101))
        assertFalse(witness.acceptsCaller(101, 201))
        present -= 201
        assertFalse(witness.confirmedGone())
        present -= 202
        assertTrue(witness.confirmedGone())
    }

    /** Recorded PIDs prove nothing when they are unusable or when the kernel hides even init from this app. */
    @Test
    fun unusableRecordedProcessesAreNotWatched() {
        for (pids in listOf(emptyList(), listOf(0), listOf(-1, 201), listOf(200))) {
            val witness = witnessOf(setOf(1))
            assertFalse(witness.watchStopped(pids))
            assertFalse(witness.confirmedGone())
        }
        val blind = witnessOf(emptySet())
        assertFalse(blind.watchStopped(listOf(201)))
        assertFalse(blind.confirmedGone())
    }

    /** The worker's own identity outranks the record: a different named process must be gone as well. */
    @Test
    fun aNamedProcessIsObservedBesideTheRecordedOne() {
        val present = mutableSetOf(1, 202)
        val named = witnessOf(present)
        assertTrue(named.admit(101, 202))
        assertTrue(named.identified())
        assertFalse(named.watchStopped(listOf(201)))

        val late = witnessOf(present)
        assertTrue(late.watchStopped(listOf(201)))
        assertTrue(late.admit(101, 202))
        assertFalse(late.confirmedGone())
        present -= 202
        assertTrue(late.confirmedGone())
        assertTrue(named.confirmedGone())
    }

    /** A witness for UID 100 and PID 200 whose kernel knows exactly the processes in [present]. */
    private fun witnessOf(present: Set<Int>) =
        KernelProcessWitness(100, 200) { pid, _ ->
            throw ErrnoException("kill", if (pid in present) OsConstants.EPERM else OsConstants.ESRCH)
        }

    /** Binder Death And Account Replacement Wait For Kernel Absence And Cleanup. */
    @Test
    fun binderDeathAndAccountReplacementWaitForKernelAbsenceAndCleanup() {
        var alive = true
        val witness =
            KernelProcessWitness(100, 200) { _, _ ->
                throw ErrnoException("kill", if (alive) OsConstants.EPERM else OsConstants.ESRCH)
            }
        val lifetime = AvStreamLifetime()
        val admissions = AvStreamAdmissions<Any>()
        val old = Any()
        val epoch = admissions.epoch()
        admissions.reserve(AvStreamLane.Playback, epoch) { old }
        assertTrue(witness.admit(101, 201))
        lifetime.bindCompleted(true)
        lifetime.beginCall()
        lifetime.close()
        assertFalse(lifetime.beginUnbind()) // Close alone does not resolve an unexposed binding.
        lifetime.deathObserved()
        assertTrue(lifetime.beginUnbind())
        lifetime.unbindFinished(true)
        admissions.invalidateAll()
        assertFalse(witness.confirmedGone())
        assertFalse(lifetime.releasable())
        assertTrue(admissions.current(AvStreamLane.Playback, admissions.epoch()) === old)
        assertEquals(null, admissions.reserve(AvStreamLane.Playback, admissions.epoch()) { Any() })
        alive = false
        if (witness.confirmedGone()) lifetime.processGoneObserved()
        assertFalse(lifetime.releasable()) // Caller still owns its bounded raw-output copy.
        assertEquals(null, admissions.reserve(AvStreamLane.Playback, admissions.epoch()) { Any() })
        lifetime.endCall()
        assertTrue(lifetime.releasable())
        admissions.release(AvStreamLane.Playback, old)
        val replacement = Any()
        admissions.reserve(AvStreamLane.Playback, admissions.epoch()) { replacement }
        assertTrue(admissions.isCurrent(AvStreamLane.Playback, admissions.epoch(), replacement))
        val nextWitness = KernelProcessWitness(100, 200) { _, _ -> throw ErrnoException("kill", OsConstants.EPERM) }
        assertTrue(nextWitness.admit(102, 202))
        assertFalse(witness.acceptsUid(102))
        assertTrue(nextWitness.acceptsUid(102))
    }
}
