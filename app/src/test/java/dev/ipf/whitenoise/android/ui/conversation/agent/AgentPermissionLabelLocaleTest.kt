package dev.ipf.whitenoise.android.ui.conversation.agent

import android.app.Application
import android.content.res.Configuration
import android.os.LocaleList
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** The short permission names promise no tighter limit than the agents document, in any shipped language. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentPermissionLabelLocaleTest {
    /**
     * Codex's workspaceWrite also writes to temporary folders, and Claude Code's plan mode can still run commands, so
     * neither name may say "only".
     */
    @Test
    fun noLanguageSaysOnlyWhereTheAgentAllowsMore() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        val tooTight =
            LANGUAGES.flatMap { language ->
                val configuration = Configuration(application.resources.configuration)
                configuration.setLocales(LocaleList(Locale.forLanguageTag(language)))
                val context = application.createConfigurationContext(configuration)
                listOf(R.string.agent_sandbox_workspace_write, R.string.agent_permission_plan)
                    .map(context::getString)
                    .filter(ONLY::containsMatchIn)
                    .map { "$language: $it" }
            }

        assertEquals(emptyList<String>(), tooTight)
    }

    private companion object {
        val LANGUAGES = listOf("en", "de", "es", "fi", "fr", "it", "pt", "ru", "tr", "zh", "zh-Hant")
        const val ONLY_WORDS = "only|nur|solo|sólo|vain|seulement|uniquement|só|apenas|только|sadece|yalnızca"
        val ONLY = Regex("(?<!\\p{L})($ONLY_WORDS)(?!\\p{L})|[仅僅只]", RegexOption.IGNORE_CASE)
    }
}
