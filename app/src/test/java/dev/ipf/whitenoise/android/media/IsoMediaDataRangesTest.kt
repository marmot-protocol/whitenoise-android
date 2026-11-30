package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The `mdat` payload ranges a timed-metadata chunk must fall inside (#4345): the indexed lookup answers exactly as a
 * scan of every range would, and many empty `mdat` boxes no longer make each chunk check cost a pass over all of them.
 */
class IsoMediaDataRangesTest {
    /** Overlapping, unsorted, empty and touching ranges answer as a scan of every recorded range does. */
    @Test
    fun lookupMatchesAScanOfEveryRange() {
        val random = Random(4345)
        repeat(200) { round ->
            val ranges = MediaDataRanges()
            val recorded =
                List(random.nextInt(0, 40)) {
                    val start = random.nextLong(0, 200)
                    start to start + random.nextLong(0, 30)
                }
            recorded.forEach { (start, end) -> ranges.add(start, end) }
            repeat(300) {
                val start = random.nextLong(-5, 240)
                val end = start + random.nextLong(0, 40)
                val expected = recorded.any { (low, high) -> start >= low && end <= high }
                assertEquals("round $round [$start, $end)", expected, ranges.contains(start, end))
            }
        }
    }

    /** A range added after a lookup is found, and ranges past the cap are still never recorded. */
    @Test
    fun laterRangesAreIndexedAndTheCapStillApplies() {
        val ranges = MediaDataRanges()
        ranges.add(100, 200)
        assertTrue(ranges.contains(100, 200))
        assertEquals(false, ranges.contains(300, 301))
        ranges.add(300, 400)
        assertTrue(ranges.contains(300, 301))

        val capped = MediaDataRanges()
        repeat(1024) { capped.add(it * 10L, it * 10L + 5) }
        capped.add(20_000, 30_000)
        assertTrue(capped.contains(10_230, 10_235))
        assertEquals(false, capped.contains(20_000, 20_001))
    }

    /**
     * A timed-metadata track of many one-byte chunks after 1023 empty `mdat` boxes is cleaned in well under the bound.
     * The former linear scan took several seconds here; the bound leaves a wide margin for a slow CI machine.
     */
    @Test
    fun manyEmptyMediaDataBoxesDoNotSlowChunkChecks() {
        val chunks = 1_000_000
        val ftyp = isoBox("ftyp", ascii("isom"), beBytes(512, 4), ascii("isom"))
        val emptyMediaData = concat(*Array(1023) { isoBox("mdat") })
        val dataStart = ftyp.size + emptyMediaData.size + 8
        val mediaData = isoBox("mdat", ByteArray(chunks) { 0x41 })
        val offsets = ByteArray(8 + 4 * chunks)
        beBytes(chunks.toLong(), 4).copyInto(offsets, 4)
        for (chunk in 0 until chunks) beBytes((dataStart + chunk).toLong(), 4).copyInto(offsets, 8 + 4 * chunk)
        val time = beBytes(SYNTHETIC_TIME, 4)
        val sampleTable =
            isoBox(
                "stbl",
                isoFullBox("stsd", 0, 0, beBytes(0, 4)),
                isoFullBox("stsc", 0, 0, beBytes(1, 4), beBytes(1, 4), beBytes(1, 4), beBytes(1, 4)),
                isoFullBox("stsz", 0, 0, beBytes(1, 4), beBytes(chunks.toLong(), 4)),
                isoBox("stco", offsets),
            )
        val track =
            isoBox(
                "trak",
                isoBox(
                    "mdia",
                    isoFullBox("mdhd", 0, 0, time, time, beBytes(1000, 4), beBytes(1000, 4), ByteArray(4)),
                    isoFullBox("hdlr", 0, 0, ByteArray(4), ascii("meta"), ByteArray(12), ascii("\u0000")),
                    isoBox("minf", sampleTable),
                ),
            )
        val bytes = concat(ftyp, emptyMediaData, mediaData, isoBox("moov", movieHeader(), track))

        val started = System.nanoTime()
        val result = VideoMetadataScrubber.scrub(bytes)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("$result", result is VideoScrubResult.Scrubbed)
        assertEquals(chunks.toLong(), (result as VideoScrubResult.Scrubbed).summary.zeroedSampleBytes)
        assertTrue("took $elapsedMs ms", elapsedMs < TIME_BOUND_MS)
    }

    private companion object {
        const val TIME_BOUND_MS = 2_000L
    }
}
