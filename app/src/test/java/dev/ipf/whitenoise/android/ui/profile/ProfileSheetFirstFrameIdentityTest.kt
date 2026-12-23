package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.whitenoise.android.bracedBlockAfter
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The profile sheet must know its identity on its first composed frame (#1432). */
class ProfileSheetFirstFrameIdentityTest {
    private val source = mainSource("ui/profile/ProfileSheetTarget.kt")
    private val appState = mainSource("state/AppState.kt")
    private val profileReaders = mainSource("state/AppProfileReaders.kt")

    /** The `hex` declaration, which is what decides the first frame. */
    private val hexDeclaration =
        source.lineSequence().first { it.contains("var hex by remember(appState, owner, npub)") }

    private val identityEffect
        get() =
            source.bracedBlockAfter(
                "LaunchedEffect(appState, npub, owner, websiteSession) {",
                includeMarker = true,
            )

    /** Warm identity is available before the first layout. */
    @Test fun identityIsSeededSynchronouslySoTheFirstFrameMeasuresTheSettledHeight() {
        assertTrue(
            "hex must be seeded from the synchronous decode; found: $hexDeclaration",
            hexDeclaration.contains("profileReferenceAccountIdHex(npub)"),
        )
    }

    /** A warm identity must never flash an unresolved frame. */
    @Test fun identityIsNotInitialisedToNull() {
        // The pre-fix form. Restoring it reintroduces the mid-animation height
        // change that #1432 is about, so pin it explicitly.
        assertFalse(
            "hex must not start null; found: $hexDeclaration",
            hexDeclaration.contains("mutableStateOf<String?>(null)"),
        )
    }

    /** Cold resolution is skipped for an already seeded identity. */
    @Test fun theSuspendResolverRunsOnlyWhenTheLocalDecodeFailed() {
        val effect = identityEffect
        // `hex ?:` is what stops the IO hop re-resolving an identity the local
        // decode already produced, and stops it reassigning identical state.
        assertTrue(
            "the suspend resolver must be guarded by the seeded value; found: $effect",
            effect.contains("hex ?: appState.accountIdHex(npub)"),
        )
    }

    /** Each owned target resolves at most once. */
    @Test fun exactlyOneFallbackResolutionIsAttempted() {
        val effect = identityEffect
        // Keyed on npub with a single call site inside the effect, so an
        // unresolvable reference settles at null instead of retrying in a loop.
        assertEquals(
            "the fallback must be invoked at most once per npub; found: $effect",
            1,
            Regex("appState\\.accountIdHex\\(").findAll(effect).count(),
        )
        // Asserted on the extracted block, not the whole file, so the call is
        // proven to sit inside the npub-keyed effect.
        assertTrue(
            "the fallback must live in the npub-keyed effect; found: $effect",
            effect.startsWith("LaunchedEffect(appState, npub, owner, websiteSession) {"),
        )
    }

    /** The source guard includes refresh completion after nested work. */
    @Test fun theExtractorSurvivesTheNestedLambdaInTheEffect() {
        // Guards the assertions above: truncating at the first `}` would stop
        // inside the refresh lambda and hide the completion signal.
        val effect = identityEffect
        assertTrue(
            "must span past the nested lambda",
            effect.contains("runCatchingException { appState.refreshProfile(resolved) }"),
        )
        assertTrue("must close the effect block", effect.trimEnd().endsWith("}"))
        assertTrue("must reach the refreshProfile call at the end of the effect", effect.contains("refreshProfile("))
    }

    /** Composition seeds identity without blocking native work. */
    @Test fun theSeedResolverIsThePureLocalDecodeAndNotASuspendCall() {
        val reader = "fun AppProfilePresentations.profileReferenceAccountIdHex"
        val declaration =
            profileReaders
                .substring(profileReaders.lastIndexOf('\n', profileReaders.indexOf(reader)) + 1)
                .substringBefore("\n\n")
        val delegate =
            appState.lineSequence().first { it.contains("fun profileReferenceAccountIdHex") }
        assertFalse(
            "the seed must not suspend — it runs during composition; found: $declaration",
            declaration.contains("suspend"),
        )
        assertFalse(
            "the AppState seed must not suspend or block; found: $delegate",
            delegate.contains("suspend") || delegate.contains("runBlocking"),
        )
        assertTrue(
            "the AppState seed must delegate to the profile reader; found: $delegate",
            delegate.contains("profiles.profileReferenceAccountIdHex("),
        )
        assertTrue(
            "the seed must delegate to the pure local decode; found: $declaration",
            declaration.contains("nostrEntityAccountIdHex"),
        )
    }
}
