package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.ui.conversation.media.coerceResolvedMime
import org.junit.Assert.assertEquals
import org.junit.Test

/** A ghost content Uri restored after process death (#531) resolves to an unknown type instead of crashing. */
class SafeGetTypeContractTest {
    @Test
    @Suppress("ThrowsCount") // Each throwing lambda is a resolver failure case, not control flow in the test.
    fun resolverOutcomesCoerceToAMimeOrEmpty() {
        val cases =
            listOf<Triple<String, () -> String?, String>>(
                Triple("image passes through", { "image/jpeg" }, "image/jpeg"),
                Triple("video passes through", { "video/mp4" }, "video/mp4"),
                Triple("null type", { null }, ""),
                Triple("empty type", { "" }, ""),
                Triple("revoked grant", { throw SecurityException("Permission Denial") }, ""),
                Triple("unknown Uri", { throw IllegalArgumentException("Unknown URI") }, ""),
                Triple("released provider", { throw NullPointerException("provider released") }, ""),
            )
        for ((label, resolve, expected) in cases) {
            assertEquals(label, expected, coerceResolvedMime(resolve))
        }
    }
}
