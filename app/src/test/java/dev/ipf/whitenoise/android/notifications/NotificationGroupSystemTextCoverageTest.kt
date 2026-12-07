package dev.ipf.whitenoise.android.notifications

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * NotificationFirstPostIntegrationTest owns the structured text of non-rename events, the second person for the local
 * account and the conversation title of system rows. This gate keeps the two rules an English first post cannot see.
 */
class NotificationGroupSystemTextCoverageTest {
    /** An unresolved actor reaches the shared summary unnamed, and the summary uses the localized copy. */
    @Test
    fun groupSystemSummaryKeepsUnresolvedActorsUnnamedAndLocalized() {
        val body =
            resolutionSource()
                .readText()
                .substringAfter("internal class NotificationGroupSystemTextResolver")
                .substringBefore("internal fun notificationGroupSystemCopy")

        assertTrue(
            "member/admin system notifications should reuse the localized group-system summary path",
            "copy = notificationGroupSystemCopy(context)" in body,
        )
        assertTrue(
            "an unresolved actor must reach the shared summary unnamed, never pre-replaced with Someone",
            "GroupSystemEvents.actorNameOrSomeone(" in body &&
                "?: context.getString(R.string.group_system_someone)" !in body,
        )
    }

    /** Finds the extracted notification-resolution source from either Gradle test working directory. */
    private fun resolutionSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/NotificationFirstPostResolution.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/NotificationFirstPostResolution.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing NotificationFirstPostResolution.kt source file")
}
