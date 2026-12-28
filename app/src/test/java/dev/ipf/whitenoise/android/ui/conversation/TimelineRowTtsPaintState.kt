package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** Builds an app state with one running local-signing account for TTS paint tests. */
internal fun paintTestAppState(
    context: android.content.Context,
    accountRef: String,
    accountId: String,
) = WhiteNoiseAppState(
    context = context,
    draftStore = DraftStore(NoOpDraftPersistence),
    accountIdHexResolver = { null },
    accounts =
        listOf(
            AccountSummaryFfi(
                label = accountRef,
                accountIdHex = accountId,
                localSigning = true,
                externalSigning = false,
                signedOut = false,
                running = true,
                unlinked = false,
            ),
        ),
    activeAccountRef = accountRef,
)

/** Supplies the named group for read-aloud highlighting tests. */
internal fun paintTestGroup(
    groupId: String,
    accountId: String,
) = conversationTestGroup(groupId = groupId, name = "Read-aloud paint group", adminId = accountId)
