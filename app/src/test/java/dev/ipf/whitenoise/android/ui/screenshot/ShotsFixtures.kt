package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.GroupSystemEventFfi
import dev.ipf.marmotkit.GroupSystemEventProvenanceFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** Records the screenshot tests render; vary the rarer fields with `copy`. */
internal object ShotsFixtures {
    /** Draft persistence that starts empty and keeps nothing. */
    object NoDrafts : DraftPersistence by NoOpDraftPersistence

    /** A running, locally signed account. */
    fun account(
        label: String,
        accountIdHex: String,
    ) = AccountSummaryFfi(
        label = label,
        accountIdHex = accountIdHex,
        localSigning = true,
        externalSigning = false,
        signedOut = false,
        running = true,
        unlinked = false,
    )

    /** The v1 encrypted-media component; a null [blobBaseUrl] offers no locator or endpoint. */
    fun encryptedMedia(blobBaseUrl: String? = "https://blossom.example") =
        AppGroupEncryptedMediaComponentFfi(
            componentId = 0x8008u,
            component = "marmot.group.encrypted-media.v1",
            required = true,
            version = EncryptedMediaVersionFfi.V1,
            mediaFormat = "encrypted-media-v1",
            allowedLocatorKinds = if (blobBaseUrl == null) emptyList() else listOf("blossom-v1"),
            defaultBlobEndpoints =
                blobBaseUrl?.let { listOf(AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = it)) }.orEmpty(),
        )

    /** A legacy-profile group the account is a settled member of, with no avatar and no pending state. */
    fun group(
        groupIdHex: String,
        name: String,
        admins: List<String>,
        nostrGroupIdHex: String,
        encryptedMedia: AppGroupEncryptedMediaComponentFfi = encryptedMedia(),
    ) = AppGroupRecordFfi(
        groupIdHex = groupIdHex,
        protocolProfile = AppProtocolProfileFfi.LEGACY,
        endpoint = "wss://relay.example",
        profilePresent = false,
        name = name,
        description = "",
        admins = admins,
        relays = emptyList(),
        nostrGroupIdHex = nostrGroupIdHex,
        avatarUrl = null,
        avatarDim = null,
        avatarThumbhash = null,
        imageHashHex = null,
        encryptedMedia = encryptedMedia,
        disappearingMessageSecs = 0uL,
        archived = false,
        pendingConfirmation = false,
        unrecoverable = false,
        selfMembership = SelfMembershipFfi.MEMBER,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
        disbanding = false,
        disbandRequest = null,
        disbanded = false,
        reinitialized = false,
        successorGroupIdHex = null,
        successorStatus = null,
        welcomerAccountIdHex = null,
        viaWelcomeMessageIdHex = null,
    )

    /** An app state backed by [NoDrafts] and the given [accounts] and [activeAccountRef]. */
    fun appState(
        accounts: List<AccountSummaryFfi>,
        activeAccountRef: String,
        context: Context = ApplicationProvider.getApplicationContext(),
        accountIdHexResolver: (String) -> String? = { null },
        draftStore: DraftStore = DraftStore(NoDrafts),
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = draftStore,
            accountIdHexResolver = accountIdHexResolver,
            accounts = accounts,
            activeAccountRef = activeAccountRef,
        )

    /** A single-account app state whose resolver maps every reference to [accountIdHex]. */
    fun singleAccountAppState(
        accountRef: String,
        accountIdHex: String,
        context: Context = ApplicationProvider.getApplicationContext(),
    ): WhiteNoiseAppState =
        appState(
            accounts = listOf(account(accountRef, accountIdHex)),
            activeAccountRef = accountRef,
            context = context,
            accountIdHexResolver = { accountIdHex },
        )

    /** A public profile record with no picture, banner, or NIP-05 metadata. */
    fun userProfile(
        name: String,
        displayName: String = name,
        about: String? = null,
        lud16: String? = null,
    ) = UserProfileMetadataFfi(
        name = name,
        displayName = displayName,
        about = about,
        picture = null,
        banner = null,
        nip05 = null,
        lud16 = lud16,
    )

    /** An authenticated group-system event; vary retention or naming fields with `copy`. */
    fun groupSystemEvent(
        systemType: String,
        actorAccountIdHex: String? = null,
        subjectAccountIdHex: String? = null,
        actorDisplayName: String? = null,
        subjectDisplayName: String? = null,
    ) = GroupSystemEventFfi(
        provenance = GroupSystemEventProvenanceFfi.AUTHENTICATED_GROUP_STATE,
        actorDisplayName = actorDisplayName,
        subjectDisplayName = subjectDisplayName,
        systemType = systemType,
        text = "",
        actorAccountIdHex = actorAccountIdHex,
        subjectAccountIdHex = subjectAccountIdHex,
        name = null,
        oldName = null,
        oldRetentionSeconds = null,
        newRetentionSeconds = null,
    )
}

/** Shared Weekend-hikers group and profile fixture used by the details surface and route-motion baselines. */
internal object ShotsDetailsFixture {
    const val ACCOUNT_REF = "account-a"
    const val SELF_HEX = "1111111111111111111111111111111111111111111111111111111111111111"
    const val SELF_NPUB = "npub1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zygse4sl3h"
    const val PEER_HEX = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    const val PEER_NPUB = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
    const val PEER_SHORT_NPUB = "npub14242424...4qamrcaj"
    const val GROUP_HEX = "group-a"

    fun account() = ShotsFixtures.account(ACCOUNT_REF, SELF_HEX)

    fun member(
        memberId: String,
        local: Boolean = false,
    ) = AppGroupMemberRecordFfi(
        memberIdHex = memberId,
        account = if (local) ACCOUNT_REF else null,
        local = local,
    )

    fun groupMembers(): List<AppGroupMemberRecordFfi> =
        listOf(
            member(SELF_HEX, local = true),
            member(PEER_HEX),
            member("b".repeat(64)),
            member("c".repeat(64)),
            member("d".repeat(64)),
            member("e".repeat(64)),
        )

    fun group(
        admin: Boolean,
        blobBaseUrl: String,
    ) = ShotsFixtures
        .group(
            groupIdHex = GROUP_HEX,
            name = "Weekend hikers",
            admins = if (admin) listOf(SELF_HEX) else listOf(PEER_HEX),
            nostrGroupIdHex = "nostr-$GROUP_HEX",
            encryptedMedia = ShotsFixtures.encryptedMedia(blobBaseUrl),
        ).copy(
            endpoint = "endpoint",
            description = "Plans, trail conditions, carpools, and photos for the next weekend hike.",
            relays = listOf("wss://relay.example.com"),
        )

    fun roster(
        group: AppGroupRecordFfi,
        members: List<AppGroupMemberRecordFfi>,
    ) = GroupRosterFfi(
        groupIdHex = group.groupIdHex,
        members =
            members.map { entry ->
                GroupMemberDetailsFfi(
                    memberIdHex = entry.memberIdHex,
                    account = entry.account,
                    local = entry.local,
                    isAdmin = entry.memberIdHex in group.admins,
                    isSelf = entry.memberIdHex == SELF_HEX,
                    npub = "npub-${entry.memberIdHex}",
                    displayName = null,
                )
            },
        epoch = 1uL,
        rosterRevision = 1uL,
        selfMembership = group.selfMembership,
        memberCount = members.size.toUInt(),
        lifecycleState = GroupLifecycleStateFfi.STABLE,
    )

    fun appState(
        context: Context,
        profileHex: String? = null,
        profile: UserProfileMetadataFfi? = null,
        runtime: AppMarmotRuntime? = null,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(ShotsFixtures.NoDrafts),
            accountIdHexResolver = { reference ->
                when {
                    reference.equals(SELF_HEX, ignoreCase = true) || reference == SELF_NPUB -> SELF_HEX
                    profileHex != null &&
                        (reference.equals(profileHex, ignoreCase = true) || reference == PEER_NPUB) -> profileHex
                    else -> null
                }
            },
            accounts = listOf(account()),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = runtime,
            profileReader = { accountIdHex -> profile.takeIf { accountIdHex == profileHex } },
            profileDisplayNameReader = { accountIdHex ->
                if (accountIdHex != profileHex) null else profile?.displayName ?: PEER_SHORT_NPUB
            },
        )
}
