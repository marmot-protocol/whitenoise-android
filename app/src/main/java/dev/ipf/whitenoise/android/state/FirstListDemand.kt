package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether a screen is coming to draw the app's first chat list, and which rows read ahead for it are out of date
 * (#5948). Safe from any thread, because MarmotKit events arrive off the main thread.
 */
internal class FirstListDemand {
    /** Whether such a screen is opening or visible. The application answers; without one, assume it is. */
    @Volatile
    var hasScreen: () -> Boolean = { true }

    /** How long the first list may wait for its stored pictures, in milliseconds. */
    @Volatile
    var avatarBudgetMillis: Long = FIRST_FRAME_DURABLE_AVATAR_BUDGET_MS

    private val outdated = ConcurrentHashMap<String, Long>()
    private val keptForScreen = ConcurrentHashMap.newKeySet<String>()

    /** Identifies the rows stored for [accountRef] now, to pass to [isCurrent] once they are read. */
    fun capture(accountRef: String): Long = outdated[accountRef] ?: 0L

    /** Whether nothing outdated [accountRef]'s rows since [captured]. */
    fun isCurrent(
        accountRef: String,
        captured: Long,
    ): Boolean = capture(accountRef) == captured

    /** Marks every row read so far for [accountRef] as out of date. */
    fun markOutdated(accountRef: String) {
        outdated.merge(accountRef, 1L, Long::plus)
    }

    /** Notes that [accountRef]'s rows went out of date and stay only for the screen that is about to draw them. */
    fun keepForScreen(accountRef: String) {
        keptForScreen.add(accountRef)
    }

    /** Removes and returns the accounts given to [keepForScreen], because that screen is gone. */
    fun takeKeptForScreen(): List<String> = keptForScreen.toList().onEach(keptForScreen::remove)
}

/** The account whose chats [event] changed, or null for an event that changes no chat list. */
internal fun accountWithChangedChats(event: MarmotEventFfi): String? =
    when (event) {
        is MarmotEventFfi.MessageReceived -> event.received.accountLabel
        is MarmotEventFfi.ProjectionUpdated -> event.update.accountLabel
        is MarmotEventFfi.GroupEvent -> event.accountLabel
        is MarmotEventFfi.GroupStateUpdated -> event.accountLabel
        is MarmotEventFfi.GroupJoined -> event.accountLabel
        is MarmotEventFfi.ChatHistoryImportsChanged -> event.accountLabel
        is MarmotEventFfi.DeviceUnlinked -> event.accountLabel
        else -> null
    }

/** Drops [accountRef]'s stored rows, and any still being read for it, because its chats changed. Any thread. */
internal fun AccountSwitchLocalSnapshotHandoff.discardOutdated(accountRef: String) {
    firstList.markOutdated(accountRef)
    pending.updateAndGet { stored -> stored?.takeUnless { it.accountRef == accountRef } }
}

/**
 * Whether a screen is coming that will take the stored rows at once, rather than after an unlock or a later launch. A
 * screen that opens before App Lock decided whether to cover it counts as covered.
 */
private fun WhiteNoiseAppState.firstListIsAboutToDraw(): Boolean {
    val locked = appLock.required && !appLock.foregroundWorkAllowed
    return accountSwitchHandoff.firstList.hasScreen() && !locked
}

/**
 * Drops rows stored for a first chat list that nobody is about to draw once [event] changes them, so opening the app
 * later starts from the live list. With a screen waiting they stay until it is gone: the live list replaces them right
 * after they draw, and dropping them would only lengthen the splash.
 */
internal fun WhiteNoiseAppState.discardOutdatedFirstList(event: MarmotEventFfi) {
    val accountRef = accountWithChangedChats(event) ?: return
    accountSwitchHandoff.firstList.keepForScreen(accountRef)
    // Checked after noting it, so a screen that goes away meanwhile drops the rows here or in its own callback.
    if (!firstListIsAboutToDraw()) accountSwitchHandoff.discardOutdated(accountRef)
}

/** [AccountSwitchPreloadPlan] without the first list's rows and pictures when a startup has no screen for them. */
internal fun WhiteNoiseAppState.withoutUnseenFirstList(plan: AccountSwitchPreloadPlan): AccountSwitchPreloadPlan {
    if (!plan.startupRestoration || accountSwitchHandoff.firstList.hasScreen()) return plan
    accountSwitchHandoff.startupPrefetch.replace(null)
    return plan.copy(loadLocalRows = false)
}

/**
 * Follows the screen that shows the chat list. One that is [expected] before a background start needs its rows starts
 * the read that start skipped. One that is gone drops the rows that went out of date while it was to draw them.
 */
internal fun WhiteNoiseAppState.onChatListScreenExpected(expected: Boolean) {
    if (expected) {
        accountSwitchHandoff.startupPrefetch.takeSkipped()?.let(::beginStartupChatListPrefetch)
    } else {
        accountSwitchHandoff.firstList.takeKeptForScreen().forEach(accountSwitchHandoff::discardOutdated)
    }
}

/** Without a screen no rows were read to count, so the unread counts come from MarmotKit's own totals (#5948). */
internal fun WhiteNoiseAppState.refreshUnreadWithoutRows() {
    if (accountSwitchHandoff.firstList.hasScreen()) return
    mutationsScope.launch { refreshAccountUnreadCounts(loadMemberRosters = false) }
}
