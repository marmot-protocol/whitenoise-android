package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Enforces #4803: a profile contacts the domain of a non-contact's NIP-05 address only after a tap. Contacts are
 * still checked on open, and a result already in memory is shown without a request.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ProfileNip05LookupCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    private val requests = mutableListOf<String>()
    private val cached = mutableMapOf<String, String>()

    /** A followed person's address is checked on open, as before. */
    @Test
    fun contactIsCheckedWithoutATap() =
        runTest {
            val status = status(contact = true, tapped = false) { TARGET }
            assertEquals(ProfileNip05Status.Verified, status)
            assertEquals(listOf(ADDRESS), requests)
        }

    /** A non-contact's address waits for a tap and sends nothing. */
    @Test
    fun nonContactSendsNothingUntilTapped() =
        runTest {
            assertEquals(ProfileNip05Status.Offered, status(contact = false, tapped = false) { TARGET })
            assertTrue(requests.isEmpty())
        }

    /** An unknown relationship never counts as a contact, so nothing is sent while the follow list loads. */
    @Test
    fun unknownRelationshipSendsNothing() =
        runTest {
            assertEquals(ProfileNip05Status.Quiet, status(contact = null, tapped = false) { TARGET })
            assertTrue(requests.isEmpty())
        }

    /** A matching result already in memory shows the check mark for anyone without a request. */
    @Test
    fun cachedMatchIsShownWithoutARequest() =
        runTest {
            cached[ADDRESS] = TARGET.uppercase()
            assertEquals(ProfileNip05Status.Verified, status(contact = false, tapped = false) { error("network") })
            assertTrue(requests.isEmpty())
        }

    /** A cached key for someone else is not a check mark and still waits for a tap. */
    @Test
    fun cachedMismatchStillWaitsForATap() =
        runTest {
            cached[ADDRESS] = OTHER
            assertEquals(ProfileNip05Status.Offered, status(contact = false, tapped = false) { error("network") })
            assertTrue(requests.isEmpty())
        }

    /** A tap sends one request and reports either the check mark or that the address could not be verified. */
    @Test
    fun tapSendsOneRequestAndReportsTheOutcome() =
        runTest {
            assertEquals(ProfileNip05Status.Verified, status(contact = false, tapped = true) { TARGET })
            assertEquals(ProfileNip05Status.NotVerified, status(contact = false, tapped = true) { OTHER })
            assertEquals(ProfileNip05Status.NotVerified, status(contact = false, tapped = true) { null })
            assertEquals(listOf(ADDRESS, ADDRESS, ADDRESS), requests)
        }

    /** A contact whose address fails shows nothing extra, as before. */
    @Test
    fun failedContactCheckStaysQuiet() =
        runTest {
            assertEquals(ProfileNip05Status.Quiet, status(contact = true, tapped = false) { null })
        }

    /** The real sheet state sends nothing on open for a non-contact, then one request after the tap. */
    @Test
    fun profileStateSendsNoRequestUntilTheLookUpTap() {
        val answer = CompletableDeferred<String?>()
        var contact by mutableStateOf<Boolean?>(null)
        compose.setContent {
            WhiteNoiseTheme {
                val check =
                    rememberProfileNip05Check(
                        address = ADDRESS,
                        targetHex = TARGET,
                        contact = contact,
                        peekCached = { null },
                        resolve = {
                            requests += it
                            answer.await()
                        },
                    )
                ProfileNip05LookupAction(check)
            }
        }
        compose.waitForIdle()
        assertTrue(requests.isEmpty())
        contact = false
        compose.waitForIdle()
        assertTrue(requests.isEmpty())
        compose.onNodeWithText("Look up on example.com").performClick()
        compose.waitForIdle()
        assertEquals(listOf(ADDRESS), requests)
        compose.onNodeWithTag(PROFILE_NIP05_LOOKUP_TAG).assertIsNotEnabled()
        compose.onNodeWithTag(PROFILE_NIP05_LOOKUP_TAG).performClick()
        contact = true
        compose.waitForIdle()
        assertEquals(listOf(ADDRESS), requests)
        answer.complete(OTHER)
        compose.waitForIdle()
        compose.onNodeWithText("Couldn’t verify this address.").assertExists()
        assertEquals(listOf(ADDRESS), requests)
    }

    /** A contact is checked by the real sheet state without any tap and shows no look-up action. */
    @Test
    fun profileStateChecksAContactOnOpen() {
        compose.setContent {
            WhiteNoiseTheme {
                val check =
                    rememberProfileNip05Check(ADDRESS, TARGET, contact = true, peekCached = { null }) {
                        requests += it
                        TARGET
                    }
                ProfileNip05LookupAction(check)
                if (check.status == ProfileNip05Status.Verified) {
                    androidx.compose.material3.Text("verified")
                }
            }
        }
        compose.waitForIdle()
        assertEquals(listOf(ADDRESS), requests)
        compose.onNodeWithText("verified").assertExists()
        compose.onNodeWithContentDescription("Look up on example.com").assertDoesNotExist()
        compose.onNodeWithText("Look up on example.com").assertDoesNotExist()
    }

    /** The profile sheet reaches the resolver only through the tap rule. */
    @Test
    fun profileSheetLooksUpAddressesOnlyThroughTheRule() {
        val sheet = mainSource("ui/profile/ProfileSheet.kt")
        assertFalse("Nip05Resolver" in sheet)
        val body = sheet.functionBody("ProfileSheet")
        assertTrue("rememberProfileNip05Check(" in body)
        val rule = mainSource("ui/profile/ProfileNip05Check.kt")
        val remember = rule.functionBody("rememberProfileNip05Check")
        val defaults = rule.substringAfter("fun rememberProfileNip05Check(").substringBefore("): ProfileNip05Check {")
        assertTrue("peekCached: (String) -> String? = Nip05Resolver::peekCached" in defaults)
        assertTrue("resolve: suspend (String) -> String? = { Nip05Resolver.resolve(it) }" in defaults)
        assertTrue("profileNip05Status(" in remember)
        assertTrue("if (!tapped && contact != true)" in rule.functionBody("profileNip05Status"))
    }

    /**
     * Every production NIP-05 network lookup is a reviewed surface: the tap rule, addresses the person typed, or
     * the person's own address while editing it. A new caller must justify itself here.
     */
    @Test
    fun everyNip05NetworkLookupIsAReviewedSurface() {
        val callers =
            mainKotlinFiles()
                .filter { "Nip05Resolver.resolve(" in it.readText() || "Nip05Resolver::resolve" in it.readText() }
                .map { it.invariantSeparatorsPath.substringAfter("dev/ipf/whitenoise/android/") }
                .toSet()
        assertEquals(
            setOf(
                // Chat list search, looked up only after a tap (#6093).
                "ui/chats/IdentifierResolution.kt",
                // An address the person typed into a recipient picker (#5761).
                "ui/chats/newchat/RecipientSearchSource.kt",
                // The person's own address while editing their profile.
                "ui/profile/ProfileEditScreen.kt",
                // Other people's profiles, gated by the tap rule.
                "ui/profile/ProfileNip05Check.kt",
            ),
            callers,
        )
    }

    /** Runs the production rule against the in-memory cache and a recording resolver. */
    private suspend fun status(
        contact: Boolean?,
        tapped: Boolean,
        answer: () -> String?,
    ): ProfileNip05Status =
        profileNip05Status(
            address = ADDRESS,
            targetHex = TARGET,
            contact = contact,
            tapped = tapped,
            peekCached = { cached[it] },
            resolve = {
                requests += it
                answer()
            },
        )

    private companion object {
        const val ADDRESS = "alice@example.com"
        val TARGET = "a".repeat(64)
        val OTHER = "b".repeat(64)
    }
}
