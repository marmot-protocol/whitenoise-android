package dev.ipf.whitenoise.android.ui.qr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Synthetic gravity traces near the production 40 ms sampling period. Pitch is the angle in the device's y–z plane
 * (0° upright portrait, 90° face up, 180° inverted portrait facing away); roll tilts gravity onto the x axis.
 */
class FlipToShowQrClassifierTest {
    @Test fun deliberateForwardFlipsFireOnceAfterTheDwell() {
        for (turnMillis in listOf(250L, 400L, 700L, 1_100L)) {
            for (startPitch in listOf(0f, 25f, 50f)) {
                val trace =
                    Trace()
                        .hold(startPitch, 400)
                        .turn(startPitch, 180f, turnMillis)
                val heldAt = trace.endMillis
                trace.hold(180f, 600)
                val fired = trace.fireTimes()
                assertEquals("turn=$turnMillis start=$startPitch", 1, fired.size)
                val delay = fired.single() - heldAt
                assertTrue("turn=$turnMillis start=$startPitch delay=$delay", delay in 120L..240L)
            }
        }
    }

    @Test fun naturalJitterRollAndAnImperfectEndPoseStillFire() {
        repeat(20) { seed ->
            val random = Random(seed)
            val trace =
                Trace(noiseDegrees = 3f, random = random)
                    .hold(35f, 300, roll = 8f)
                    .turn(35f, 160f + random.nextFloat() * 35f, 350L + random.nextLong(500L), roll = 12f)
                    .holdCurrent(500, roll = 10f)
            assertEquals("seed $seed", 1, trace.fireTimes().size)
        }
    }

    @Test fun sharingAtAnAngleStillOpensTheQr() {
        for (heldPitch in listOf(140f, 220f)) {
            val trace = Trace().hold(20f, 400).turn(20f, heldPitch, 650).hold(heldPitch, 500)
            assertEquals("held at $heldPitch°", 1, trace.fireTimes().size)
        }
    }

    @Test fun aShortForwardTipFromAReadingAngleOpensWithoutOvertilting() {
        for (startPitch in listOf(25f, 55f, 70f)) {
            for (endPitch in listOf(125f, 135f)) {
                for (roll in listOf(-42f, -36f, 0f, 36f, 42f)) {
                    val trace =
                        Trace(noiseDegrees = 2f)
                            .hold(startPitch, 320, roll)
                            .turn(startPitch, endPitch, 440, roll)
                    val heldAt = trace.endMillis
                    trace.hold(endPitch, 400, roll)
                    assertTrue(
                        "$startPitch° to $endPitch° at roll $roll°",
                        trace.fireTimes().singleOrNull()?.let { it - heldAt in 0L..240L } == true,
                    )
                }
            }
        }
    }

    @Test fun aSmallForwardTipThatStopsBeforeSharingDoesNotOpenTheQr() {
        val trace = Trace().hold(70f, 320).turn(70f, 99f, 360).hold(99f, 800)
        assertTrue(trace.fireTimes().isEmpty())
    }

    @Test fun shallowSharingHoldsOpenWithEitherWristAcrossSampleRates() {
        for (pitch in listOf(106f, 112f, 118f, 122f, 133f)) {
            for (roll in listOf(-42f, -24f, 0f, 24f, 42f)) {
                for (cadenceMillis in listOf(31L, 43L)) {
                    val trace =
                        Trace(noiseDegrees = 1.3f, sampleMillis = cadenceMillis)
                            .hold(38f, 100)
                            .turn(38f, pitch, 400, rollTo = roll)
                    val heldAt = trace.endMillis
                    trace.hold(pitch, 400, roll)
                    val delay = trace.fireTimes().singleOrNull()?.minus(heldAt)
                    assertTrue(
                        "pitch=$pitch roll=$roll cadence=$cadenceMillis delay=$delay",
                        delay != null && delay in 0L..260L,
                    )
                }
            }
        }
    }

    @Test fun shallowSharingToleratesBriefJitterAroundThePitchAndRollLimits() {
        for (roll in listOf(-42f, 42f)) {
            val trace =
                Trace()
                    .hold(38f, 320, roll)
                    .turn(38f, 106f, 400, roll)
                    .hold(103f, 40, roll * 45f / 42f)
                    .hold(109f, 40, roll)
                    .hold(106f, 40, roll)
            val heldAt = trace.endMillis
            trace.hold(106f, 400, roll)
            val delay = trace.fireTimes().singleOrNull()?.minus(heldAt)
            assertTrue("roll=$roll delay=$delay", delay != null && delay in 0L..260L)
        }
    }

    @Test fun wristRollDuringTheFlipCanSettleIntoInvertedPortrait() {
        for (direction in listOf(-1f, 1f)) {
            val trace =
                Trace()
                    .hold(20f, 300, roll = 10f * direction)
                    .turn(20f, 90f, 320, roll = 10f * direction, rollTo = 40f * direction)
                    .turn(90f, 180f, 320, roll = 40f * direction, rollTo = 28f * direction)
            val heldAt = trace.endMillis
            trace.hold(180f, 500, roll = 28f * direction)

            assertTrue(trace.fireTimes().single() - heldAt in 120L..240L)
        }
    }

    @Test fun wristRollCanStartBeforeThePhoneHasTippedForwardPastUpright() {
        val trace =
            Trace()
                .hold(20f, 300, roll = 10f)
                .turn(20f, 50f, 160, roll = 10f, rollTo = 40f)
                .turn(50f, 180f, 480, roll = 40f, rollTo = 20f)
        val heldAt = trace.endMillis
        trace.hold(180f, 500, roll = 20f)

        assertTrue(trace.fireTimes().single() - heldAt in 160L..500L)
    }

    @Test fun sharingDoesNotFinishWhenThePhoneStaysTooFarSideways() {
        val trace =
            Trace()
                .hold(20f, 300)
                .turn(20f, 165f, 480, rollTo = 42f)
                .turn(165f, 180f, 80, roll = 42f, rollTo = 47f)
                .hold(180f, 400, roll = 47f)
        assertTrue(trace.fireTimes().isEmpty())

        trace.rollTurn(47f, 40f, 180f, 160)
        val heldAt = trace.endMillis
        trace.hold(180f, 400, roll = 40f)
        val delay = trace.fireTimes().singleOrNull()?.minus(heldAt)
        assertTrue("settle delay=$delay", delay != null && delay in 0L..240L)
    }

    @Test fun reverseFlipThroughFaceDownNeverFires() {
        val trace = Trace().hold(20f, 300).turn(20f, -180f, 600).hold(-180f, 800)
        assertTrue(trace.fireTimes().isEmpty())
    }

    @Test fun sidewaysTurnIntoUpsideDownNeverFires() {
        // Rolling onto the side and over keeps the y–z pitch meaningless; the sideways limit rejects it.
        val trace =
            Trace()
                .hold(10f, 300)
                .turn(10f, 10f, 300, rollTo = 90f)
                .rollTurn(90f, 180f, 10f, 300)
                .hold(180f, 800)
        assertTrue(trace.fireTimes().isEmpty())
    }

    @Test fun shakingWalkingAndHandlingNeverFire() {
        val shake =
            Trace(noiseDegrees = 4f)
                .oscillate(center = 30f, amplitude = 35f, periodMillis = 300, durationMillis = 3_000)
        val walk =
            Trace(noiseDegrees = 2f)
                .oscillate(center = 20f, amplitude = 8f, periodMillis = 550, durationMillis = 5_000, roll = 6f)
        val pickUp = Trace().hold(90f, 500).turn(90f, 30f, 600).hold(30f, 800)
        val putDownFaceUp = Trace().hold(30f, 500).turn(30f, 90f, 500).hold(90f, 1_500)
        // Laying it face down by tipping forward passes inverted without holding still there.
        val putDownFaceDown = Trace().hold(30f, 500).turn(30f, 270f, 1_200).hold(270f, 1_500)
        val handling =
            listOf(
                "shake" to shake,
                "walk" to walk,
                "pick up" to pickUp,
                "face up" to putDownFaceUp,
                "face down" to putDownFaceDown,
            )
        for ((name, trace) in handling) {
            assertTrue(name, trace.fireTimes().isEmpty())
        }
    }

    @Test fun turningOnThroughInvertedWithoutSettlingNeverFires() {
        // Tipping on to lay the phone face down: a steady turn passes the inverted range without stopping there.
        for (degreesPerSecond in listOf(60, 70, 90, 120, 200)) {
            val millis = 250L * 1_000 / degreesPerSecond
            val trace = Trace().hold(20f, 300).turn(20f, 270f, millis).hold(270f, 1_000)
            assertTrue("$degreesPerSecond°/s", trace.fireTimes().isEmpty())
        }
        // Slowing to 35°/s through the inverted range is still a turn, not a hold.
        val slowing =
            Trace()
                .hold(20f, 300)
                .turn(20f, 148f, 1_280)
                .turn(148f, 155f, 200)
                .turn(155f, 270f, 1_000)
        assertTrue("slowing", slowing.fireTimes().isEmpty())
    }

    @Test fun shallowSlopedRestsAndBriefPausesWhilePuttingDownDoNotOpenTheQr() {
        for (roll in listOf(-35f, 0f, 35f)) {
            val faceUp = Trace().hold(30f, 320).turn(30f, 101f, 440, rollTo = roll).hold(101f, 500, roll)
            assertTrue("face up at roll=$roll", faceUp.fireTimes().isEmpty())
        }
        val faceDown =
            Trace()
                .hold(30f, 320)
                .turn(30f, 112f, 440)
                .hold(112f, 80)
                .turn(112f, 270f, 600)
                .hold(270f, 500)
        assertTrue("face down", faceDown.fireTimes().isEmpty())
    }

    @Test fun slowingNearTheSharingAngleDoesNotCountAsHolding() {
        val trace =
            Trace()
                .hold(20f, 320)
                .turn(20f, 140f, 600)
                .turn(140f, 146f, 240)
                .turn(146f, 270f, 720)
                .hold(270f, 800)
        assertTrue(trace.fireTimes().isEmpty())
    }

    @Test fun passingThroughTheShallowerSharingPoseDoesNotCountAsHolding() {
        for (pitch in listOf(115f, 121f)) {
            val trace =
                Trace(noiseDegrees = 0.5f)
                    .hold(55f, 320)
                    .turn(55f, 106f, 400)
                    .turn(106f, pitch, ((pitch - 106f) / 15f * 1_000).toLong())
                    .turn(pitch, 270f, 800)
            assertTrue("continues through $pitch", trace.fireTimes().isEmpty())
        }
    }

    @Test fun turningBackFromAShallowTipDoesNotOpenTheQrWhileReturning() {
        val trace =
            Trace()
                .hold(55f, 320)
                .turn(55f, 106f, 400)
                .turn(106f, 111f, 360)
                .turn(111f, 90f, 400)
                .hold(90f, 500)
        assertTrue(trace.fireTimes().isEmpty())
    }

    @Test fun aSlowTurnThroughADeeperPoseOnlyOpensAfterThePhoneStops() {
        val trace = Trace()
        for (pitch in listOf(20f, 60f, 100f, 125f, 125.6f, 126.2f, 126.8f, 127.4f)) {
            trace.hold(pitch, 40)
        }
        assertTrue(trace.fireTimes().isEmpty())

        val heldAt = trace.endMillis
        trace.hold(127.4f, 400)
        val delay = trace.fireTimes().singleOrNull()?.minus(heldAt)
        assertTrue("settle delay=$delay", delay != null && delay in 1L..240L)
    }

    @Test fun sidewaysTiltDoesNotHideAContinuingForwardTurn() {
        val trace =
            Trace()
                .hold(20f, 300, roll = 23f)
                .turn(20f, 178f, 400, roll = 23f)
                // Continue through inverted at 32°/s, even though the gravity vector moves only 5.9° over the dwell.
                .turn(178f, 184.4f, 200, roll = 23f)
                .turn(184.4f, 270f, 2_680, roll = 23f)
        assertTrue(trace.fireTimes().isEmpty())
    }

    @Test fun rollingWhileInvertedOnlyFiresAfterSettling() {
        val trace = Trace().hold(20f, 300).turn(20f, 180f, 400).rollTurn(0f, 20f, 180f, 200)
        assertTrue(trace.fireTimes().isEmpty())

        val lastRollSample = trace.endMillis
        trace.hold(180f, 400, roll = 20f)
        val delay = trace.fireTimes().single() - lastRollSample
        assertTrue("settle delay=$delay", delay in 120L..240L)
    }

    @Test fun theTurnDeadlineAppliesToTheFirstInvertedSample() {
        fun reachInvertedAfter(millis: Long) =
            Trace()
                .hold(20f, 300)
                .turn(20f, 70f, 160)
                .turn(70f, 99f, 40)
                .hold(99f, millis - 40)
                .hold(125f, 600)
        assertEquals("1,480 ms", 1, reachInvertedAfter(1_440).fireTimes().size)
        assertTrue("1,520 ms", reachInvertedAfter(1_480).fireTimes().isEmpty())
    }

    @Test fun startingInvertedNeedsUprightBeforeAFlipCounts() {
        assertTrue(Trace().hold(180f, 2_000).fireTimes().isEmpty())
        val rearmed =
            Trace()
                .hold(180f, 1_000)
                .turn(180f, 30f, 600)
                .hold(30f, 300)
                .turn(30f, 180f, 500)
                .hold(180f, 400)
        assertEquals(1, rearmed.fireTimes().size)
    }

    @Test fun holdingAfterFiringNeedsUprightBeforeFiringAgain() {
        val trace =
            Trace()
                .hold(20f, 300)
                .turn(20f, 180f, 500)
                .hold(180f, 3_000)
                .turn(180f, 100f, 300)
                .turn(100f, 180f, 300)
                .hold(180f, 600)
        assertEquals(1, trace.fireTimes().size)
        val again =
            trace
                .turn(180f, 20f, 500)
                .hold(20f, 300)
                .turn(20f, 180f, 500)
                .hold(180f, 600)
        assertEquals(2, again.fireTimes().size)
    }

    @Test fun tooSlowTooShortOrInterruptedAttemptsDoNotFire() {
        val slow = Trace().hold(20f, 300).turn(20f, 180f, 3_500).hold(180f, 800)
        val brief =
            Trace()
                .hold(20f, 300)
                .turn(20f, 180f, 400)
                .hold(180f, 120)
                .turn(180f, 30f, 400)
                .hold(30f, 400)
        val gap =
            Trace()
                .hold(20f, 300)
                .turn(20f, 100f, 250)
                .skip(400)
                .turn(100f, 180f, 250)
                .hold(180f, 800)
        val overshoot = Trace().hold(20f, 300).turn(20f, 240f, 600).hold(240f, 800)
        assertTrue("slow", slow.fireTimes().isEmpty())
        assertTrue("brief", brief.fireTimes().isEmpty())
        assertTrue("gap", gap.fireTimes().isEmpty())
        assertTrue("overshoot", overshoot.fireTimes().isEmpty())
        // An instant jump from upright to inverted has no observable direction.
        assertTrue(
            "jump",
            Trace()
                .hold(20f, 300)
                .hold(180f, 800)
                .fireTimes()
                .isEmpty(),
        )
    }

    @Test fun resetDropsAHalfFinishedFlip() {
        val classifier = FlipToShowQrClassifier()
        val first = Trace().hold(20f, 300).turn(20f, 150f, 400)
        first.samples.forEach { classifier.onSample(it.nanos, it.x, it.y, it.z) }
        classifier.reset()
        val rest = Trace(startMillis = first.endMillis + 40).hold(180f, 800)
        assertTrue(rest.samples.none { classifier.onSample(it.nanos, it.x, it.y, it.z) })
    }

    @Test fun nonGravityReadingsClearTheCandidate() {
        val classifier = FlipToShowQrClassifier()
        val start = Trace().hold(20f, 300).turn(20f, 150f, 300)
        start.samples.forEach { classifier.onSample(it.nanos, it.x, it.y, it.z) }
        // Keep the inverted direction so the magnitude check has to reject this sample.
        classifier.onSample((start.endMillis + 40) * 1_000_000L, 0f, -1f, 0f)
        val rest = Trace(startMillis = start.endMillis + 80).hold(180f, 800)
        assertTrue(rest.samples.none { classifier.onSample(it.nanos, it.x, it.y, it.z) })
    }

    private data class Sample(
        val millis: Long,
        val x: Float,
        val y: Float,
        val z: Float,
    ) {
        val nanos get() = millis * 1_000_000L
    }

    /** Builds a sampled trace from poses and linear movements between them. */
    private class Trace(
        private val noiseDegrees: Float = 0f,
        private val random: Random = Random(0),
        startMillis: Long = 1_000L,
        private val sampleMillis: Long = 40L,
    ) {
        val samples = mutableListOf<Sample>()
        private var now = startMillis
        private var lastPitch = 0f
        val endMillis get() = now - sampleMillis

        fun hold(
            pitch: Float,
            millis: Long,
            roll: Float = 0f,
        ) = apply { repeatFor(millis) { add(pitch, roll) } }

        fun holdCurrent(
            millis: Long,
            roll: Float = 0f,
        ) = hold(lastPitch, millis, roll)

        fun turn(
            from: Float,
            to: Float,
            millis: Long,
            roll: Float = 0f,
            rollTo: Float = roll,
        ) = apply {
            val steps = (millis / sampleMillis).coerceAtLeast(1)
            for (i in 1..steps) {
                val f = i.toFloat() / steps
                add(from + (to - from) * f, roll + (rollTo - roll) * f)
            }
        }

        /** Turns about the device's y axis: sideways onto the edge and over. */
        fun rollTurn(
            fromRoll: Float,
            toRoll: Float,
            pitch: Float,
            millis: Long,
        ) = apply {
            val steps = (millis / sampleMillis).coerceAtLeast(1)
            for (i in 1..steps) add(pitch, fromRoll + (toRoll - fromRoll) * i / steps)
        }

        fun oscillate(
            center: Float,
            amplitude: Float,
            periodMillis: Long,
            durationMillis: Long,
            roll: Float = 0f,
        ) = apply {
            val start = now
            repeatFor(durationMillis) {
                val phase = 2 * Math.PI * (now - start) / periodMillis
                add(center + amplitude * sin(phase).toFloat(), roll * cos(phase).toFloat())
            }
        }

        fun skip(millis: Long) = apply { now += millis }

        fun fireTimes(): List<Long> {
            val classifier = FlipToShowQrClassifier()
            return samples.filter { classifier.onSample(it.nanos, it.x, it.y, it.z) }.map { it.millis }
        }

        private fun repeatFor(
            millis: Long,
            block: () -> Unit,
        ) {
            repeat((millis / sampleMillis).toInt().coerceAtLeast(1)) { block() }
        }

        private fun add(
            pitch: Float,
            roll: Float,
        ) {
            val p = Math.toRadians((pitch + jitter()).toDouble())
            val r = Math.toRadians((roll + jitter()).toDouble())
            samples +=
                Sample(
                    millis = now,
                    x = (G * sin(r)).toFloat(),
                    y = (G * cos(r) * cos(p)).toFloat(),
                    z = (G * cos(r) * sin(p)).toFloat(),
                )
            lastPitch = pitch
            now += sampleMillis
        }

        private fun jitter(): Float = if (noiseDegrees == 0f) 0f else (random.nextFloat() * 2 - 1) * noiseDegrees

        private companion object {
            const val G = 9.81
        }
    }
}
