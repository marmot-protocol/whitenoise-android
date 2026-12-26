package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.ChatNotificationModeFfi.ALL
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.whitenoise.android.notifications.ConversationAlertPreferences
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import org.robolectric.RuntimeEnvironment

// Shared by the tests of the per-chat notification mode (#5283): an app state whose MDK mute boundary is a fake.

/** The file behind the production alert-choice adapter. */
internal const val CONVERSATION_ALERTS = "whitenoise.conversation_alerts"

/** Runs [block], then waits for every job it started on the account-owned mutation scope. */
internal suspend fun <T> WhiteNoiseAppState.joiningOwnedWork(block: suspend () -> T): T {
    val before =
        mutationsScope.coroutineContext.job.children
            .toSet()
    return block().also {
        (
            mutationsScope.coroutineContext.job.children
                .toSet() - before
        ).joinAll()
    }
}

/** Points the process-wide alert-choice adapter for this state's context at [prefs], and returns it. */
internal fun WhiteNoiseAppState.installAlertPreferences(prefs: SharedPreferences): ConversationAlertPreferences {
    val alerts = ConversationAlertPreferences(appContext, prefs)
    Class
        .forName("dev.ipf.whitenoise.android.state.AppStateNotificationMutesKt")
        .getDeclaredField("alertPreferenceHolder")
        .apply { isAccessible = true }
        .set(null, appContext to alerts)
    return alerts
}

/** The real alert-choice preferences of this state's context, behind a [CommitSwitch] a test can make fail. */
internal fun WhiteNoiseAppState.alertCommitSwitch(): CommitSwitch {
    val alerts = appContext.getSharedPreferences(CONVERSATION_ALERTS, Context.MODE_PRIVATE)
    return CommitSwitch(alerts)
}

/** Real preferences whose commits report failure, without writing, once [failing] is set. */
internal class CommitSwitch(
    private val delegate: SharedPreferences,
) : SharedPreferences by delegate {
    @Volatile var failing = false

    /** Hands out an editor whose commit fails, without writing, while [failing] is set. */
    override fun edit(): SharedPreferences.Editor {
        val editor = delegate.edit()
        return object : SharedPreferences.Editor by editor {
            /** Commits through the real editor unless commits are failing. */
            override fun commit(): Boolean = !failing && editor.commit()
        }
    }
}

/**
 * Builds an app state for signed-in alice and bob whose MDK mute boundary is [ChatModeGateway] on [mdk], or on the
 * test scheduler when it is null, with no runtime or network. Main runs on the test scheduler, so work on the
 * account-owned mutation scope runs under [runTest] — tear down with [joinScopesAndResetMain]. Pass a real
 * dispatcher as [mdk] to hold an MDK call.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.chatModeState(mdk: CoroutineDispatcher? = null): Pair<WhiteNoiseAppState, ChatModeGateway> {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val context = RuntimeEnvironment.getApplication()
    context
        .getSharedPreferences("whitenoise.chat_mute", Context.MODE_PRIVATE)
        .edit()
        .clear()
        .commit()
    val state =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf("alice", "bob").map { UiOtherFixtures.account(it, it) },
            activeAccountRef = "alice",
        )
    val gateway = ChatModeGateway()
    WhiteNoiseAppState::class.java.getDeclaredField("chatMuteRepository").apply {
        isAccessible = true
        set(state, ChatMuteRepository(gateway, mdk ?: UnconfinedTestDispatcher(testScheduler)))
    }
    return state to gateway
}

/** MDK's per-chat settings for any account and group, with switchable read and write failures. */
internal class ChatModeGateway : ChatMuteGateway {
    val settings = mutableMapOf<Pair<String, String>, ChatNotificationSettingsFfi>()
    var failReads = false
    var failWrites = false
    var writes = 0

    /** Runs inside each mode write after MDK stored the mode and before the call returns. */
    var duringModeWrite: () -> Unit = {}

    /** Runs once inside the next settings read, before it returns, then clears itself. */
    var duringRead: () -> Unit = {}

    /** The stored mode for one chat. */
    fun mode(
        accountRef: String,
        groupIdHex: String,
    ) = read(accountRef, groupIdHex).mode

    /** Returns the chat's settings, defaulting to an unmuted All chat, after running [duringRead] once. */
    override fun read(
        accountRef: String,
        groupIdHex: String,
    ): ChatNotificationSettingsFfi {
        check(!failReads) { "read failed" }
        val hook = duringRead
        duringRead = {}
        hook()
        val unmutedAll = ChatNotificationSettingsFfi(accountRef, accountRef, groupIdHex, false, null, 0, ALL)
        return settings[accountRef to groupIdHex] ?: unmutedAll
    }

    /** Mutes are not part of these tests. */
    override fun mute(
        accountRef: String,
        groupIdHex: String,
        mutedUntilMs: Long?,
    ): ChatNotificationSettingsFfi = error("mute is outside this test")

    /** Unmutes are not part of these tests. */
    override fun unmute(
        accountRef: String,
        groupIdHex: String,
    ): ChatNotificationSettingsFfi = error("unmute is outside this test")

    /** Stores [mode] unless writes are failing, then runs [duringModeWrite] while the call is still in flight. */
    override fun setMode(
        accountRef: String,
        groupIdHex: String,
        mode: ChatNotificationModeFfi,
    ): ChatNotificationSettingsFfi {
        val failing = failWrites
        val updated = read(accountRef, groupIdHex).copy(mode = mode)
        check(!failing) { "write failed" }
        settings[accountRef to groupIdHex] = updated
        writes++
        duringModeWrite()
        return updated
    }
}
