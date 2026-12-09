package dev.ipf.whitenoise.android.audio

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.ManualDeviceFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** First run with only the real Offline Speech to Text installed: it is found and chosen without configuration. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class FirstRunSpeechProviderDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun installedOfflineSpeechIsFoundVerifiedAndChosenByDefault() {
        val choices = discoverConversationDictationProviders(context).flatMap { it.choices }
        val chosen = resolveConversationDictationProvider(null, null, choices)
        assertNotNull("Offline Speech to Text must be discovered", chosen)
        assertEquals(offlineSpeechRecognitionService, chosen!!.service)
        assertTrue("The installed engine must be signer-verified", chosen.verifiedOffline)
        assertTrue("Received voice messages must be transcribable", offlineSpeechReadyForAttachments(context))
    }
}
