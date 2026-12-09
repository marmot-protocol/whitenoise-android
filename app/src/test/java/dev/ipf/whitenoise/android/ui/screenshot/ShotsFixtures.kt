package dev.ipf.whitenoise.android.ui.screenshot

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.state.DraftPersistence

/** Records the screenshot tests render; vary the rarer fields with `copy`. */
internal object ShotsFixtures {
    /** Draft persistence that starts empty and keeps nothing. */
    object NoDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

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
        welcomerAccountIdHex = null,
        viaWelcomeMessageIdHex = null,
    )
}
