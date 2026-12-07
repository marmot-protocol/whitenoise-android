package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Regression tests for the Group Info edit screen title.
 *
 * The edit screen previously rendered the bare generic "Edit" (R.string.edit)
 * in its TopAppBar, which is ambiguous navigation copy. The screen must use a
 * dedicated descriptive title (edit_group_info_title) in the default locale
 * and every shipped locale, and the editor frame must show it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupEditScreenTitleTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val resDir =
        listOf(File("app/src/main/res"), File("src/main/res"))
            .firstOrNull(File::isDirectory) ?: error("Missing Android resources")

    private fun stringsFile(dirName: String): File = File(resDir, "$dirName/strings.xml")

    private val sourceFile =
        listOf(
            File("app/src/main/java/dev/ipf/whitenoise/android/ui/group/GroupEditScreen.kt"),
            File("src/main/java/dev/ipf/whitenoise/android/ui/group/GroupEditScreen.kt"),
        ).firstOrNull(File::isFile) ?: error("Missing GroupEditScreen source")

    private fun stringValue(
        file: File,
        name: String,
    ): String? {
        val match =
            Regex(
                """<string\s+name=["']${Regex.escape(name)}["'][^>]*>(.*?)</string>""",
                RegexOption.DOT_MATCHES_ALL,
            ).find(file.readText())
        return match?.groupValues?.get(1)?.trim()
    }

    @Test
    fun editScreenDedicatedTitleIsNotTheGenericEditLabel() {
        val defaultStrings = stringsFile("values")
        val title = stringValue(defaultStrings, "edit_group_info_title")
        val generic = stringValue(defaultStrings, "edit")
        assertTrue(
            "edit_group_info_title must differ from the bare generic 'Edit' label",
            title != null && generic != null && !title.equals(generic, ignoreCase = true),
        )
        assertTrue(
            "edit_group_info_title should name the object being edited (group info)",
            title!!.contains("group", ignoreCase = true),
        )
    }

    /** Edit screen delegates to its settings frame. */
    @Test
    fun editScreenDelegatesToItsSettingsFrame() {
        val screenBody = functionBody("GroupEditScreen")
        assertTrue(
            "Group edit Back must settle crop recovery before leaving through GroupEditScaffold",
            Regex(
                """GroupEditScaffold\s*\(\s*onBack\s*=\s*\{\s*cropRecovery\.settled\(\)\s*onBack\(\)\s*},""",
            ).containsMatchIn(screenBody),
        )
    }

    /** The editor frame shows the dedicated title and never the bare generic "Edit". */
    @Test
    fun groupEditFrameShowsTheDedicatedTitle() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent { WhiteNoiseTheme { GroupEditScaffold(onBack = {}) } }

        composeRule.onNodeWithText(context.getString(R.string.edit_group_info_title)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.edit)).assertDoesNotExist()
    }

    /** Body of the named function in the source under test. */
    private fun functionBody(functionName: String): String {
        val text = sourceFile.readText()
        // Strip comments so a commented-out reference cannot satisfy the check.
        val noComments =
            text
                .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
                .replace(Regex("""//[^\n]*"""), "")
        return noComments.functionBody(functionName)
    }
}
