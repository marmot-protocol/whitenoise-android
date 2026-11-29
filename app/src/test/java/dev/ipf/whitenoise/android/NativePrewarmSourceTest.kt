package dev.ipf.whitenoise.android

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NativePrewarmSourceTest {
    /** The native library loads off Main in the main process only, before any push scheduling. */
    @Test
    fun applicationPrewarmsNativeLibraryOffMainAfterIsolatedProcessGuard() {
        val source = source("WhiteNoiseApplication.kt")
        val onCreate = source.substringAfter("override fun onCreate()").substringBefore("override fun onTrimMemory")
        val guard = onCreate.indexOf("if (android.os.Process.isIsolated()) return")
        val prewarm = onCreate.indexOf("applicationScope.launch(Dispatchers.IO) { prewarmNativeLibrary(")
        assertTrue("isolated guard present", guard >= 0)
        assertTrue("prewarm launched on IO after the isolated guard", prewarm > guard)
    }

    /** The prewarm only loads the library; it must not build a runtime or touch storage. */
    @Test
    fun prewarmDoesNotConstructRuntimeOrTouchStorage() {
        val body = source("core/NativePrewarm.kt").substringAfter("internal fun prewarmNativeLibrary")
        assertTrue(body.contains("MarmotAndroid.initialize("))
        assertTrue(body.contains("marmotDeploymentWhiteNoise()"))
        listOf("Marmot.new", "MarmotClient(", "MarmotClientRootGate", "filesDir").forEach {
            assertTrue("prewarm must not reference $it", !body.contains(it))
        }
    }

    private fun source(relative: String): String =
        sequenceOf(
            File("src/main/java/dev/ipf/whitenoise/android/$relative"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$relative"),
        ).firstOrNull(File::isFile)?.readText() ?: error("Missing $relative")
}
