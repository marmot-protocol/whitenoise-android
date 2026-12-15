package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.ui.RecentEmojiPreferences
import kotlinx.coroutines.CompletableDeferred
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.DayOfWeek
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Authenticates routing fields while SystemUI is allowed to add an unsent reply extra. */
internal class NotificationBoundTap(
    private val preferences: SharedPreferences,
) {
    /** Persist the routing secret before issuing a signature; callers fall back to an immutable tap on failure. */
    fun sign(
        notificationKey: String,
        tapToken: String,
        target: NotificationTarget,
    ): String = signFields(tapFields(notificationKey, tapToken, target))

    /** Validate the complete destination against the current card token using a constant-time signature comparison. */
    fun matches(
        notificationKey: String,
        tapToken: String,
        target: NotificationTarget,
        candidateSignature: String?,
    ): Boolean = matchesFields(tapFields(notificationKey, tapToken, target), candidateSignature)

    /** Authenticate the full action target tuple against a live revocable token. */
    fun signAction(
        kind: NotificationActionKind,
        actionTarget: NotificationActionTarget,
        tapToken: String,
        acceptsInlineReactionChoices: Boolean,
        directReaction: String?,
    ): String =
        signFields(
            actionFields(kind, actionTarget, tapToken, acceptsInlineReactionChoices, directReaction),
        )

    /** Validate the full action target tuple against the current action token in constant time. */
    @Suppress("LongParameterList") // Matches the complete signed action tuple without wrapper allocation.
    fun matchesAction(
        kind: NotificationActionKind,
        actionTarget: NotificationActionTarget,
        tapToken: String,
        acceptsInlineReactionChoices: Boolean,
        directReaction: String?,
        candidateSignature: String?,
    ): Boolean =
        matchesFields(
            actionFields(kind, actionTarget, tapToken, acceptsInlineReactionChoices, directReaction),
            candidateSignature,
        )

    private fun signFields(fields: List<String>): String =
        synchronized(secretLock) {
            val secret =
                readSecret() ?: ByteArray(SECRET_BYTES).also {
                    SecureRandom().nextBytes(it)
                    if (!preferences.edit().putString(SECRET_KEY, encode(it)).commit()) {
                        preferences.edit().remove(SECRET_KEY).apply()
                        error("Could not persist notification routing secret")
                    }
                }
            signature(secret, fields)
        }

    private fun matchesFields(
        fields: List<String>,
        candidateSignature: String?,
    ): Boolean {
        val secret = readSecret()
        val candidate = candidateSignature?.takeIf { it.length == SIGNATURE_CHARS }
        return secret != null &&
            candidate != null &&
            MessageDigest.isEqual(
                signature(secret, fields).toByteArray(Charsets.UTF_8),
                candidate.toByteArray(Charsets.UTF_8),
            )
    }

    /** Malformed or missing secrets cannot authenticate a tap and are never replaced during validation. */
    private fun readSecret(): ByteArray? =
        preferences.getString(SECRET_KEY, null)?.let {
            val decoded = runCatching { Base64.getUrlDecoder().decode(it) }.getOrNull()
            decoded?.takeIf { bytes -> bytes.size == SECRET_BYTES }
        }

    private fun tapFields(
        notificationKey: String,
        tapToken: String,
        target: NotificationTarget,
    ): List<String> =
        listOf(
            notificationKey,
            tapToken,
            target.accountRef,
            target.groupIdHex,
            target.messageIdHex.orEmpty(),
            target.kind.name,
        )

    /** Domain-separated action tuple so tap and action signatures can never collide. */
    private fun actionFields(
        kind: NotificationActionKind,
        actionTarget: NotificationActionTarget,
        tapToken: String,
        acceptsInlineReactionChoices: Boolean,
        directReaction: String?,
    ): List<String> =
        listOf(
            ACTION_SIGNATURE_DOMAIN,
            kind.name,
            actionTarget.notificationTag,
            actionTarget.notificationId.toString(),
            tapToken,
            actionTarget.target.accountRef,
            actionTarget.target.groupIdHex,
            actionTarget.target.messageIdHex.orEmpty(),
            actionTarget.target.kind.name,
            acceptsInlineReactionChoices.toString(),
            directReaction.orEmpty(),
        )

    /** Length prefixes prevent ambiguous field boundaries; reply plaintext is deliberately excluded. */
    private fun signature(
        secret: ByteArray,
        fields: List<String>,
    ): String {
        val input = fields.joinToString(separator = "") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return encode(mac.doFinal(input))
    }

    private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private companion object {
        const val SECRET_KEY = "bound_route_secret_v1"
        const val ACTION_SIGNATURE_DOMAIN = "action_v1"
        const val SECRET_BYTES = 32
        const val SIGNATURE_CHARS = 43
        val secretLock = Any()
    }
}

/**
 * Owns the short priority window for one inactive-account notification route.
 *
 * Account-wide chat-list hydration and best-effort account work await this
 * gate, leaving the target conversation's local timeline as the only broad
 * native read on the first-readable-frame path. Every terminal route releases
 * the gate; [release] is deliberately idempotent for supersession and Back.
 */
internal class NotificationRouteFirstFrameGate(
    val requestId: Long,
    val accountRef: String,
) {
    private val released = CompletableDeferred<Unit>()

    val isReleased: Boolean
        get() = released.isCompleted

    suspend fun awaitRelease() = released.await()

    fun release() {
        released.complete(Unit)
    }
}

internal fun shouldDeferNotificationChatListBind(
    gate: NotificationRouteFirstFrameGate?,
    activeAccountRef: String?,
): Boolean = gate?.isReleased == false && gate.accountRef == activeAccountRef

/** Most profiles one device keeps; the list screen hides its add action at this count. */
internal const val MAX_NOTIFICATION_PROFILES = 10

/** Longest profile name, counted in Unicode code points so emoji are not split. */
internal const val MAX_NOTIFICATION_PROFILE_NAME_CODE_POINTS = 40

/** Minutes in one local day; schedule times are minute-of-day values below it. */
internal const val MINUTES_PER_DAY = 24 * 60

/** One chat a profile still lets through, scoped to the local account that belongs to it. */
internal data class NotificationProfileChat(
    val accountRef: String,
    /** Lower-case group id. */
    val groupIdHex: String,
)

/**
 * A repeating local-time window. [days] are the days on which the window starts; an [endMinuteOfDay] at or
 * before [startMinuteOfDay] ends on the following day.
 */
internal data class NotificationProfileSchedule(
    val enabled: Boolean,
    val startMinuteOfDay: Int,
    val endMinuteOfDay: Int,
    val days: Set<DayOfWeek>,
) {
    /** True when the window crosses midnight and ends on the day after it starts. */
    val endsNextDay: Boolean get() = endMinuteOfDay <= startMinuteOfDay

    /** A schedule the evaluator can run: distinct in-range times and at least one day. */
    val isValid: Boolean
        get() =
            startMinuteOfDay in 0 until MINUTES_PER_DAY &&
                endMinuteOfDay in 0 until MINUTES_PER_DAY &&
                startMinuteOfDay != endMinuteOfDay &&
                days.isNotEmpty()

    companion object {
        /** 22:00 to 07:00 every day: the window offered when a user first turns a schedule on. */
        val Default =
            NotificationProfileSchedule(
                enabled = true,
                startMinuteOfDay = 22 * 60,
                endMinuteOfDay = 7 * 60,
                days = DayOfWeek.entries.toSet(),
            )
    }
}

/** One person a profile always lets through, in any chat, scoped to the local account that knows them. */
internal data class NotificationProfilePerson(
    val accountRef: String,
    /** Lower-case account id of the sender. */
    val accountIdHex: String,
)

/**
 * A device-wide notification profile. While it is active only its exceptions may notify: [allowedChats],
 * [allowedPeople], mentions, direct messages, invites and group changes, and a repeated message from someone
 * just held back, each when switched on. Everything else is not posted.
 */
internal data class NotificationProfile(
    val id: String,
    val name: String,
    val allowedChats: Set<NotificationProfileChat>,
    val allowMentions: Boolean,
    val schedule: NotificationProfileSchedule?,
    val createdAtMs: Long,
    val allowedPeople: Set<NotificationProfilePerson> = emptySet(),
    val allowAllDirectMessages: Boolean = false,
    val allowRepeatedMessages: Boolean = false,
    val allowGroupChanges: Boolean = false,
    /** One optional emoji shown before the name. */
    val emoji: String? = null,
) {
    /** The name with its emoji, as the banner, quick sheet and Notifications row show it. */
    val label: String get() = emoji?.let { "$it $name" } ?: name
}

/** The trimmed emoji, or null when blank or implausibly long for one emoji. */
internal fun normalizedNotificationProfileEmoji(emoji: String?): String? =
    emoji?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_NOTIFICATION_PROFILE_EMOJI_CHARS }

/** Generous room for one emoji with skin tone, gender and joiner sequences. */
private const val MAX_NOTIFICATION_PROFILE_EMOJI_CHARS = 32

/** One occurrence of a schedule as the half-open interval [[startMs], [endMs]). */
internal data class NotificationProfileWindow(
    val startMs: Long,
    val endMs: Long,
)

/** The user's latest manual choice, which outranks schedules until it expires. */
internal sealed interface NotificationProfileManual {
    /** The user turned [profileId] on; a null [untilMs] keeps it on until it is turned off. */
    data class On(
        val profileId: String,
        val untilMs: Long?,
    ) : NotificationProfileManual

    /** Windows open when the user turned profiles off at [startedAtMs] stay quiet until they end. */
    data class Paused(
        val untilMs: Long,
        val startedAtMs: Long? = null,
    ) : NotificationProfileManual
}

/**
 * Everything the store persists: profiles in display order and the latest manual choice. [showInChatList] is
 * the user's opt-in for the chat-list profile button; [tileAdded] remembers that the Quick Settings tile is in
 * the user's panel; [presetsSeeded] marks that the starter profiles were added, so deleting them never brings
 * them back.
 */
internal data class NotificationProfilesState(
    val profiles: List<NotificationProfile> = emptyList(),
    val manual: NotificationProfileManual? = null,
    val showInChatList: Boolean = false,
    val tileAdded: Boolean = false,
    val presetsSeeded: Boolean = false,
)

/** Why a profile is active now. */
internal enum class NotificationProfileSource { MANUAL, SCHEDULE }

/** The profile in force at one instant, and when that ends if known. */
internal data class ActiveNotificationProfile(
    val profile: NotificationProfile,
    val source: NotificationProfileSource,
    val endsAtMs: Long?,
)

/** Trims [name] and caps it at [MAX_NOTIFICATION_PROFILE_NAME_CODE_POINTS] code points. */
internal fun normalizedNotificationProfileName(name: String): String =
    ProfileSanitizer.safeTake(name.trim(), MAX_NOTIFICATION_PROFILE_NAME_CODE_POINTS).trimEnd()

// A card offers up to six quick reactions, as text choices on Reply or, with a custom emoji, as picture chips.
// Android shows the chips that fit one row, so fewer than six may be visible.
internal const val MAX_NOTIFICATION_QUICK_REACTIONS = 6

internal fun notificationQuickReactionChoices(context: Context): List<String> =
    notificationQuickReactionChoices(RecentEmojiPreferences.loadQuickReactions(context))

internal fun notificationQuickReactionChoices(stored: List<String>): List<String> =
    stored
        .mapNotNull(::normalizeNotificationReaction)
        .distinct()
        .take(MAX_NOTIFICATION_QUICK_REACTIONS)
