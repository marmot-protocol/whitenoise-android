package dev.ipf.whitenoise.android.ui.conversation.share

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import dev.ipf.whitenoise.android.media.DeletedMessageCleanups
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.SharedAttachmentLinks
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.share.ShareFileImporter
import dev.ipf.whitenoise.android.share.ShareImportError
import dev.ipf.whitenoise.android.share.parseShareRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** View and Add contact prepare the card's link off the main thread and start the contacts app on it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReceivedContactDispatchTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val linkOnMain = CopyOnWriteArrayList<Boolean>()
    private lateinit var card: File

    @get:Rule
    val fileProviderStrategyCacheRule = FileProviderStrategyCacheRule()

    @Before
    fun setUp() {
        DeletedMessageCleanups.clearForTesting()
        SharedAttachmentLinks.restartForTesting()
        val directory = File(application.cacheDir, MediaCacheDirs.SHARED).apply { mkdirs() }
        card = File(directory, "contact-dispatch.vcf").apply { writeText(buildVCard(CONTACT)) }
    }

    @After
    fun tearDown() {
        card.delete()
        SharedAttachmentLinks.restartForTesting()
    }

    /** Recording the link checks files on disk, so the main thread only starts the contacts app. */
    @Test
    fun linkIsPreparedOffTheMainThread() =
        runBlocking {
            ReceivedContactAction.entries.forEach { action ->
                assertNull(dispatch(action) { true })
                assertNotNull("$action opens the contacts app", shadowOf(application).nextStartedActivity)
            }
            assertEquals("the link was prepared off the main thread", setOf(false), linkOnMain.toSet())
        }

    /** A chat closed or an account switched while the link is prepared opens nothing and shows no error. */
    @Test
    fun nothingOpensWhenTheScreenChangedMeanwhile() =
        runBlocking {
            ReceivedContactAction.entries.forEach { action -> assertNull(dispatch(action) { linkOnMain.isEmpty() }) }
            assertNull(shadowOf(application).nextStartedActivity)
        }

    /** Another app that got the card from either action can share it back under the attachment's own name and type. */
    @Test
    fun contactCardKeepsItsTypeWhicheverActionOpenedIt() =
        runBlocking {
            ReceivedContactAction.entries.forEach { action ->
                // Only this action's own record can admit the link.
                SharedAttachmentLinks.restartForTesting()
                assertNull(dispatch(action) { true })
                val started = shadowOf(application).nextStartedActivity
                val link = started.data ?: started.clipData!!.getItemAt(0).uri
                val send = Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, link)
                val shared = ShareFileImporter(application).import(parseShareRequest(send)!!).payload
                assertEquals("$action", emptyList<ShareImportError>(), shared.importErrors)
                val files = PrivateShareFiles(application)
                val copy = shared.streamUris.single()
                assertEquals(card.readText(), files.resolve(copy)!!.readText())
                val kept = files.metadata(copy)!!
                assertEquals("Ada.vcf" to VCARD_ALIAS, kept.getString("name") to kept.getString("mime"))
                files.delete(copy)
            }
        }

    /** Runs [action] on the main thread and notes in [linkOnMain] whether preparing the link ran there too. */
    private suspend fun dispatch(
        action: ReceivedContactAction,
        ownerCurrent: () -> Boolean,
    ): String? {
        val context =
            object : ContextWrapper(application) {
                override fun getApplicationContext(): Context {
                    linkOnMain += Looper.myLooper() == Looper.getMainLooper()
                    return application
                }

                override fun startActivity(intent: Intent) = application.startActivity(intent)
            }
        val reference =
            MediaDownloadIntegrationFixture.reference(0).copy(mediaType = VCARD_ALIAS, fileName = "Ada.vcf")
        val labels = ReceivedContactActionLabels("unavailable", "invalid", "failed", "no handler", "storage full")
        return dispatchReceivedContactViewOrAdd(action, context, card, reference, CONTACT, labels, ownerCurrent)
    }

    private companion object {
        /** A type other than the one contacts apps are started with. */
        const val VCARD_ALIAS = "text/x-vcard"
        val CONTACT = SharedContact("Ada Example", null, "ada@example.org")
    }
}
