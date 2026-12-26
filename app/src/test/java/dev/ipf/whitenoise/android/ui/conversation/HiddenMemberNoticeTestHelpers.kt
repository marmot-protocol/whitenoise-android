package dev.ipf.whitenoise.android.ui.conversation

import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.reportHiddenMemberChangeFailure

/** Queues a hidden member-change failure notice on [WhiteNoiseAppState] for conversation send feedback tests. */
internal fun WhiteNoiseAppState.queueHiddenMemberChangeFailure(
    accountRef: String,
    @StringRes titleRes: Int,
    groups: List<String>,
) = reportHiddenMemberChangeFailure(accountRef, titleRes, groups) { true }
