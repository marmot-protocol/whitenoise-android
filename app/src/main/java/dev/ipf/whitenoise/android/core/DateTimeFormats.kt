package dev.ipf.whitenoise.android.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.LocaleManagerCompat
import java.lang.ref.WeakReference
import java.time.LocalDate
import java.time.ZoneId
import java.util.IllformedLocaleException
import java.util.Locale
import kotlin.math.abs

/**
 * The user's clock choice, independent of the app language (#3602).
 * [Automatic] follows Android's 12/24-hour switch when it is set, otherwise the regional default.
 */
enum class TimeFormatPreference(
    val preferenceValue: String,
) {
    Automatic("automatic"),
    TwelveHour("12_hour"),
    TwentyFourHour("24_hour"),
    ;

    /** The clock system to render, or null for the formatting locale's default. */
    fun use24Hour(system24Hour: Boolean?): Boolean? =
        when (this) {
            Automatic -> system24Hour
            TwelveHour -> false
            TwentyFourHour -> true
        }

    companion object {
        fun fromPreference(value: String?) = entries.find { it.preferenceValue == value } ?: Automatic
    }
}

/**
 * The user's numeric date order, independent of the app language (#3602).
 * [Automatic] keeps the regional date formats. An explicit choice renders every absolute
 * day as digits in that order; weekday and month headings stay localized.
 */
enum class DateFormatPreference(
    val preferenceValue: String,
    internal val pattern: String?,
    internal val withoutYearPattern: String?,
) {
    Automatic("automatic", null, null),
    YearMonthDay("yyyy_mm_dd", "yyyy-MM-dd", "MM-dd"),
    DayMonthYearSlash("dd_mm_yyyy_slash", "dd/MM/yyyy", "dd/MM"),
    DayMonthYearDot("dd_mm_yyyy_dot", "dd.MM.yyyy", "dd.MM."),
    MonthDayYear("mm_dd_yyyy", "MM/dd/yyyy", "MM/dd"),
    ;

    companion object {
        fun fromPreference(value: String?) = entries.find { it.preferenceValue == value } ?: Automatic
    }
}

/**
 * Resolved display choices handed to [IdentityFormatter]; a null [use24Hour] keeps the locale default.
 * [region] is the phone region [IdentityFormatter] formats in; it is carried here so labels
 * remembered against this value refresh when the phone region changes.
 */
@Immutable
data class DateTimeDisplay(
    val use24Hour: Boolean? = null,
    val dateFormat: DateFormatPreference = DateFormatPreference.Automatic,
    val region: String? = null,
) {
    companion object {
        val LocaleDefault = DateTimeDisplay()
    }
}

/**
 * The single owner of date/time display inputs. The app state loads and persists the two
 * preferences; [refreshSystem] reads Android's 12/24-hour switch and the phone region. Snapshot
 * state, so composition reading [display] recomposes on a change; plain text builders read it too.
 */
object DateTimeFormatState {
    var timeFormat by mutableStateOf(TimeFormatPreference.Automatic)
    var dateFormat by mutableStateOf(DateFormatPreference.Automatic)

    /** Android's explicit 12/24-hour switch; null when unset, so the regional default applies. */
    var system24Hour by mutableStateOf<Boolean?>(null)

    /** The phone's region (e.g. "GB"), applied to an app language that names none. */
    var deviceRegion by mutableStateOf<String?>(null)

    private const val WALL_CLOCK_JUMP_THRESHOLD_MS = 60_000L

    /** Incremented when a wall-clock jump is observed so settled calendar timestamps re-check their cutoff. */
    var wallClockRevision by mutableIntStateOf(0)
        private set

    private var lastBootWallMillis: Long? = null
    private var lastLocalDate: LocalDate? = null
    private var lastZoneId: ZoneId? = null
    private var observedAppContext: WeakReference<Context>? = null

    val display: DateTimeDisplay
        get() = DateTimeDisplay(timeFormat.use24Hour(system24Hour), dateFormat, deviceRegion)

    /** Bumps [wallClockRevision] when a wall-clock, date, or timezone change is detected. */
    internal fun notifyWallClockJump() {
        wallClockRevision += 1
    }

    /** Registers a process-scoped receiver so foreground clock, date, and timezone changes refresh calendar labels. */
    fun observeWallClock(context: Context) {
        val appContext = context.applicationContext ?: context
        if (observedAppContext?.get() === appContext) return
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
            }
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context?,
                    intent: Intent?,
                ) {
                    notifyWallClockJump()
                }
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(receiver, filter)
        }
        observedAppContext = WeakReference(appContext)
    }

    /** Reads the platform inputs; call at start-up, on configuration changes and on resume. */
    fun refreshSystem(context: Context) {
        val bootWallMillis = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val clockJumped =
            lastBootWallMillis != null && abs(bootWallMillis - lastBootWallMillis!!) >= WALL_CLOCK_JUMP_THRESHOLD_MS
        val dateOrZoneChanged =
            (lastLocalDate != null && lastLocalDate != today) || (lastZoneId != null && lastZoneId != zone)
        lastBootWallMillis = bootWallMillis
        lastLocalDate = today
        lastZoneId = zone
        if (clockJumped || dateOrZoneChanged) {
            wallClockRevision += 1
        }
        deviceRegion = LocaleManagerCompat.getSystemLocales(context)[0]?.country?.takeIf { it.isNotEmpty() }
        system24Hour =
            when (Settings.System.getString(context.contentResolver, Settings.System.TIME_12_24)) {
                "24" -> true
                "12" -> false
                else -> null
            }
    }

    /**
     * The locale dates and times are formatted in: the app language with the phone region when
     * the language has none, so English on a British phone reads `06/11/2026, 15:04` (#3602).
     */
    fun formattingLocale(locale: Locale): Locale = regionalLocale(locale, deviceRegion)

    internal fun regionalLocale(
        locale: Locale,
        region: String?,
    ): Locale {
        if (region.isNullOrEmpty() || locale.country.isNotEmpty() || locale.language.isEmpty()) return locale
        return try {
            Locale
                .Builder()
                .setLocale(locale)
                .setRegion(region)
                .build()
        } catch (_: IllformedLocaleException) {
            locale
        }
    }
}
