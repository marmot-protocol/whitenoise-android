package dev.ipf.whitenoise.android.ui.profile

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/** Real profile website loading, confirmation and browser intents across composition and lifecycle changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ProfileWebsiteInteractionTest {
    @get:Rule
    val compose = createComposeRule()

    private val session = ProfileWebsiteSession()
    private val screen = WebsiteLifecycleOwner()
    private val intents = mutableListOf<Intent>()
    private var target by mutableStateOf<String?>("alice")
    private var revision by mutableIntStateOf(0)
    private var visible by mutableStateOf(true)
    private var canAct = true
    private var browserAvailable = true
    private val destination = "https://xn--bcher-kva.example/a%2fb?next=%2F#part%23one"
    private val website = requireNotNull(sanitizeProfileWebsite(destination))

    /** Missing and unsafe metadata never leave a row or a browser action behind. */
    @Test
    fun missingAndUnsafeMetadataHaveNoRow() {
        var raw: String? = null
        render { sanitizeProfileWebsite(raw) }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertDoesNotExist()
        listOf(
            "",
            "javascript:alert(1)",
            "example.com",
            "https://user@example.com",
            "https://example.com/\u202e",
        ).forEach {
            compose.runOnIdle {
                raw = it
                revision++
            }
            compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertDoesNotExist()
        }
        assertTrue(intents.isEmpty())
    }

    /** The row exposes the full destination and Open label, while tapping only requests confirmation. */
    @Test
    fun tapShowsFullDestinationAndCancelNeverLaunchesBrowser() {
        render { website }
        val row = compose.onNodeWithTag(PROFILE_WEBSITE_TAG)
        row.assertIsDisplayed().assertHasClickAction()
        row.assertContentDescriptionEquals(string(R.string.profile_website_display, destination))
        assertEquals(
            string(R.string.profile_open_website),
            row.fetchSemanticsNode().config[SemanticsActions.OnClick].label,
        )
        assertTrue(intents.isEmpty())
        row.performClick()
        compose.onNodeWithText(string(R.string.link_confirm_title)).assertIsDisplayed()
        compose.onNodeWithText(destination).assertIsDisplayed()
        assertTrue(intents.isEmpty())
        compose.onNodeWithText(string(R.string.cancel)).performClick()
        compose.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
        compose.runOnIdle {
            assertNull(session.pendingFor("alice"))
            assertTrue(intents.isEmpty())
        }
    }

    /** Open dispatches one browsable intent containing exactly the destination shown for confirmation. */
    @Test
    fun confirmingOpensTheExactDisplayedDestinationOnce() {
        render { sanitizeProfileWebsite("https://bücher.example/a%2fb?next=%2F#part%23one") }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).performClick()
        compose.onNodeWithText(destination).assertIsDisplayed()
        compose.onNodeWithText(string(R.string.link_confirm_open)).performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(1, intents.size)
            assertEquals(Intent.ACTION_VIEW, intents.single().action)
            assertTrue(intents.single().hasCategory(Intent.CATEGORY_BROWSABLE))
            assertEquals(destination, intents.single().dataString)
            assertNull(session.pendingFor("alice"))
        }
    }

    /** A device without a browser consumes consent and safely handles the platform's missing-handler error. */
    @Test
    fun confirmingWithoutABrowserDoesNotCrash() {
        browserAvailable = false
        render { website }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).performClick()
        compose.onNodeWithText(string(R.string.link_confirm_open)).performClick()
        compose.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, intents.size)
            assertEquals(destination, intents.single().dataString)
            assertNull(session.pendingFor("alice"))
        }
    }

    /** Both refresh completion and the viewed profile revision reread the cached website without polling. */
    @Test
    fun refreshAndRevisionRereadAndRemovalWithdrawsConsent() {
        var reads = 0
        var cached: ProfileWebsite? = website
        render {
            reads++
            cached
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).performClick()
        compose.runOnIdle {
            assertEquals(1, reads)
            session.refreshCompleted()
        }
        compose.onNodeWithText(destination).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(2, reads)
            cached = sanitizeProfileWebsite("https://example.com/new")
            revision++
        }
        compose.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(3, reads)
            assertEquals(cached, session.websiteFor("alice"))
            cached = null
            revision++
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertDoesNotExist()
        compose.runOnIdle { assertEquals(4, reads) }
        assertTrue(intents.isEmpty())
    }

    /** A suspended read for the previous target cannot overwrite a newer target even if it ignores cancellation. */
    @Test
    fun targetSwitchRejectsLateNonCooperativeRead() {
        var oldRead: Continuation<ProfileWebsite?>? = null
        val replacement = requireNotNull(sanitizeProfileWebsite("https://bob.example/"))
        val reads = mutableListOf<String>()
        render { hex ->
            reads += hex
            if (hex == "alice") suspendCoroutine { oldRead = it } else replacement
        }
        compose.runOnIdle {
            assertEquals(listOf("alice"), reads)
            target = "bob"
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertIsDisplayed()
        compose.runOnIdle { requireNotNull(oldRead).resume(website) }
        compose.runOnIdle {
            assertEquals(listOf("alice", "bob"), reads)
            assertEquals(replacement, session.websiteFor("bob"))
            assertNull(session.websiteFor("alice"))
        }
        assertTrue(intents.isEmpty())
    }

    /** Switching the viewed person removes consent before that person's website can be opened. */
    @Test
    fun targetSwitchWithdrawsAnOpenConfirmation() {
        render { website }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).performClick()
        compose.onNodeWithText(string(R.string.link_confirm_title)).assertIsDisplayed()
        compose.runOnIdle { target = "bob" }
        compose.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
        compose.runOnIdle {
            assertNull(session.pendingFor("alice"))
            assertNull(session.pendingFor("bob"))
        }
        assertTrue(intents.isEmpty())
    }

    /** Leaving the root profile clears consent and display, then reopening performs a fresh read. */
    @Test
    fun disposalClearsStateAndReopeningReadsAgain() {
        var reads = 0
        render {
            reads++
            website
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).performClick()
        compose.runOnIdle { visible = false }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertDoesNotExist()
        compose.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
        compose.runOnIdle {
            assertNull(session.websiteFor("alice"))
            assertNull(session.pendingFor("alice"))
            visible = true
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, reads) }
        assertTrue(intents.isEmpty())
    }

    /** A read that finishes after the root profile was disposed cannot repopulate its cleared session. */
    @Test
    fun disposalRejectsLateNonCooperativeRead() {
        var read: Continuation<ProfileWebsite?>? = null
        render { suspendCoroutine { read = it } }
        compose.runOnIdle { visible = false }
        compose.waitForIdle()
        compose.runOnIdle { requireNotNull(read).resume(website) }
        compose.runOnIdle {
            assertNull(session.websiteFor("alice"))
            assertNull(session.pendingFor("alice"))
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertDoesNotExist()
    }

    /** STOP removes the row and dialog, pauses refresh reads and START reads the latest cached value. */
    @Test
    fun backgroundClearsConsentAndDoesNotReadUntilStartedAgain() {
        var reads = 0
        render {
            reads++
            website
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).performClick()
        compose.runOnIdle { screen.lifecycle.currentState = Lifecycle.State.CREATED }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertDoesNotExist()
        compose.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
        compose.runOnIdle {
            assertNull(session.websiteFor("alice"))
            assertNull(session.pendingFor("alice"))
            session.refreshCompleted()
            revision++
        }
        compose.runOnIdle {
            assertEquals(1, reads)
            screen.lifecycle.currentState = Lifecycle.State.STARTED
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, reads) }
        assertTrue(intents.isEmpty())
    }

    /** STOP revokes consent synchronously even when START arrives before the next composition. */
    @Test
    fun stopAndStartInOneTurnRevokeConsentAndReread() {
        var reads = 0
        render {
            reads++
            website
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).performClick()
        compose.runOnIdle {
            val request = requireNotNull(session.pendingFor("alice"))
            screen.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            assertNull(session.websiteFor("alice"))
            assertNull(session.pendingFor("alice"))
            screen.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            assertNull(session.consumeConfirmed(request, "alice", canAct = true))
        }
        compose.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, reads) }
        assertTrue(intents.isEmpty())
    }

    /** A rapid background cycle restarts a suspended read and rejects its non-cooperative old result. */
    @Test
    fun stopAndStartInOneTurnReplacePendingRead() {
        var reads = 0
        var oldRead: Continuation<ProfileWebsite?>? = null
        val replacement = requireNotNull(sanitizeProfileWebsite("https://example.com/fresh"))
        render {
            reads++
            if (reads == 1) suspendCoroutine { oldRead = it } else replacement
        }
        compose.runOnIdle {
            assertEquals(1, reads)
            screen.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            screen.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            requireNotNull(oldRead).resume(website)
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(2, reads)
            assertEquals(replacement, session.websiteFor("alice"))
            assertNull(session.pendingFor("alice"))
        }
    }

    /** A cached read is not started before the host reaches STARTED or while its owner is ineligible. */
    @Test
    fun inactiveHostNeverStartsARead() {
        screen.lifecycle.currentState = Lifecycle.State.CREATED
        var reads = 0
        render {
            reads++
            website
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, reads)
            canAct = false
            screen.lifecycle.currentState = Lifecycle.State.STARTED
        }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, reads) }
    }

    /** Owner eligibility is rechecked after the dialog's close animation, not only when Open was tapped. */
    @Test
    fun ownerLossDuringConfirmationClosePreventsBrowserLaunch() {
        render { website }
        compose.onNodeWithTag(PROFILE_WEBSITE_TAG).performClick()
        compose.onNodeWithText(string(R.string.link_confirm_title)).assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText(string(R.string.link_confirm_open)).performClick()
        compose.runOnIdle { canAct = false }
        compose.mainClock.advanceTimeBy(1_000)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertTrue(intents.isEmpty())
    }

    /** Mounts the production content with a controllable host and captures the real platform launch boundary. */
    private fun render(read: suspend (String) -> ProfileWebsite?) {
        compose.setContent {
            val context = IntentCaptureContext(LocalContext.current, intents, browserAvailable)
            CompositionLocalProvider(LocalLifecycleOwner provides screen, LocalContext provides context) {
                WhiteNoiseTheme {
                    if (visible) {
                        ProfileWebsiteContent(
                            session = session,
                            targetHex = target,
                            revision = revision,
                            canAct = { canAct },
                            readWebsite = read,
                        )
                    }
                }
            }
        }
    }

    /** Resolves production strings for the test locale, including the complete accessible destination. */
    private fun string(
        resource: Int,
        vararg arguments: Any,
    ): String = ApplicationProvider.getApplicationContext<Context>().getString(resource, *arguments)

    /** Drives the lifecycle without an activity transition so delayed reads can be resumed deterministically. */
    private class WebsiteLifecycleOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    /** Records exactly the intent the production opener sends without starting an external application. */
    private class IntentCaptureContext(
        base: Context,
        private val intents: MutableList<Intent>,
        private val browserAvailable: Boolean,
    ) : ContextWrapper(base) {
        /** Captures the platform action, categories and unmodified URI for assertions. */
        override fun startActivity(intent: Intent) {
            intents += intent
            if (!browserAvailable) throw ActivityNotFoundException("No browser installed")
        }
    }
}
