package dev.ipf.whitenoise.android.ui.conversation

import org.junit.Assert.assertTrue

/** Samples the neighbouring bubble and the painted text from before acceptance through the live landing. */
internal fun assertContinuousSendTravel(
    expanded: Boolean,
    previousBubbleTops: List<Float>,
    flight: List<ComposerSendFlightGeometry>,
    sourceBaseline: Float,
) {
    assertMonotonicTravel("Previous bubble", previousBubbleTops)
    val baselines = listOf(sourceBaseline) + flight.map { checkNotNull(it.paintedTextBaseline) }
    assertMonotonicTravel("Outgoing text baseline", baselines)
    assertTrue(
        "The short message must rise into the transcript: $baselines",
        expanded || baselines.last() < sourceBaseline,
    )
    assertMonotonicTravel("Outgoing surface bottom", flight.map { it.bounds.bottom })
}

/** Checks cumulative retreat, including multiple subpixel reversals and changes in the first or last sampled frame. */
private fun assertMonotonicTravel(
    label: String,
    positions: List<Float>,
) {
    val direction = if (positions.last() >= positions.first()) 1f else -1f
    var furthest = direction * positions.first()
    for (position in positions) {
        val directed = direction * position
        assertTrue("$label reverses during the transition: $positions", directed >= furthest - 1f)
        furthest = maxOf(furthest, directed)
    }
}
