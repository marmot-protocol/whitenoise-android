package dev.ipf.whitenoise.android.media

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.ui.conversation.media.sweepStaleSharedMedia
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/** Covers the private staging lifecycle on the Android filesystem using a disposable cache fixture. */
@RunWith(AndroidJUnit4::class)
@PullRequestDeviceSmoke
class TranscriptSaveStagingDeviceTest {
    /** An account's save is wiped, an abandoned save is reaped, and another live save stays readable. */
    @Test
    fun cleansOwnedAndAbandonedSaves() =
        runBlocking {
            val target = InstrumentationRegistry.getInstrumentation().targetContext
            val fixture = Files.createTempDirectory(target.cacheDir.toPath(), "transcript-staging-fixture-").toFile()
            val context =
                object : ContextWrapper(target) {
                    override fun getCacheDir(): File = fixture

                    override fun getNoBackupFilesDir(): File = File(fixture, "no-backup").apply { mkdirs() }

                    override fun getSharedPreferences(
                        name: String,
                        mode: Int,
                    ) = target.getSharedPreferences("${fixture.name}-$name", mode)
                }
            try {
                val owned = createTranscriptSaveDirectory(fixture, "fixture-removed")
                val live = createTranscriptSaveDirectory(fixture, "fixture-retained")
                val abandoned = Files.createTempDirectory(fixture.toPath(), "transcript-save-").toFile()
                val previousName = "${legacySharedPlaintextPrefix("fixture-retained")}process-fixture-other"
                val previousProcess = File(live.parentFile, previousName).apply { mkdir() }
                listOf(owned, live, abandoned, previousProcess).forEach { directory ->
                    File(directory, "fixture.json").writeText("fixture")
                }

                sweepStaleSharedMedia(context, maxAgeMillis = Long.MAX_VALUE)
                assertFalse(abandoned.exists())
                assertFalse(previousProcess.exists())
                wipeSharedPlaintext(context, "fixture-removed", includeUnscoped = false) { _, error ->
                    throw AssertionError(error)
                }

                assertFalse(owned.exists())
                assertEquals("fixture", File(live, "fixture.json").readText())
            } finally {
                fixture.deleteRecursively()
                target.deleteSharedPreferences("${fixture.name}-$WIPE_PREFERENCES")
            }
        }
}
