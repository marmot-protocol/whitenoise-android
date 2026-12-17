package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** Shared preference and [WhiteNoiseAppState] builders for Settings screenshot baselines. */
internal object ShotsSettingsFixtures {
    /** Clears and returns the private [SharedPreferences] named [name] on [context]. */
    fun clearedPrefs(
        name: String = "whitenoise",
        context: Context = ApplicationProvider.getApplicationContext(),
    ): SharedPreferences =
        context.getSharedPreferences(name, Context.MODE_PRIVATE).also {
            it.edit().clear().commit()
        }

    /** A [WhiteNoiseAppState] backed by [DraftStore.forContext] for Settings screen baselines. */
    fun settingsAppState(
        activeAccountRef: String = "missing-account",
        accounts: List<AccountSummaryFfi> = emptyList(),
        context: Context = ApplicationProvider.getApplicationContext(),
        preferences: SharedPreferences? = null,
    ): WhiteNoiseAppState =
        if (preferences != null) {
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = accounts,
                activeAccountRef = activeAccountRef,
                preferences = preferences,
            )
        } else {
            ShotsFixtures.appState(
                accounts = accounts,
                activeAccountRef = activeAccountRef,
                context = context,
                draftStore = DraftStore.forContext(context),
            )
        }
}
