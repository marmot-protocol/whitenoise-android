package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.Nip05Address
import dev.ipf.whitenoise.android.core.ProfileFieldValidation
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.ui.parsedOpenableMarkdownLink

internal data class ProfileSheetMetadata(
    val displayName: String?,
    val pictureUrl: String?,
    val bannerUrl: String?,
    val about: String?,
    val nip05: String?,
    val lightningAddress: String?,
    val website: String?,
)

private inline fun firstSanitizedProfileField(
    vararg candidates: String?,
    sanitize: (String?) -> String?,
): String? = candidates.firstNotNullOfOrNull(sanitize)

private fun sanitizedProfileNip05(raw: String?): String? =
    raw
        ?.trim()
        ?.takeIf(Nip05Address::isDeclared)

private fun sanitizedProfileLightningAddress(raw: String?): String? =
    raw
        ?.trim()
        ?.takeIf { it.isNotEmpty() && ProfileFieldValidation.isAcceptableLud16(it) }

/**
 * The kind-0 website (#5564) canonicalized through the shared link policy, so display and the
 * eventual open see the same destination. Only http(s) qualifies: a stored `mailto:` or any
 * other scheme is not a website and never becomes tappable.
 */
private fun sanitizedProfileWebsite(raw: String?): String? =
    parsedOpenableMarkdownLink(raw.orEmpty())
        ?.destination
        ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }

/**
 * Keeps locally materialized fields authoritative without letting a sparse or
 * invalid cached record hide richer metadata carried by a discovery result.
 */
internal fun resolveProfileSheetMetadata(
    cached: UserProfileMetadataFfi?,
    discovered: UserProfileMetadataFfi?,
    cachedAvatarUrl: String?,
    website: String? = null,
): ProfileSheetMetadata =
    ProfileSheetMetadata(
        displayName =
            firstSanitizedProfileField(
                cached?.displayName,
                discovered?.displayName,
                cached?.name,
                discovered?.name,
                sanitize = ProfileSanitizer::displayName,
            ),
        pictureUrl =
            firstSanitizedProfileField(
                cachedAvatarUrl,
                cached?.picture,
                discovered?.picture,
                sanitize = ProfileSanitizer::protocolImageUrl,
            ),
        bannerUrl =
            firstSanitizedProfileField(
                cached?.banner,
                discovered?.banner,
                sanitize = ProfileSanitizer::protocolImageUrl,
            ),
        about =
            firstSanitizedProfileField(
                cached?.about,
                discovered?.about,
                sanitize = ProfileSanitizer::about,
            ),
        nip05 =
            firstSanitizedProfileField(
                cached?.nip05,
                discovered?.nip05,
                sanitize = ::sanitizedProfileNip05,
            ),
        lightningAddress =
            firstSanitizedProfileField(
                cached?.lud16,
                discovered?.lud16,
                sanitize = ::sanitizedProfileLightningAddress,
            ),
        website = sanitizedProfileWebsite(website),
    )
