package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.Properties

class AppRevisionTest {
    /** The packaged resource matches the runtime values exposed by [AppRevision]. */
    @Test
    fun packagedResourcePopulatesAppRevisionProperties() {
        val stream = AppRevision::class.java.classLoader?.getResourceAsStream(AppRevision.RESOURCE_PATH)
        assertNotNull("Expected ${AppRevision.RESOURCE_PATH} on unit-test classpath", stream)
        val properties = stream!!.use(AppRevision::loadFromStream)
        assertEquals(AppRevision.shortShaFrom(properties), AppRevision.SHORT_SHA)
        assertEquals(AppRevision.fullShaFrom(properties), AppRevision.FULL_SHA)
        assertEquals(AppRevision.sourcePrFrom(properties), AppRevision.SOURCE_PR)
    }

    /** Parsing reads explicit SHA and PR metadata and falls back safely when absent. */
    @Test
    fun parsesExplicitMetadataAndAppliesDefaults() {
        val encoded =
            "short_sha=1234567\nfull_sha=1234567890abcdef1234567890abcdef12345678\nsource_pr=6518\n"
                .toByteArray(StandardCharsets.UTF_8)
        val parsed = AppRevision.loadFromStream(ByteArrayInputStream(encoded))
        assertEquals("1234567", AppRevision.shortShaFrom(parsed))
        assertEquals("1234567890abcdef1234567890abcdef12345678", AppRevision.fullShaFrom(parsed))
        assertEquals("6518", AppRevision.sourcePrFrom(parsed))

        val empty = Properties()
        assertEquals("local", AppRevision.shortShaFrom(empty))
        assertEquals("", AppRevision.fullShaFrom(empty))
        assertEquals("", AppRevision.sourcePrFrom(empty))
    }
}
