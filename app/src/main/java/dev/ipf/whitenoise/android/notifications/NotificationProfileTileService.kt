package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.res.Resources
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.WindowManager
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppLanguageResources
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private const val TILE_REFRESH_MAX_MS = 60_000L

/**
 * Quick Settings tile for notification profiles (#3601). It shows whether a profile is on and opens a chooser
 * that turns one on until turned off, or turns profiles off. Users opt in by adding it from the tile editor.
 * Writes go through the shared store off the main thread.
 */
@Suppress("TooManyFunctions") // Tile lifecycle callbacks share one listener, chooser and refresh timer.
class NotificationProfileTileService : TileService() {
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = Runnable { updateTile() }
    private val writes: ExecutorService = Executors.newSingleThreadExecutor()
    private var listening: Job? = null
    private var chooser: Job? = null
    private val store get() = NotificationProfilePreferences.forContext(this)
    private val languageResources = AppLanguageResources()

    /** Labels the tile in the app's language on every supported Android version. */
    override fun getResources(): Resources = languageResources.of(baseContext)

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        listening =
            CoroutineScope(Dispatchers.Main.immediate).launch {
                store.state.collect { profiles ->
                    if (!isLocked && !notificationProfileTileAppLockRequired(this@NotificationProfileTileService)) {
                        prepareEmojiLabels(profiles.profiles.map { it.label })
                    }
                    updateTile()
                }
            }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        // Quick Settings closed: a chooser still waiting for the device's emoji would open over another screen.
        chooser?.cancel()
        chooser = null
        handler.removeCallbacks(refresh)
        super.onStopListening()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        write { store.setTileAdded(true) }
    }

    override fun onTileRemoved() {
        write { store.setTileAdded(false) }
        super.onTileRemoved()
    }

    override fun onDestroy() {
        listening?.cancel()
        listening = null
        chooser?.cancel()
        chooser = null
        handler.removeCallbacks(refresh)
        writes.shutdown()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        chooser?.cancel()
        if (currentModel() == NotificationProfileTileModel.Unavailable) return
        if (isLocked) unlockAndRun { openChooser(afterUnlock = true) } else openChooser(afterUnlock = false)
    }

    /**
     * The chooser's labels are fixed when it opens, so device emoji are read first: a cold process may still be
     * loading them (#4371). Only the latest tap opens anything, and sign-in and App Lock are checked again after the
     * wait. The device lock is checked again only for a tap made unlocked: System UI can run the unlock callback while
     * the keyguard is still going away. When App Lock protects profile names and controls, the tap hands off to the
     * normal app entry point.
     */
    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun openChooser(afterUnlock: Boolean) {
        chooser?.cancel()
        chooser =
            CoroutineScope(Dispatchers.Main.immediate).launch {
                val context = this@NotificationProfileTileService
                if (currentModel() == NotificationProfileTileModel.Unavailable) return@launch
                if (!notificationProfileTileAppLockRequired(context)) {
                    val profiles = store.state.value.profiles
                    context.prepareEmojiLabels(profiles.map { it.label })
                }
                val lockedSinceTap = isLocked && !afterUnlock
                if (lockedSinceTap || currentModel() == NotificationProfileTileModel.Unavailable) return@launch
                if (notificationProfileTileAppLockRequired(context)) {
                    val intent = NotificationProfileTileRoute.intent(context)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        startActivityAndCollapse(PendingIntent.getActivity(context, 0, intent, flags))
                    } else {
                        startActivityAndCollapse(intent)
                    }
                } else {
                    showChooser()
                }
            }
    }

    /** Every profile and Off as one list; choosing applies at once and closes it. */
    private fun showChooser() {
        val choices =
            notificationProfileTileChoices(
                store.state.value,
                getString(R.string.notification_profiles_value_off),
                System.currentTimeMillis(),
                ZoneId.systemDefault(),
            )
        val dialog =
            AlertDialog
                .Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.notification_profiles_title)
                .setSingleChoiceItems(
                    choices.labels.map { emojiPlainText(it) }.toTypedArray(),
                    choices.checked,
                ) { shown, which ->
                    shown.dismiss()
                    val profileId = choices.profileIds.getOrNull(which)
                    write {
                        if (notificationProfileTileAppLockRequired(this) || !notificationProfileTileSignedIn(this)) {
                            false
                        } else if (profileId != null) {
                            store.turnOn(profileId, null)
                        } else {
                            store.turnOff()
                        }
                    }
                }.setNegativeButton(R.string.cancel, null)
                .create()
        try {
            showDialog(dialog)
        } catch (ignored: WindowManager.BadTokenException) {
            // Quick Settings closed while the labels loaded, before its stop reached the tile. The tap is dropped.
        }
    }

    private fun write(change: () -> Boolean) {
        runCatching {
            writes.execute {
                runCatching(change)
            }
        }
    }

    private fun currentModel(): NotificationProfileTileModel =
        notificationProfileTileModel(
            state = store.state.value,
            signedIn = notificationProfileTileSignedIn(this),
            hideNames = isLocked || notificationProfileTileAppLockRequired(this),
            nowMs = System.currentTimeMillis(),
            zone = ZoneId.systemDefault(),
        )

    /** Paints the tile and schedules the next repaint at the next schedule or manual transition. */
    private fun updateTile() {
        handler.removeCallbacks(refresh)
        val tile = qsTile ?: return
        val model = currentModel()
        tile.label = getString(R.string.notification_profile_tile_label)
        tile.state =
            when (model) {
                NotificationProfileTileModel.Unavailable -> Tile.STATE_UNAVAILABLE
                NotificationProfileTileModel.Off -> Tile.STATE_INACTIVE
                is NotificationProfileTileModel.On -> Tile.STATE_ACTIVE
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle =
                when (model) {
                    NotificationProfileTileModel.Unavailable -> null
                    NotificationProfileTileModel.Off -> getString(R.string.notification_profiles_value_off)
                    is NotificationProfileTileModel.On ->
                        model.label?.let { emojiPlainText(it) } ?: getString(R.string.notification_profile_on)
                }
        }
        tile.updateTile()
        val now = System.currentTimeMillis()
        val next = nextNotificationProfileTransitionMs(store.state.value, now, ZoneId.systemDefault()) ?: return
        handler.postDelayed(refresh, (next - now).coerceIn(1L, TILE_REFRESH_MAX_MS))
    }
}
