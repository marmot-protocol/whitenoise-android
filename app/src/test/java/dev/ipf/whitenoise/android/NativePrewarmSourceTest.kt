package dev.ipf.whitenoise.android

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NativePrewarmSourceTest {
    /** The prewarm is not started from `onCreate`, so tile, tone, receiver and widget starts never map the library. */
    @Test
    fun applicationOnCreateDoesNotPrewarm() {
        val source = source("WhiteNoiseApplication.kt")
        val onCreate = source.substringAfter("override fun onCreate()").substringBefore("override fun onTrimMemory")
        assertTrue("onCreate must not prewarm", !onCreate.contains("prewarmNativeLibrary"))
    }

    /** The prewarm runs once, on IO, and is triggered by the lazy runtime state, which only runtime-building paths touch. */
    @Test
    fun prewarmStartsOnceOffMainFromRuntimeStateInitialization() {
        val source = source("WhiteNoiseApplication.kt")
        val delegate = source.substringAfter("private val appStateDelegate =").substringBefore("open val appState")
        val prewarm = delegate.indexOf("prewarmNativeLibraryOnce()")
        assertTrue("appState initializer starts the prewarm", prewarm >= 0)
        assertTrue("prewarm precedes state construction", prewarm < delegate.indexOf("WhiteNoiseAppState(this)"))
        val once = source.substringAfter("internal fun prewarmNativeLibraryOnce()").substringBefore("/** Inspects")
        assertTrue(once.contains("compareAndSet(false, true)"))
        assertTrue(once.contains("applicationScope.launch(Dispatchers.IO) { prewarmNativeLibrary("))
    }

    /** The launcher activity reads `appState` right after `super.onCreate`, which is what starts the prewarm. */
    @Test
    fun mainActivityReachesPrewarmThroughAppState() {
        val body = source("MainActivity.kt").substringAfter("override fun onCreate(savedInstanceState: Bundle?)")
        assertTrue(body.contains("appState = (application as WhiteNoiseApplication).appState"))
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

    /** Reads a main-source file by path relative to the app package, from either the module or repo root. */
    private fun source(relative: String): String =
        sequenceOf(
            File("src/main/java/dev/ipf/whitenoise/android/$relative"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$relative"),
        ).firstOrNull(File::isFile)?.readText() ?: error("Missing $relative")
}
