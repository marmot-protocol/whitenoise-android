package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme

/** Shared builders for the UI tests outside the conversation packages. */
internal object UiOtherFixtures {
    object NoDrafts : DraftPersistence by NoOpDraftPersistence

    /** A successful publishUserProfile proxy returns the submitted metadata. */
    fun publishedProfile(args: Array<out Any?>): UserProfileMetadataFfi = args[1] as UserProfileMetadataFfi

    /** Copy the result to change a signing or lifecycle flag. */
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

    fun appState(
        context: Context,
        activeAccountRef: String?,
        accounts: List<AccountSummaryFfi> = emptyList(),
        accountIdHexResolver: suspend (String) -> String? = { null },
        draftStore: DraftStore = DraftStore(NoDrafts),
    ) = WhiteNoiseAppState(
        context = context,
        draftStore = draftStore,
        accountIdHexResolver = accountIdHexResolver,
        accounts = accounts,
        activeAccountRef = activeAccountRef,
    )

    /** A stable, read, unpinned member row; copy the result to change any other field. */
    fun chatListRow(
        groupIdHex: String,
        title: String,
    ) = StateRecords.chatListRow(groupIdHex = groupIdHex, title = title, updatedAt = 0uL)

    /** Supplies a single Blossom endpoint whose base URL can be overridden by UI fixtures. */
    fun encryptedMedia(blobBaseUrl: String = "https://blossom.example") =
        StateRecords.encryptedMedia(
            defaultBlobEndpoints = listOf(AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = blobBaseUrl)),
        )

    /** A legacy-profile member group with no profile; copy the result to change any other field. */
    fun groupRecord(
        groupIdHex: String,
        nostrGroupIdHex: String,
    ) = StateRecords.groupRecord(
        groupIdHex = groupIdHex,
        endpoint = "endpoint",
        nostrGroupIdHex = nostrGroupIdHex,
        encryptedMedia = encryptedMedia(),
    )
}

/** Sets [content] inside [WhiteNoiseTheme]; a null [darkTheme] follows the system setting like the theme default. */
internal fun ComposeContentTestRule.setUiOtherContent(
    darkTheme: Boolean? = null,
    amoled: Boolean = false,
    fontScale: Float = 1f,
    content: @Composable () -> Unit,
) = setContent {
    WhiteNoiseTheme(
        darkTheme = darkTheme ?: isSystemInDarkTheme(),
        amoled = amoled,
        fontScale = fontScale,
        content = content,
    )
}
