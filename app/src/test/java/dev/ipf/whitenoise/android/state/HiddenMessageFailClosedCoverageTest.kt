package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Invariant gate (#5909): no production reader treats an unreadable hidden-message store as "nothing hidden".
 *
 * The hide list for "Delete for me" lives in a Keystore-encrypted store that can fail to open. Its only app-state
 * accessor, `hiddenMessageIdsInGroupOrNull`, answers `null` for that case, and every reader must withhold what it
 * would show rather than fall back to an empty list. This gate keeps the fail-open accessor from returning, keeps
 * the store's fail-open reads private to their own file, and pins the readers of the nullable answer, so a new reader
 * is reviewed for its unreadable case before it ships. `HiddenMessageStoreUnreadableTest` owns the behavior.
 */
class HiddenMessageFailClosedCoverageTest {
    /** The accessor that turned an unreadable store into an empty hide list stays gone from production code. */
    @Test
    fun failOpenAccessorIsNotDeclared() {
        val declarations = mainSources().filter { (_, text) -> FAIL_OPEN_ACCESSOR.containsMatchIn(text) }.keys
        assertEquals(emptySet<String>(), declarations)
    }

    /** The store's empty-on-failure reads are used only by the preference object that declares them. */
    @Test
    fun failOpenStoreReadsStayInTheirOwnFile() {
        val readers = mainSources().filter { (_, text) -> FAIL_OPEN_STORE_READ.containsMatchIn(text) }.keys
        assertEquals(setOf(STORE_FILE), readers)
    }

    /** No caller converts the nullable hide list to an empty one. */
    @Test
    fun nullableHideListIsNeverEmptied() {
        val emptied =
            mainSources().flatMap { (path, text) ->
                EMPTIED_ANSWER.findAll(text).map { "$path: ${it.value}" }.toList()
            }
        assertEquals(emptyList<String>(), emptied)
    }

    /** Each reader of the nullable hide list is pinned, so a new one is reviewed for its unreadable case. */
    @Test
    fun hideListReadersArePinned() {
        val readers =
            mainSources()
                .filter { (path, text) -> path != ACCESSOR_FILE && HIDE_LIST_READ.containsMatchIn(text) }
                .keys
        assertEquals(PINNED_READERS, readers)
    }

    /**
     * Global search drops a chat's matches while its hide list cannot be read, so its recheck effect must wake on a
     * recovered hide list. Otherwise a mounted search stays empty until the query changes.
     */
    @Test
    fun globalSearchRechecksWhenTheHideListRecovers() {
        val effects = appModuleSource(SEARCH_SESSION).functionBody("GlobalSearchResultsRecheckEffects")
        assertTrue(
            "GlobalSearchResultsRecheckEffects must observe hide-list recoveries",
            "val hideListRecoveries = rememberHiddenMessageStoreRecoveryRevision(appState)" in effects,
        )
        assertTrue(
            "the recovery revision must key the recheck wakeup",
            Regex("""LaunchedEffect\(controller, [^)]*hideListRecoveries\)""").containsMatchIn(effects),
        )
    }

    /**
     * A composed reader that withholds content while a hide list is unreadable registers for recovery, which keeps
     * the scheduled reread going while it is shown and hands it the revision that tells it to read again.
     */
    @Test
    fun composedHideListReadersRegisterForRecovery() {
        val sources = mainSources()
        val unregistered =
            COMPOSED_RECOVERY_READERS.filterNot { path ->
                "rememberHiddenMessageStoreRecoveryRevision(appState)" in checkNotNull(sources[path]) { path }
            }
        assertEquals(emptyList<String>(), unregistered)
    }

    /** Production Kotlin sources keyed by their path below the app package, with comments removed. */
    private fun mainSources(): Map<String, String> {
        val root = appModuleFile("src/main/java")
        assertTrue("main sources must be found", root.isDirectory)
        return appMainKotlinFiles().associate { file -> relativePath(root, file) to stripComments(file.readText()) }
    }

    /** [file]'s path below the app package root. */
    private fun relativePath(
        root: File,
        file: File,
    ): String = file.relativeTo(root).invariantSeparatorsPath.removePrefix(PACKAGE_PATH)

    /** [source] without line and block comments, so KDoc that names an API is not read as a call. */
    private fun stripComments(source: String): String = source.replace(BLOCK_COMMENT, "").replace(LINE_COMMENT, "")

    private companion object {
        const val PACKAGE_PATH = "dev/ipf/whitenoise/android/"
        const val STORE_FILE = "state/MessageHidePreferences.kt"
        const val ACCESSOR_FILE = "state/AppStateHiddenMessages.kt"
        const val SEARCH_SESSION = "src/main/java/dev/ipf/whitenoise/android/ui/chats/GlobalSearchResultsSession.kt"
        val FAIL_OPEN_ACCESSOR = Regex("""fun\s+WhiteNoiseAppState\.hiddenMessageIdsInGroup\s*\(""")
        val FAIL_OPEN_STORE_READ = Regex("""\b(readHiddenIds|readHiddenMessageIds|readHiddenMessageIdsByKey)\s*\(""")
        val HIDE_LIST_READ = Regex("""\b(hiddenMessageIdsInGroupOrNull|requireHiddenMessageIdsInGroup)\s*\(""")
        val EMPTIED_ANSWER =
            Regex("""hiddenMessageIdsInGroupOrNull\([^()]*\)\s*(\.orEmpty\(\)|\?:\s*(emptySet|setOf)\(\))""")
        val BLOCK_COMMENT = Regex("""/\*[\s\S]*?\*/""")
        val LINE_COMMENT = Regex("""//[^\n]*""")

        /** Composed readers that withhold content on an unreadable hide list and must recover without a tap. */
        val COMPOSED_RECOVERY_READERS =
            listOf(
                "ui/chats/GlobalSearchResultsSession.kt",
                "ui/conversation/ConversationSearchMatches.kt",
                "ui/profile/ProfileLastMessageRefresh.kt",
            )

        val PINNED_READERS =
            setOf(
                "state/AppStateNotificationContent.kt",
                "state/ChatListPhotoWarmTargets.kt",
                "state/ConversationControllerProjection.kt",
                "state/ConversationInitialTimeline.kt",
                "state/ForwardLocalAttachmentAvailability.kt",
                "state/ForwardOffWindowLookup.kt",
                "state/ForwardTextSourceValidation.kt",
                "state/HiddenMessageStoreRecovery.kt",
                "state/NotificationCandidateGate.kt",
                "state/ProfileGroupLastMessageLookup.kt",
                "state/TimelineIncrementalApply.kt",
                "state/TimelineIncrementalApplySupport.kt",
                "state/TimelineRowReplacement.kt",
                "ui/chats/GlobalSearchResultsSession.kt",
                "ui/conversation/ConversationHistorySearch.kt",
                "ui/conversation/ConversationMessageNavigator.kt",
                "ui/conversation/ConversationSearchMatches.kt",
                "ui/medialibrary/SharedLinkHistory.kt",
                "ui/profile/ProfileLastMessageRefresh.kt",
            )
    }
}
