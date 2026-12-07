package dev.ipf.whitenoise.android.media.sandbox

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.invariantGateRepositoryRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Every isolated media worker stacks the TSYNC process filter before any untrusted byte reaches a decoder. */
class MediaWorkerSeccompCoverageTest {
    /** The gate below names each isolated worker; a new one must choose its restriction route here first. */
    @Test
    fun manifestDeclaresExactlyTheFourRestrictedMediaWorkers() {
        val manifest = appModuleSource("src/main/AndroidManifest.xml")
        val isolated =
            Regex("""<service\b[^>]*?android:isolatedProcess="true"[^>]*>""")
                .findAll(manifest)
                .map { declaration ->
                    val name = Regex("""android:name="\.media\.sandbox\.(\w+)"""").find(declaration.value)
                    val process = Regex("""android:process="(:\w+)"""").find(declaration.value)
                    checkNotNull(name).groupValues[1] to checkNotNull(process).groupValues[1]
                }.toMap()
        assertEquals(
            mapOf(
                "MediaDecodeService" to ":media_decoder",
                "MediaAvDecodeService" to ":media_av_decoder",
                "MediaAvPlaybackService" to ":media_av_playback",
                "MediaAnimationService" to ":animation_decoder",
            ),
            isolated,
        )
    }

    /** Still-image and animation workers install the codec-free filter before returning their only endpoint. */
    @Test
    fun imageAndAnimationWorkersInstallTheFilterBeforeTheirBinderLeaves() {
        for (service in listOf("MediaDecodeService", "MediaAnimationService")) {
            val onBind = sandboxSource("$service.kt").functionBody("onBind")
            assertNoSwallowedFailure(onBind, "$service.onBind")
            val install = onBind.indexOf("MediaProcessRestriction.install()")
            assertTrue("$service must install the filter in onBind", install >= 0)
            assertTrue(
                "$service must return its binder only after the filter installs",
                install < onBind.indexOf("return messenger.binder"),
            )
        }
        val restriction = sandboxSource("MediaProcessRestriction.kt").functionBody("install")
        assertLoadAdmitsOnlyAfterIsolation(restriction, "System.loadLibrary(\"media_seccomp\")", "installed")
    }

    /** Both FFmpeg workers load the engine, whose loader installs the same filter, before opening a descriptor. */
    @Test
    fun avWorkersLoadTheRestrictedEngineBeforeOpeningInput() {
        for ((service, function) in listOf("MediaAvDecodeService" to "execute", "MediaAvPlaybackService" to "open")) {
            val body = sandboxSource("$service.kt").functionBody(function)
            val load = body.indexOf("NativeMediaEngine.ensureLoaded()")
            assertTrue("$service must load the engine before nativeOpen", load in 0 until body.indexOf("nativeOpen("))
        }
        val engine = sandboxSource("NativeMediaEngine.kt").functionBody("ensureLoaded")
        assertLoadAdmitsOnlyAfterIsolation(engine, "System.loadLibrary(\"media_decoder\")", "loaded")
    }

    /** The app zygote forks every still-image worker, so it must never install a filter that refuses fork. */
    @Test
    fun zygotePreloadNeverInstallsTheFilter() {
        val preload = sandboxSource("MediaZygotePreload.kt")
        for (forbidden in listOf("MediaProcessRestriction", "NativeMediaEngine", "loadLibrary")) {
            assertFalse("Zygote preload must not reference $forbidden", forbidden in preload)
        }
    }

    /** Each worker library refuses to load unless the shared mandatory TSYNC install returns exactly zero. */
    @Test
    fun bothNativeLibrariesRefuseLoadingWithoutTheSynchronizedFilter() {
        val shared = native("process_restriction.h")
        val installer = shared.indexOf("inline bool installMediaProcessFilter() {")
        assertTrue(installer >= 0)
        assertTrue("PR_SET_NO_NEW_PRIVS" in shared.substring(installer))
        assertTrue("SECCOMP_FILTER_FLAG_TSYNC, &program) == 0;" in shared.substring(installer))
        assertTrue("return installMediaProcessFilter() ? JNI_VERSION_1_6 : JNI_ERR;" in native("media_seccomp.cpp"))
        val engine = native("media_decoder.cpp")
        assertTrue("if (!installMediaProcessFilter()) return false;" in engine)
        assertTrue("return installProcessRestriction() ? JNI_VERSION_1_6 : JNI_ERR;" in engine)
        val builder = File(invariantGateRepositoryRoot(), "scripts/prepare_media_decoder.py").readText()
        assertTrue(
            "The filter library must be built and cache-verified with the engine",
            "LIBRARIES = (\"libmedia_decoder.so\", \"libmedia_seccomp.so\")" in builder,
        )
    }

    /** The loaded flag can only be set by a load whose JNI_OnLoad accepted, and only under an isolated UID. */
    private fun assertLoadAdmitsOnlyAfterIsolation(
        body: String,
        load: String,
        flag: String,
    ) {
        assertNoSwallowedFailure(body, load)
        val isolated = body.indexOf("check(Process.isIsolated())")
        val loaded = body.indexOf(load)
        assertTrue("Loader must require an isolated UID first", isolated in 0 until loaded)
        val marks = Regex("""\b${Regex.escape(flag)}\s*=\s*true\b""").findAll(body).map { it.range.first }.toList()
        assertEquals("Loader must mark $flag exactly once", 1, marks.size)
        assertTrue("Loader may mark $flag only after loading returns", loaded < marks.single())
    }

    /** A caught UnsatisfiedLinkError would hand untrusted input to an unfiltered worker, so nothing may catch it. */
    private fun assertNoSwallowedFailure(
        body: String,
        label: String,
    ) {
        val handler = Regex("""\b(try|catch|runCatching|getOrNull|getOrDefault|getOrElse)\b""").find(body)
        assertTrue("$label must let a failed filter install propagate: ${handler?.value}", handler == null)
    }

    private fun sandboxSource(name: String): String = appModuleSource("$SANDBOX_SOURCES/$name")

    private fun native(name: String): String = File(invariantGateRepositoryRoot(), "$NATIVE_SOURCES/$name").readText()
}

private const val SANDBOX_SOURCES = "src/main/java/dev/ipf/whitenoise/android/media/sandbox"
private const val NATIVE_SOURCES = "native/media-decoder"
