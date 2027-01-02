package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.chatsControllerSource
import dev.ipf.whitenoise.android.conversationControllerSource
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.notificationDeliveryControllerSource
import java.io.File

/** Requires the ownership check between the pin order read and its publication. */
internal fun String.hasPinMoveSettlementFence(): Boolean {
    val body = functionSection("movePinnedSelection")
    val write = body.indexOf("setPinnedChatOrder(owner.accountRef, next)")
    val read = body.indexOf("val confirmed =", write.coerceAtLeast(0))
    val publish = body.indexOf("applyPinState(ChatPinStateFfi(confirmed))", read.coerceAtLeast(0))
    if (write < 0 || read < write || publish < read) return false
    val guard =
        Regex(
            "if\\s*\\(\\s*confirmed\\s*==\\s*null\\s*\\|\\|\\s*" +
                "!controller\\.chatListActionIsCurrent\\(owner\\)\\s*\\)\\s*\\{\\s*" +
                "return@runExclusive\\s+ChatListPinMoveResult\\.UNCONFIRMED",
        )
    return guard.containsMatchIn(body.substring(read, publish))
}

/** Finds suspended functions that later assign mutable state owned by their class. */
internal fun asyncPublicationCandidates(
    fileName: String,
    source: String,
    sections: List<Pair<String, String>> = source.functionSections(),
): Set<String> {
    val mutableFields =
        Regex("""(?m)^ {4}(?:(?:private|internal|public|protected)\s+)?(?:lateinit\s+)?var\s+(\w+)""")
            .findAll(source)
            .map { it.groupValues[1] }
            .toSet()
    return sections.mapNotNullTo(mutableSetOf()) { (name, body) ->
        if ("suspend" !in body.substringBefore('(')) {
            return@mapNotNullTo null
        }
        val suspensionIndex =
            listOf(
                "withContext(",
                ".await()",
                "awaitAll()",
                "delay(",
                "marmotIo {",
                "marmotTransfer {",
                "marmotTransfer(",
            ).map(body::indexOf)
                .filter { it >= 0 }
                .minOrNull()
                ?: return@mapNotNullTo null
        val afterSuspension = body.substring(suspensionIndex)
        val writesSharedField =
            mutableFields.any { field ->
                Regex("""\b${Regex.escape(field)}\s*(?:=|\+=|-=|\+\+|--)""")
                    .containsMatchIn(afterSuspension)
            }
        if (writesSharedField) "$fileName:$name" else null
    }
}

/** Splits class members, plus the top-level extension functions of each controller topic file. */
internal fun controllerFunctionSections(files: List<File>): List<Pair<String, String>> {
    val (classFile, topicFiles) = files.first() to files.drop(1)
    return classFile.readText().functionSections() +
        topicFiles.flatMap { it.readText().functionSections(indentation = "") }
}

/** Splits functions at one declaration indentation into bounded source-policy windows. */
internal fun String.functionSections(indentation: String = "    "): List<Pair<String, String>> {
    val declarations =
        Regex(
            """(?m)^${Regex.escape(indentation)}(?:(?:private|internal|public|protected)\s+)?""" +
                """(?:(?:suspend|inline|operator|override|open)\s+)*fun\s+(?:\w+\.)?(\w+)\s*\(""",
        ).findAll(this).toList()
    return declarations.mapIndexed { index, match ->
        val end = declarations.getOrNull(index + 1)?.range?.first ?: length
        match.groupValues[1] to substring(match.range.first, end)
    }
}

/** Finds the named class member or top-level helper without borrowing the next helper's guards. */
internal fun String.functionSection(functionName: String): String =
    (functionSections() + functionSections(indentation = "")).firstOrNull { it.first == functionName }?.second
        ?: error("Missing function $functionName")

/** Loads the production files that own audited latest-wins paths. */
internal fun productionSources(): Map<String, String> =
    listOf(
        "StalenessGuard.kt",
        "AppState.kt",
        "AppProfilePresentations.kt",
        "AppLauncherShortcuts.kt",
        "AppContactDetails.kt",
        "AppIdentityImport.kt",
        "NotificationDeliveryController.kt",
        "ChatsController.kt",
        "ConversationController.kt",
        "ConversationGroupRecovery.kt",
        "ConversationTimelineSession.kt",
        "ConversationMutationPresentation.kt",
        "GroupPendingCommitWatch.kt",
        "AccountUnreadStore.kt",
        "AttachmentOpenCoordinator.kt",
        "AttachmentTransferCoordinator.kt",
        "ConversationInitialPresentationWarm.kt",
        "ConversationCardPostSynchronizer.kt",
        "TtsController.kt",
        "TtsPaceTracker.kt",
        "MessageDraftLocks.kt",
        "MessageForwarding.kt",
        "DirectChatResolution.kt",
    ).associateWith(::productionSource)

/** Loads one production source; split controllers include their topic files. */
internal fun productionSource(fileName: String): String =
    when (fileName) {
        "ChatsController.kt" -> chatsControllerSource()
        "ConversationController.kt" -> conversationControllerSource()
        "NotificationDeliveryController.kt" -> notificationDeliveryControllerSource()
        else -> packageSource(fileName)
    }

/** Locates one production source from either the module or repository working directory. */
private fun packageSource(fileName: String): String {
    val packages = listOf("state", "audio/tts", "core", "media/editor", "notifications")
    val root = mainSourceFile()
    return packages
        .asSequence()
        .map { packageName -> File(root, "$packageName/$fileName") }
        .firstOrNull(File::isFile)
        ?.readText()
        ?: error("Missing production source $fileName")
}
