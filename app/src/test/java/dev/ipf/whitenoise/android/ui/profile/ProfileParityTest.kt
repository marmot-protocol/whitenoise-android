package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.ui.chats.newchat.selectedMemberAvatarUrl
import dev.ipf.whitenoise.android.ui.chats.newchat.selectedMemberDisplayName
import dev.ipf.whitenoise.android.ui.settings.settingsRouteDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProfileParityTest {
    @Test
    fun profileWebsiteIsCanonicalizedAndRejectsUnsafeValues() {
        val valid =
            resolveProfileSheetMetadata(
                cached = null,
                discovered = null,
                cachedAvatarUrl = null,
                website = " https://Example.com/about ",
            )
        assertEquals("https://example.com/about", valid.website)

        assertNull(
            resolveProfileSheetMetadata(
                cached = null,
                discovered = null,
                cachedAvatarUrl = null,
                website = "javascript:alert(1)",
            ).website,
        )
        assertNull(
            resolveProfileSheetMetadata(
                cached = null,
                discovered = null,
                cachedAvatarUrl = null,
                website = "https://user:password@example.com",
            ).website,
        )
    }

    @Test fun sparseCachedProfileFallsBackToDiscoveryMetadataFieldByField() {
        val cached =
            UserProfileMetadataFfi(
                name = "cached-name",
                displayName = "  ",
                about = "Cached about",
                picture = "http://unsafe.example/cached.png",
                banner = null,
                nip05 = "not-an-identifier",
                lud16 = null,
            )
        val discovered =
            UserProfileMetadataFfi(
                name = "discovered-name",
                displayName = "Discovered Name",
                about = "Discovered about",
                picture = "https://example.com/discovered.png",
                banner = "https://example.com/banner.png",
                nip05 = "person@example.com",
                lud16 = "person@example.com",
            )
        val resolved = resolveProfileSheetMetadata(cached = cached, discovered = discovered, cachedAvatarUrl = null)
        assertEquals("Discovered Name", resolved.displayName)
        assertEquals("Cached about", resolved.about)
        // Protocol image URLs stay field-authoritative here; MDK owns their
        // scheme/host classification at the network boundary.
        assertEquals("http://unsafe.example/cached.png", resolved.pictureUrl)
        assertEquals("https://example.com/banner.png", resolved.bannerUrl)
        assertEquals("person@example.com", resolved.nip05)
        assertEquals("person@example.com", resolved.lightningAddress)
    }

    @Test fun completeCachedProfileRemainsAuthoritativeOverDiscoveryMetadata() {
        val cached =
            UserProfileMetadataFfi(
                name = "cached-name",
                displayName = "Cached Name",
                about = "Cached about",
                picture = "https://example.com/cached.png",
                banner = "https://example.com/cached-banner.png",
                nip05 = "cached@example.com",
                lud16 = "cached@example.com",
            )
        val discovered =
            UserProfileMetadataFfi(
                name = "discovered-name",
                displayName = "Discovered Name",
                about = "Discovered about",
                picture = "https://example.com/discovered.png",
                banner = "https://example.com/discovered-banner.png",
                nip05 = "discovered@example.com",
                lud16 = "discovered@example.com",
            )
        val resolved =
            resolveProfileSheetMetadata(
                cached = cached,
                discovered = discovered,
                cachedAvatarUrl = "https://example.com/presentation.png",
            )
        assertEquals("Cached Name", resolved.displayName)
        assertEquals("Cached about", resolved.about)
        assertEquals("https://example.com/presentation.png", resolved.pictureUrl)
        assertEquals("https://example.com/cached-banner.png", resolved.bannerUrl)
        assertEquals("cached@example.com", resolved.nip05)
        assertEquals("cached@example.com", resolved.lightningAddress)
    }

    @Test fun followLoadFailureKeepsPreviousStateAndCancellationPropagates() =
        runTest {
            assertEquals(true, loadProfileFollowing(previous = true) { error("binding unavailable") })
            // An initial read failure stays unknown: reporting "not following"
            // would offer a follow to someone who may already be followed.
            assertNull(loadProfileFollowing(previous = null) { error("binding unavailable") })
            var failure: Throwable? = null
            try {
                loadProfileFollowing(previous = false) { throw CancellationException("closed") }
            } catch (error: Throwable) {
                failure = error
            }
            assertTrue(failure is CancellationException)
        }

    /** A follow change that succeeds while an older confirmation read is out keeps its result when the read returns. */
    @Test fun followChangeDuringTheConfirmationReadKeepsItsResult() =
        runTest {
            var revision = 0L
            var following: Boolean? = true
            val answer = CompletableDeferred<Boolean?>()
            val confirmation =
                launch { confirmFollowingRead(following, { revision }, { answer.await() }) { following = it } }
            runCurrent()
            // Remove contact succeeds while the read that began before it is still out.
            following = false
            revision += 1
            answer.complete(true)
            confirmation.join()
            assertEquals(false, following)
            // A read that fails after the change would fall back to the older answer; that is dropped too.
            val failing = CompletableDeferred<Boolean?>()
            val failed =
                launch { confirmFollowingRead(true, { revision }, { failing.await() }) { following = it } }
            runCurrent()
            revision += 1
            failing.completeExceptionally(IllegalStateException("binding unavailable"))
            failed.join()
            assertEquals(false, following)
        }

    /** With no follow change during the read, its answer applies, and a failed read keeps the current answer. */
    @Test fun confirmationReadAppliesItsAnswerWhenNothingChanged() =
        runTest {
            var following: Boolean? = true
            confirmFollowingRead(following, { 0L }, { false }) { following = it }
            assertEquals(false, following)
            confirmFollowingRead(following, { 0L }, { error("binding unavailable") }) { following = it }
            assertEquals(false, following)
        }

    @Test fun noActiveAccountStaysUnknownRatherThanAssertingNotFollowing() =
        runTest {
            // The read returns null without an active account, matching the write
            // side, which throws — a false would enable a follow that must fail.
            assertNull(loadProfileFollowing(previous = null) { null })
            assertNull(loadProfileFollowing(previous = true) { null })
            val row = profileFollowRowState(following = null, loading = false, busy = false, creatingChat = false)
            assertFalse(row.enabled)
            assertFalse(row.inProgress)
            assertFalse(row.showsUnfollow)
        }

    @Test fun unknownFollowStatusDisablesTheRowWithoutSpinningOrPromisingAFollow() =
        runTest {
            val unknown = loadProfileFollowing(previous = null) { error("binding unavailable") }
            val row = profileFollowRowState(following = unknown, loading = false, busy = false, creatingChat = false)
            assertFalse(row.enabled)
            assertFalse(row.inProgress)
            assertFalse(row.showsUnfollow)
        }

    @Test fun knownFollowStatusEnablesTheRowAndPicksTheOppositeAction() {
        val following =
            profileFollowRowState(following = true, loading = false, busy = false, creatingChat = false)
        assertTrue(following.enabled)
        assertTrue(following.showsUnfollow)
        val notFollowing =
            profileFollowRowState(following = false, loading = false, busy = false, creatingChat = false)
        assertTrue(notFollowing.enabled)
        assertFalse(notFollowing.showsUnfollow)
        val loading =
            profileFollowRowState(following = null, loading = true, busy = false, creatingChat = false)
        assertFalse(loading.enabled)
        assertTrue(loading.inProgress)
    }

    @Test fun selectedDiscoveryCandidateKeepsEphemeralNameAndAvatar() {
        val remoteAvatar = "https://example.com/jack.png"
        val candidate =
            RecipientSearch.Candidate(
                accountIdHex = "b".repeat(64),
                displayName = "Jack",
                npub = "npub1jack",
                searchProfile =
                    UserProfileMetadataFfi(
                        name = "jack",
                        displayName = "Jack",
                        about = null,
                        picture = remoteAvatar,
                        banner = null,
                        nip05 = null,
                        lud16 = null,
                    ),
            )
        assertEquals("Jack", selectedMemberDisplayName(candidate, liveDisplayName = null))
        assertEquals(remoteAvatar, selectedMemberAvatarUrl(candidate, localAvatarUrl = null))
        assertEquals(
            "https://example.com/local.png",
            selectedMemberAvatarUrl(candidate, "https://example.com/local.png"),
        )
    }

    @Test fun selectedMemberNameFollowsALateResolvingProfile() {
        // What ContactPickerScreen bakes in when a pasted npub is selected before
        // its profile has loaded.
        val frozen =
            RecipientSearch.Candidate(
                accountIdHex = "c".repeat(64),
                displayName = "npub1abcde…vwxyz",
                npub = "npub1abcdefghijklmnopqrstuvwxyz",
            )
        assertEquals("npub1abcde…vwxyz", selectedMemberDisplayName(frozen, liveDisplayName = null))
        assertEquals("npub1abcde…vwxyz", selectedMemberDisplayName(frozen, liveDisplayName = "  "))
        assertEquals("Camille", selectedMemberDisplayName(frozen, liveDisplayName = "Camille"))
    }

    @Test fun nestedPickerBackReturnsTowardGroupsInsteadOfAdvancingAgain() {
        val hub = ProfileSheetPage.GROUPS_HUB
        val groups = ProfileSheetPage.GROUPS_IN_COMMON
        val picker = ProfileSheetPage.ADD_TO_GROUPS
        val root = ProfileSheetPage.PROFILE
        assertEquals(0, profileSheetPageDepth(root, root))
        assertEquals(1, profileSheetPageDepth(hub, root))
        assertEquals(2, profileSheetPageDepth(groups, hub))
        assertEquals(3, profileSheetPageDepth(picker, groups))
        assertEquals(
            1,
            settingsRouteDirection(profileSheetPageDepth(groups, groups), profileSheetPageDepth(picker, groups)),
        )
        assertEquals(
            -1,
            settingsRouteDirection(profileSheetPageDepth(picker, groups), profileSheetPageDepth(groups, groups)),
        )
        assertEquals(2, profileSheetPageDepth(picker, hub))
        assertEquals(-1, settingsRouteDirection(profileSheetPageDepth(picker, hub), profileSheetPageDepth(hub, root)))
    }

    @Test fun profileBannerUsesDedicatedPickerUploadAndStaleResultState() {
        val source = profileEditSource().motionOwnerSource()
        val body = source.functionBody("ProfileEditScreen")
        assertTrue("screen must delegate to the profile form", "ProfileEditContent(" in body)
        assertTrue(
            "banner picker must use the wide preview",
            "previewPresentation = ImagePreviewPresentation.Banner" in body,
        )
        assertTrue("banner upload must have independent progress state", "bannerUploading" in body)
        assertTrue("save must wait for banner upload", "!bannerUploading" in body)
        assertTrue(
            "banner gallery and URL/search paths must target banner state",
            Regex("target = ProfileImageTarget\\.Banner").findAll(body).count() >= 2,
        )
        assertTrue("account changes must cancel banner upload", "bannerUploadJob?.cancel()" in body)
        assertTrue(
            "banner completion must be stale-guarded by account",
            "activeAccountRef = appState.activeAccountRef" in body,
        )
        assertFalse("the developer-facing standalone banner URL field must be removed", "value = banner" in body)
    }

    @Test fun galleryUploadOwnsAVisiblePickerProgressIndicator() {
        val source = groupImageSearchSource().motionOwnerSource()
        assertTrue(
            "gallery selection must own the pending action before upload starts",
            "pendingAction = GroupImageAction.PickPhoto" in source,
        )
        assertTrue(
            "gallery button must render progress for its pending upload",
            "pendingAction == GroupImageAction.PickPhoto" in source,
        )
    }

    private fun profileEditSource(): File = mainSourceFile("ui/profile/ProfileEditScreen.kt")

    private fun groupImageSearchSource(): File = mainSourceFile("ui/group/GroupImageSearch.kt")
}
