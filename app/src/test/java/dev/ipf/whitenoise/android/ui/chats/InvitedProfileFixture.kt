package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.scopedProfileFetcher
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.warmNpubsBlocking
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowsNow
import dev.ipf.whitenoise.android.ui.common.LocalPeoplePictures
import dev.ipf.whitenoise.android.ui.common.LocalPicturePermission
import dev.ipf.whitenoise.android.ui.common.rememberFollowsNow
import dev.ipf.whitenoise.android.ui.common.rememberPeoplePictures
import dev.ipf.whitenoise.android.ui.navigation.ProfileGroupForegroundCoordinator
import dev.ipf.whitenoise.android.ui.navigation.ProfileGroupForegroundState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.chatRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * One account with an invitation from a person whose published profile has a picture and a banner. Every image request
 * the app makes lands in [requests], so a test can tell a withheld picture from a loaded one.
 */
internal class InvitedProfileFixture(
    /** Whether the inviter's key is already encoded, so a tap opens the profile at once instead of after a lookup. */
    npubKnown: Boolean = true,
    private val directMessage: Boolean = true,
    /** What MDK returns when the user joins, instead of [accepted]. */
    private val joined: (suspend () -> AppGroupRecordFfi)? = null,
    /** The image each address serves, for a test that looks at the loaded picture or banner. */
    private val image: (String) -> ByteArray = { IMAGE },
    /** MDK, for a screen that reads more than the conversation holds. */
    private val native: PictureRequestRuntime? = null,
    /** Whether the account also knows the published profile of [OTHER_MEMBER], who is in the same group. */
    private val otherMemberKnown: Boolean = false,
    /** Whether [OTHER_ACCOUNT] is signed in on this device as well. */
    private val otherAccount: Boolean = false,
    /** Whether the inviter has a published name in addition to the picture and banner. */
    private val inviterNamed: Boolean = true,
) {
    val requests = CopyOnWriteArrayList<String>()

    /** Everyone whose profile the app looked up, in MDK's store or on the relays. */
    val profileLookups = CopyOnWriteArrayList<String>()

    /** What can still request a picture in the background. */
    val workers: PictureWorkers = native?.workers ?: PictureWorkers()
    val foreground = ProfileGroupForegroundState()
    val state: WhiteNoiseAppState = appState()

    init {
        AvatarImageLoader.clear()
        AvatarImageLoader.attachScopedFetcher(::download)
        val known = if (otherMemberKnown) listOf(INVITER, OTHER_MEMBER) else listOf(INVITER)
        runBlocking {
            if (npubKnown) state.warmNpubsBlocking(known)
            state.warmProfilePresentationsBlocking(known)
        }
        AvatarImageLoader.clear()
        requests.clear()
        profileLookups.clear()
    }

    /**
     * Records and answers a download that the app would really make. The app refuses to contact the host of a person's
     * picture for a request that does not name the account that looks at it and the person it belongs to.
     */
    private suspend fun download(
        viewer: String?,
        owner: String?,
        url: String,
        limit: ULong,
        publicUrl: Boolean,
    ): ByteArray? {
        val answer = { address: String -> image(address.also(requests::add)) }
        val people = scopedProfileFetcher { _, _, address, _ -> answer(address) }
        return if (publicUrl) answer(url) else people(viewer, owner, url, limit, false)
    }

    /** Restores the process-wide image loader. */
    fun close() {
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }

    /** Applies [change] to the user's own photo of the inviter. */
    fun savePrivatePhoto(change: ContactPictureChange) {
        state.contactPictureStore.save(ACCOUNT_REF, INVITER, "", "", change) { true }
    }

    /** The invitation as MDK stores it before an answer. */
    fun invitation(): AppGroupRecordFfi =
        ShotsFixtures
            .group(
                groupIdHex = GROUP,
                name = if (directMessage) "" else "Book club",
                admins = if (directMessage) emptyList() else listOf(INVITER),
                nostrGroupIdHex = "22".repeat(32),
            ).copy(
                pendingConfirmation = true,
                welcomerAccountIdHex = INVITER,
                viaWelcomeMessageIdHex = "welcome-1",
                selfMembership = SelfMembershipFfi.MEMBER,
            )

    /** The same group after MDK accepted the invitation. */
    fun accepted(): AppGroupRecordFfi = invitation().copy(pendingConfirmation = false)

    /** The same group after MDK declined the invitation. */
    fun declined(): AppGroupRecordFfi = accepted().copy(archived = true, selfMembership = SelfMembershipFfi.LEFT)

    /** The same group after the user joined it and left it later. */
    fun left(): AppGroupRecordFfi = accepted().copy(selfMembership = SelfMembershipFfi.LEFT)

    /** The same group after the user left it, while their request has not reached the relays. */
    fun leaving(): AppGroupRecordFfi = accepted().copy(leaveRequestPending = true, leaveRequestedAtMs = 1uL)

    /** The same request once MDK holds it back, because the user is the group's last admin. */
    fun leaveHeldBack(): AppGroupRecordFfi = left().copy(leaveRequestPending = true, leaveBlocked = true)

    /** The same group after another member removed the user. */
    fun removed(): AppGroupRecordFfi = accepted().copy(selfMembership = SelfMembershipFfi.REMOVED)

    /** A second invitation, which arrives after the user declined the first one or left the group. */
    fun reinvited(): AppGroupRecordFfi = invitation().copy(viaWelcomeMessageIdHex = "welcome-2")

    /** The open conversation of [group], whose member list in MDK follows a join. */
    fun conversation(group: AppGroupRecordFfi = invitation()): ConversationController {
        val stored = AtomicReference(group)
        return ConversationController(
            appState = state,
            initialGroup = group,
            initialMemberSnapshot = members(),
            initialIsDm = directMessage,
            accountRefOverride = ACCOUNT_REF,
            startOnConstruction = false,
            groupRosterReader = { _, _ -> roster(stored.get()) },
            inviteAcceptor = { _, _ -> (joined?.invoke() ?: accepted()).also(stored::set) },
        )
    }

    /** [group] as MDK's own chat-list row reports it. */
    fun chatListRow(group: AppGroupRecordFfi): ChatListRowFfi =
        chatRow(group.groupIdHex).copy(
            title = group.name,
            groupName = group.name,
            conversationKind = if (directMessage) ChatConversationKindFfi.DIRECT else ChatConversationKindFfi.GROUP,
            archived = group.archived,
            avatarUrl = group.avatarUrl,
            pendingConfirmation = group.pendingConfirmation,
            selfMembership = group.selfMembership,
            leaveRequestPending = group.leaveRequestPending,
            leaveRequestedAtMs = group.leaveRequestedAtMs,
            leaveBlocked = group.leaveBlocked,
        )

    /** The chat-list row of [group]. */
    fun row(group: AppGroupRecordFfi = invitation()): ChatListItem =
        ChatListItem(
            group = group,
            latest = null,
            otherMemberAccount = INVITER.takeIf { directMessage },
            memberCount = members().members.size,
            memberSnapshot = members(),
        )

    /**
     * The profile layer the shell draws over [content] in [look], for the open [conversation] or for the chat list,
     * with the picture permission every screen of the app starts from.
     */
    @Composable
    @Suppress("FunctionNaming")
    fun Shell(
        conversation: ConversationController?,
        look: ShotsLook = ShotsLook(),
        content: @Composable () -> Unit,
    ) {
        ShotsTheme(darkTheme = look.darkTheme, amoled = look.amoled, fontScale = look.fontScale, rtl = look.rtl) {
            val follows = rememberFollowsNow(LocalFollowedPeople.current)
            val pictures = rememberPeoplePictures(state, follows)
            CompositionLocalProvider(
                LocalFollowsNow provides follows,
                LocalPeoplePictures provides pictures,
                LocalPicturePermission provides pictures,
            ) {
                ProfileGroupForegroundCoordinator(
                    appState = state,
                    conversationController = conversation,
                    profileGroupForegroundState = foreground,
                    secureWindowEnabled = null,
                    profileSecurePolicy = SecureFlagPolicy.Inherit,
                    onOpenConversation = { _, _, _ -> },
                    onDismissProfile = state::clearPresentedProfile,
                    onClosePicker = {},
                    content = content,
                )
            }
        }
    }

    /** MDK's own member list of [group]. */
    private fun roster(group: AppGroupRecordFfi): GroupRosterFfi =
        ShotsDetailsFixture.roster(group, members().members).let { roster ->
            roster.copy(members = roster.members.map { it.copy(isSelf = it.memberIdHex == ACCOUNT) })
        }

    /** This account and the inviter, and two more people in a group, so it stays a group when the user leaves. */
    private fun members(): GroupMemberSnapshot =
        GroupMemberSnapshot(
            listOfNotNull(
                AppGroupMemberRecordFfi(memberIdHex = ACCOUNT, account = ACCOUNT_REF, local = true),
                AppGroupMemberRecordFfi(memberIdHex = INVITER, account = null, local = false),
                AppGroupMemberRecordFfi(memberIdHex = OTHER_MEMBER, account = null, local = false)
                    .takeUnless { directMessage },
                AppGroupMemberRecordFfi(memberIdHex = FOURTH_MEMBER, account = null, local = false)
                    .takeUnless { directMessage },
            ),
        )

    /** The published profile of [person], for the people this account knows. */
    private fun profileOf(person: String): UserProfileMetadataFfi? =
        when (person.lowercase()) {
            INVITER -> if (inviterNamed) PROFILE else PROFILE.copy(name = null, displayName = null)
            OTHER_MEMBER -> OTHER_PROFILE.takeIf { otherMemberKnown }
            else -> null
        }

    /** One signed-in account that knows the inviter's published profile and blocks nobody. */
    private fun appState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(ShotsFixtures.NoDrafts),
            accountIdHexResolver = { reference -> PEOPLE[reference] ?: reference.takeIf { it in PEOPLE.values } },
            accounts =
                listOfNotNull(
                    ShotsFixtures.account(ACCOUNT_REF, ACCOUNT),
                    ShotsFixtures.account(OTHER_ACCOUNT_REF, OTHER_ACCOUNT).takeIf { otherAccount },
                ),
            activeAccountRef = ACCOUNT_REF,
            profileReader = { person -> profileOf(person).also { profileLookups += person } },
            npubPresentationReader = { person -> PEOPLE.entries.firstOrNull { it.value == person }?.key },
            profileDisplayNameReader = { person -> profileOf(person)?.displayName },
            profileRefreshRequest = { person -> profileLookups += person },
            initialMarmotRuntime = native?.runtime,
            marmotIoDispatcher = Dispatchers.IO,
            marmotTransferDispatcher = Dispatchers.IO,
        ).also { state ->
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT_REF)
        }

    companion object {
        const val ACCOUNT_REF = "account-a"
        const val OTHER_ACCOUNT_REF = "account-b"
        val ACCOUNT = "aa".repeat(32)
        val OTHER_ACCOUNT = "ab".repeat(32)
        val INVITER = "bb".repeat(32)
        val OTHER_MEMBER = "cc".repeat(32)
        val FOURTH_MEMBER = "dd".repeat(32)
        val GROUP = "44".repeat(32)
        val INVITER_NPUB = "npub1" + "a".repeat(58)
        val OTHER_NPUB = "npub1" + "c".repeat(58)
        const val PICTURE_URL = "https://profiles.example/inviter-alice.png"
        const val BANNER_URL = "https://profiles.example/inviter-alice-banner.png"
        const val GROUP_PICTURE_URL = "https://pictures.example/book-club.png"
        const val OTHER_PICTURE_URL = "https://elsewhere.example/hana.png"
        private val PEOPLE =
            mapOf(
                ACCOUNT_REF to ACCOUNT,
                INVITER_NPUB to INVITER,
                OTHER_NPUB to OTHER_MEMBER,
                "npub1" + "d".repeat(58) to FOURTH_MEMBER,
            )
        private val PROFILE =
            UserProfileMetadataFfi(
                name = "alice",
                displayName = "Alice",
                about = null,
                picture = PICTURE_URL,
                banner = BANNER_URL,
                nip05 = null,
                lud16 = null,
            )
        private val OTHER_PROFILE =
            PROFILE.copy(name = "hana", displayName = "Hana", picture = OTHER_PICTURE_URL, banner = null)
        private val IMAGE: ByteArray =
            ByteArrayOutputStream()
                .also { out ->
                    Bitmap
                        .createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                        .apply { eraseColor(Color.BLUE) }
                        .compress(Bitmap.CompressFormat.PNG, 100, out)
                }.toByteArray()
    }
}
