package dev.ipf.whitenoise.android.ui.common

import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import androidx.annotation.PluralsRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.CountCopy
import dev.ipf.whitenoise.android.core.DateTimeDisplay
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import dev.ipf.whitenoise.android.core.GroupSystemCopy
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.RelativeTimeCopy
import java.time.Instant

/**
 * Every row of a transcript or chat list asks for the same localized copy. Building a bundle reads dozens of strings,
 * so each one is built once per resources and configuration and shared until either changes.
 */
private class ConfigurationCopy<T : Any>(
    private val build: (Resources, Configuration) -> T,
) {
    private class Entry<T>(
        val resources: Resources,
        val configuration: Configuration,
        val value: T,
    )

    @Volatile
    private var entry: Entry<T>? = null

    /** Returns the cached value while [resources] is the same object and [configuration] equals the cached copy. */
    fun get(
        resources: Resources,
        configuration: Configuration,
    ): T {
        entry?.let { if (it.resources === resources && it.configuration == configuration) return it.value }
        // A copy, so a configuration object updated in place later cannot make a stale bundle look current.
        return build(resources, configuration).also { entry = Entry(resources, Configuration(configuration), it) }
    }
}

/** Reading both locals keeps the caller subscribed to configuration changes, as a stringResource read would. */
@Composable
@ReadOnlyComposable
private fun <T : Any> currentCopy(copy: ConfigurationCopy<T>): T {
    val resources = LocalResources.current
    return copy.get(resources, LocalConfiguration.current)
}

/**
 * Formats a count with the plural resource [id]. Equal to any other for the same resources, resource and languages,
 * so a title copy rebuilt for a rotation or a font change stays an equal remember key and chat search does not rerun.
 */
private data class PluralCountCopy(
    private val resources: Resources,
    @param:PluralsRes private val id: Int,
    private val locales: LocaleList,
) : CountCopy {
    override fun format(count: Int): String = resources.getQuantityString(id, count, count)
}

private val groupTitleCopy =
    ConfigurationCopy { resources, configuration ->
        GroupTitleCopy(
            inviteFromFormat = resources.getString(R.string.group_title_invite_from),
            peopleCount = PluralCountCopy(resources, R.plurals.group_title_people_count, configuration.locales),
            unknownTitle = resources.getString(R.string.unknown),
            soleMemberTitle = resources.getString(R.string.just_you),
            unnamedGroupTitle = resources.getString(R.string.unnamed_group),
            unavailableConversationTitle = resources.getString(R.string.conversation_unavailable),
        )
    }

@Composable
internal fun rememberGroupTitleCopy(): GroupTitleCopy = currentCopy(groupTitleCopy)

private val messageTextCopy =
    ConfigurationCopy { resources, configuration ->
        MessageTextCopy(
            reactedFormat = resources.getString(R.string.message_reacted),
            reactionFallback = resources.getString(R.string.message_reaction_fallback),
            deleted = resources.getString(R.string.message_deleted_preview),
            invalidated = resources.getString(R.string.message_invalidated_preview),
            partialVisibility = resources.getString(R.string.message_partial_visibility_warning),
            nonCanonicalHistory = resources.getString(R.string.message_noncanonical_history_warning),
            deliveryNotConfirmed = resources.getString(R.string.delivery_not_confirmed),
            mediaAttachment = resources.getString(R.string.media_attachment),
            mediaPhoto = resources.getString(R.string.reply_media_photo),
            mediaVideo = resources.getString(R.string.reply_media_video),
            mediaVoice = resources.getString(R.string.reply_media_voice),
            mediaDocument = resources.getString(R.string.reply_media_document),
            mediaAlbum = resources.getString(R.string.media_album),
            mediaCountedFormat = resources.getString(R.string.media_counted_format),
            message = resources.getString(R.string.generic_message),
            poll = resources.getString(R.string.poll_preview),
            pollCopyHeadingFormat = resources.getString(R.string.poll_copy_heading),
            sticker = resources.getString(R.string.sticker),
            giphyMedia = resources.getString(R.string.giphy_media_preview),
            groupSystem = groupSystemCopy.get(resources, configuration),
        )
    }

/** Resolves localized message labels once for both conversation and chat-list projections. */
@Composable
internal fun rememberMessageTextCopy(): MessageTextCopy = currentCopy(messageTextCopy)

private val groupSystemCopy =
    ConfigurationCopy { resources, _ ->
        GroupSystemCopy(
            upgraded = resources.getString(R.string.group_upgrade_event),
            memberAddedFormat = resources.getString(R.string.group_system_member_added),
            memberAddedPassiveFormat = resources.getString(R.string.group_system_member_added_passive),
            memberRemovedFormat = resources.getString(R.string.group_system_member_removed),
            memberRemovedPassiveFormat = resources.getString(R.string.group_system_member_removed_passive),
            memberLeftFormat = resources.getString(R.string.group_system_member_left),
            adminAddedFormat = resources.getString(R.string.group_system_admin_added),
            adminAddedPassiveFormat = resources.getString(R.string.group_system_admin_added_passive),
            adminRemovedFormat = resources.getString(R.string.group_system_admin_removed),
            adminRemovedPassiveFormat = resources.getString(R.string.group_system_admin_removed_passive),
            renamedFormat = resources.getString(R.string.group_system_renamed),
            renamedPassiveFormat = resources.getString(R.string.group_system_renamed_passive),
            renamedDiffFormat = resources.getString(R.string.group_system_renamed_diff),
            renamedDiffPassiveFormat = resources.getString(R.string.group_system_renamed_diff_passive),
            namedFormat = resources.getString(R.string.group_system_named),
            namedPassiveFormat = resources.getString(R.string.group_system_named_passive),
            avatarChangedFormat = resources.getString(R.string.group_system_avatar_changed),
            avatarChangedPassive = resources.getString(R.string.group_system_avatar_changed_passive),
            youMemberAddedFormat = resources.getString(R.string.group_system_you_member_added),
            memberAddedYouFormat = resources.getString(R.string.group_system_member_added_you),
            memberAddedYouPassive = resources.getString(R.string.group_system_member_added_you_passive),
            youMemberRemovedFormat = resources.getString(R.string.group_system_you_member_removed),
            memberRemovedYouFormat = resources.getString(R.string.group_system_member_removed_you),
            memberRemovedYouPassive = resources.getString(R.string.group_system_member_removed_you_passive),
            youMemberLeft = resources.getString(R.string.group_system_you_member_left),
            youAdminAddedFormat = resources.getString(R.string.group_system_you_admin_added),
            adminAddedYouFormat = resources.getString(R.string.group_system_admin_added_you),
            adminAddedYouPassive = resources.getString(R.string.group_system_admin_added_you_passive),
            youAdminRemovedFormat = resources.getString(R.string.group_system_you_admin_removed),
            adminRemovedYouFormat = resources.getString(R.string.group_system_admin_removed_you),
            adminRemovedYouPassive = resources.getString(R.string.group_system_admin_removed_you_passive),
            youRenamedFormat = resources.getString(R.string.group_system_you_renamed),
            youRenamedDiffFormat = resources.getString(R.string.group_system_you_renamed_diff),
            youNamedFormat = resources.getString(R.string.group_system_you_named),
            youAvatarChanged = resources.getString(R.string.group_system_you_avatar_changed),
            disappearingSetFormat = resources.getString(R.string.group_system_disappearing_set),
            disappearingSetYouFormat = resources.getString(R.string.group_system_disappearing_set_you),
            disappearingSetPassiveFormat = resources.getString(R.string.group_system_disappearing_set_passive),
            disappearingOffFormat = resources.getString(R.string.group_system_disappearing_off),
            disappearingOffYou = resources.getString(R.string.group_system_disappearing_off_you),
            disappearingOffPassive = resources.getString(R.string.group_system_disappearing_off_passive),
            someone = resources.getString(R.string.group_system_someone),
            fallback = resources.getString(R.string.group_system_fallback),
        )
    }

@Composable
internal fun rememberGroupSystemCopy(): GroupSystemCopy = currentCopy(groupSystemCopy)

// Sub-day units resolve through getQuantityString so inflected locales render the correct grammatical form for the
// count. Past 24h, IdentityFormatter switches to localized day/date labels with no time.
private val relativeTimeCopy =
    ConfigurationCopy { resources, _ ->
        RelativeTimeCopy(
            future = resources.getString(R.string.relative_time_future),
            now = resources.getString(R.string.relative_time_now),
            yesterday = resources.getString(R.string.relative_time_yesterday),
            minutes = { count -> resources.getQuantityString(R.plurals.relative_time_minutes, count, count) },
            hours = { count -> resources.getQuantityString(R.plurals.relative_time_hours, count, count) },
        )
    }

@Composable
private fun rememberRelativeTimeCopy(): RelativeTimeCopy = currentCopy(relativeTimeCopy)

/**
 * The user's date/time display choices (#3602) resolved against Android's 12/24-hour switch and
 * phone region. Reading it subscribes the caller to changes; use it as a remember key.
 */
internal fun currentDateTimeDisplay(): DateTimeDisplay = DateTimeFormatState.display

private const val RELATIVE_TIME_CALENDAR_CUTOFF_SECONDS = 8L * 86_400L

/** Formats [epochSeconds] relative to now, subscribing to minute ticks only for recent timestamps. */
@Composable
internal fun rememberedRelativeTime(epochSeconds: ULong): String {
    val copy = rememberRelativeTimeCopy()
    val locale = LocalConfiguration.current.locales[0]
    val owner = LocalContext.current.lifecycleOwner()
    val clock = remember(owner) { sharedClockFor(owner) }
    val clockRevision = DateTimeFormatState.wallClockRevision
    val settledNow = remember(epochSeconds, clock, clockRevision) { clock.current() }
    val needsClockTick =
        epochSeconds != 0uL &&
            (
                epochSeconds > Long.MAX_VALUE.toULong() ||
                    settledNow.epochSecond - epochSeconds.toLong() < RELATIVE_TIME_CALENDAR_CUTOFF_SECONDS
            )
    val currentTime = if (needsClockTick) rememberRelativeTimeNow() else settledNow
    val display = currentDateTimeDisplay()
    return remember(epochSeconds, copy, locale, currentTime, display, clockRevision) {
        IdentityFormatter.relativeTime(
            epochSeconds = epochSeconds,
            copy = copy,
            locale = locale,
            now = currentTime,
            dateFormat = display.dateFormat,
        )
    }
}

/** Delay until the next minute boundary, when relative time labels must refresh. */
internal fun relativeTimeRefreshDelayMillis(now: Instant): Long {
    val intoMinute = now.toEpochMilli() % 60_000L
    return (60_000L - intoMinute).coerceAtLeast(1L)
}

/** Remembered bubble time label for an epoch-second stamp in the current locale and zone. */
@Composable
internal fun rememberedMessageBubbleTime(epochSeconds: ULong): String {
    val copy = rememberRelativeTimeCopy()
    val locale = LocalConfiguration.current.locales[0]
    val zone = rememberDisplayZone()
    val owner = LocalContext.current.lifecycleOwner()
    val clock = remember(owner) { sharedClockFor(owner) }
    var settledNow by remember(epochSeconds, clock) { mutableStateOf(clock.current()) }
    var needsMinuteTick by
        remember(epochSeconds, clock) {
            mutableStateOf(
                epochSeconds <= Long.MAX_VALUE.toULong() &&
                    settledNow.epochSecond - epochSeconds.toLong() < BUBBLE_RELATIVE_WINDOW_SECONDS,
            )
        }
    val currentTime = if (needsMinuteTick) rememberRelativeTimeNow() else settledNow
    if (needsMinuteTick &&
        epochSeconds <= Long.MAX_VALUE.toULong() &&
        currentTime.epochSecond - epochSeconds.toLong() >= BUBBLE_RELATIVE_WINDOW_SECONDS
    ) {
        SideEffect {
            settledNow = currentTime
            needsMinuteTick = false
        }
    }
    // The clock honors the app's time format, which defaults to Android's 12/24-hour setting.
    val display = currentDateTimeDisplay()
    return remember(epochSeconds, copy, locale, zone, currentTime, display) {
        IdentityFormatter.messageBubbleTime(
            epochSeconds = epochSeconds,
            copy = copy,
            locale = locale,
            now = currentTime,
            zone = zone,
            force24Hour = display.use24Hour,
        )
    }
}

private const val BUBBLE_RELATIVE_WINDOW_SECONDS = 3_600L

/**
 * Clock time only (locale-aware short form, e.g. "3:28 PM" / "15:28"). The transcript groups messages under day
 * separators, so a bubble footer shows only the time while the full date stays in message details.
 */
@Composable
internal fun rememberedClockTime(epochSeconds: ULong): String {
    val locale = LocalConfiguration.current.locales[0]
    // The app's time format (default: Android's 12/24-hour setting) wins over the
    // locale default; it keys the remember so a changed choice reformats rows.
    val display = currentDateTimeDisplay()
    val zone = rememberDisplayZone()
    return remember(epochSeconds, locale, zone, display) {
        IdentityFormatter.clockTime(epochSeconds, locale, zone, force24Hour = display.use24Hour)
    }
}
