package dev.ipf.whitenoise.android.media

import android.net.Uri
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** The records of handed-out attachment copies follow the copies they name. */
@RunWith(RobolectricTestRunner::class)
class SharedAttachmentLinksTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Before
    @After
    fun forgetEveryLink() = SharedAttachmentLinks.restartForTesting()

    /** The record of an evicted copy goes when the next file is handed out, so records do not pile up. */
    @Test
    fun evictedCopyLeavesNoRecord() {
        val (evicted, evictedFile) = handOut("evicted")
        val (kept, _) = handOut("kept")
        assertTrue(evictedFile.delete())
        val (next, _) = handOut("next")
        assertNull(SharedAttachmentLinks.find(evicted))
        assertNotNull(SharedAttachmentLinks.find(kept))
        assertNotNull(SharedAttachmentLinks.find(next))
    }

    /** Records a new copy called [name] and returns its link and file. */
    private fun handOut(name: String): Pair<Uri, File> {
        val file = folder.newFile("$name.pdf")
        val uri = Uri.parse("content://test.fileprovider/shared_media/$name.pdf")
        SharedAttachmentLinks.record(uri, HandedOutAttachment(file, "$name.pdf", "application/pdf"))
        return uri to file
    }
}
