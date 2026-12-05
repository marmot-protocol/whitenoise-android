package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class DocumentSaveRollbackDeviceTest {
    @Test
    fun retiredSourceClearsCompletedCopyThroughAndroidContentResolver() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val root = File(context.cacheDir, "shared_media").apply { mkdirs() }
            val source = File.createTempFile("document-save-source-", ".txt", context.cacheDir)
            val destination = File.createTempFile("document-save-result-", ".txt", root)
            try {
                val bytes = "Synthetic attachment bytes".encodeToByteArray()
                source.writeBytes(bytes)
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", destination)
                val retired = IllegalStateException("Fixture owner retired")
                val result =
                    runCatching {
                        saveDocumentToChosenDestination(
                            context = context,
                            source = source,
                            beforePublish = {
                                if (destination.length() == bytes.size.toLong()) {
                                    assertArrayEquals(bytes, destination.readBytes())
                                    throw retired
                                }
                            },
                            selectDestination = { uri },
                        )
                    }
                assertSame(retired, generateSequence(result.exceptionOrNull()) { it.cause }.last())
                // This was an empty file. Rollback must restore it through the real resolver without deleting it.
                assertArrayEquals(byteArrayOf(), destination.readBytes())
                assertArrayEquals(bytes, source.readBytes())
            } finally {
                source.delete()
                destination.delete()
            }
        }
}
