package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.EventsSubscription
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.media.editor.nativeHandleStub
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertTrue
import java.lang.reflect.Proxy

/**
 * A group conversation whose bound account is not the active one, on a scripted native engine. Poll and
 * sticker action tests use it to prove sends pin the conversation's account and reach MDK unchanged.
 */
internal object ConversationActionFixtures {
    const val PREVIOUS_REF = "alice"
    const val TARGET_REF = "bob"
    val PREVIOUS_ID = "a1".repeat(32)
    val TARGET_ID = "e5".repeat(32)
    val GROUP_ID = "b2".repeat(32)
    val MESSAGE_ID = "c3".repeat(32)

    /**
     * Opens the pinned group conversation and confirms it can send before the test acts. A text send looks up the
     * user's own emoji through [customEmojiReader] when one is given, instead of reading them from MDK.
     */
    suspend fun controller(
        state: WhiteNoiseAppState,
        clockMillis: () -> Long = System::currentTimeMillis,
        customEmojiReader: (suspend (String) -> List<LocalEmojiArtwork>)? = null,
    ) = ConversationController(
        state,
        group(),
        initialMemberSnapshot = memberSnapshot(),
        accountRefOverride = TARGET_REF,
        clockMillis = clockMillis,
        customEmojiReader = customEmojiReader,
        groupRosterReader = { _, _ ->
            GroupRosterFfi(
                GROUP_ID,
                listOf(GroupMemberDetailsFfi(TARGET_ID, TARGET_REF, true, true, true, "npub-$TARGET_ID", null)),
                1uL,
                1uL,
                SelfMembershipFfi.MEMBER,
                1u,
                GroupLifecycleStateFfi.STABLE,
            )
        },
    ).also {
        it.retryMembers()
        assertTrue(it.canSendMessages)
    }

    /** Routes every native call except object identity to [call], with mangled inline-class names trimmed. */
    fun native(call: (String, Array<out Any?>) -> Any?): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "conversation-action-test-native"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> call(name, args.orEmpty())
            }
        } as MarmotInterface

    /** Keeps profile projection live when a test drives changes through the attached conversation. */
    fun quietEvents(): EventsSubscription = nativeHandleStub(QuietEvents::class.java)

    private class QuietEvents : EventsSubscription(NoPointer) {
        override suspend fun next(): MarmotEventFfi? = awaitCancellation()

        override fun destroy() = Unit

        override fun close() = Unit
    }

    /** A one-event send summary with the given acceptance outcome. */
    fun summary(disposition: SendAcceptDispositionFfi = SendAcceptDispositionFfi.PUBLISHED) =
        SendSummaryFfi(1u, listOf(MESSAGE_ID), disposition, SendMaintenanceDispositionFfi.READY)

    /** Builds an app state on [native] with [activeAccountRef] active, by default the previous account. */
    fun appState(
        native: MarmotInterface,
        activeAccountRef: String = PREVIOUS_REF,
        marmotIoDispatcher: CoroutineDispatcher = MarmotDispatchers.marmotIo,
        marmotTransferDispatcher: CoroutineDispatcher = MarmotDispatchers.marmotTransfer,
    ) = WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext(),
        draftStore = DraftStore(NoOpDraftPersistence),
        accountIdHexResolver = { PREVIOUS_ID },
        accounts =
            listOf(
                StateRecords.accountSummary(label = PREVIOUS_REF, accountIdHex = PREVIOUS_ID),
                StateRecords.accountSummary(label = TARGET_REF, accountIdHex = TARGET_ID),
            ),
        activeAccountRef = activeAccountRef,
        initialMarmotRuntime = AppMarmotRuntime("test", native),
        marmotIoDispatcher = marmotIoDispatcher,
        marmotTransferDispatcher = marmotTransferDispatcher,
    )

    /** The bound account as the group's only local member. */
    private fun memberSnapshot() =
        GroupMemberSnapshot(
            listOf(AppGroupMemberRecordFfi(memberIdHex = TARGET_ID, account = TARGET_REF, local = true)),
        )

    /** A stable named group, not a direct chat, administered by the bound account. */
    private fun group() =
        StateRecords.groupRecord(
            groupIdHex = GROUP_ID,
            profilePresent = true,
            name = "Pinned group",
            admins = listOf(TARGET_ID),
            relays = listOf("wss://relay.example"),
            nostrGroupIdHex = "04".repeat(32),
        )
}
