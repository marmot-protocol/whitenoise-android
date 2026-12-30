package dev.ipf.whitenoise.android.state

/** Excludes the acting account and members who left before the queue reached this batch. */
internal fun ConversationController.eligibleRemovalTargets(targets: List<String>): List<String> =
    targets.distinctBy(String::lowercase).filter {
        !it.equals(conversationAccountIdHex, ignoreCase = true) && authoritativeAdministrationTarget(it) != null
    }

/** Maps the submitted subset back to each original ticket, including members who left before dispatch. */
internal fun submittedRemovals(
    targets: List<String>,
    attempted: List<String>,
): List<Boolean> = targets.map { ref -> attempted.any { it.equals(ref, ignoreCase = true) } }
