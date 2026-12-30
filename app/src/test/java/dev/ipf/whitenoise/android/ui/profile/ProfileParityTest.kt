package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.ui.chats.newchat.selectedMemberAvatarUrl
import dev.ipf.whitenoise.android.ui.chats.newchat.selectedMemberDisplayName
import dev.ipf.whitenoise.android.ui.settings.settingsRouteDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProfileParityTest {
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

    /** An unavailable relationship read leaves the action disabled after loading ends. */
    @Test fun unknownFollowStatusDisablesTheRowWithoutSpinningOrPromisingAFollow() {
        val row = profileFollowRowState(following = null, loading = false, busy = false, creatingChat = false)
        assertFalse(row.enabled)
        assertFalse(row.inProgress)
        assertFalse(row.showsUnfollow)
    }

    /** A follow write allows reversal, while chat creation still disables the follow action. */
    @Test fun pendingChoiceKeepsTheOppositeActionEnabledUntilTheWriteSettles() {
        val pending = profileFollowRowState(following = true, loading = false, busy = true, creatingChat = false)
        assertTrue(pending.enabled)
        assertTrue(pending.inProgress)
        assertTrue(pending.showsUnfollow)

        val chatStarting = profileFollowRowState(following = false, loading = false, busy = true, creatingChat = true)
        assertFalse(chatStarting.enabled)
        assertTrue(chatStarting.inProgress)
        assertFalse(chatStarting.showsUnfollow)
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
