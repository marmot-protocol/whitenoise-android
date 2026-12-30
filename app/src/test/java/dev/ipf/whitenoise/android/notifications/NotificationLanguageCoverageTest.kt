package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.res.Configuration
import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.audio.ConversationDictationForegroundService
import dev.ipf.whitenoise.android.audio.LEGACY_DICTATION_CHANNEL_ID
import dev.ipf.whitenoise.android.audio.VoiceNoteForegroundService
import dev.ipf.whitenoise.android.audio.tts.TtsPlaybackForegroundService
import dev.ipf.whitenoise.android.state.DOWNLOAD_CHANNEL_ID
import dev.ipf.whitenoise.android.state.LEGACY_DOWNLOAD_CHANNEL_ID
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.applyApplicationLanguageTag
import dev.ipf.whitenoise.android.state.ensureAttachmentDownloadChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

private const val RENAME_TIMEOUT_MS = 10_000L
private const val RENAME_POLL_MS = 5L
private const val GERMAN_MENTIONS_DEFAULT = "Erwähnungen · Standard für alle Chats"

/** Notifications and the category names Android stores for them follow the language used in the app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS", shadows = [DetachedChannelReads::class])
class NotificationLanguageCoverageTest {
    private val app get() = RuntimeEnvironment.getApplication() as WhiteNoiseApplication
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    /** The chosen language is process state, so each test puts the device's language back. */
    @After
    fun followTheDeviceLanguageAgain() {
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
    }

    /** Below Android 13 nothing but AppCompat's activities would otherwise know about the chosen language. */
    @Config(sdk = [30, 32])
    @Test
    fun notificationsUseTheAppLanguageBelowAndroid13() {
        assertEquals("Mentions", app.getString(R.string.notification_channel_mentions))

        applyApplicationLanguageTag("de")

        assertEquals("Erwähnungen", app.getString(R.string.notification_channel_mentions))
        val services =
            listOf(
                NotificationStreamForegroundService::class.java,
                TtsPlaybackForegroundService::class.java,
                NotificationProfileTileService::class.java,
            )
        services.forEach { type ->
            val service: Service = Robolectric.buildService(type).get()
            assertEquals(type.simpleName, "Erwähnungen", service.getString(R.string.notification_channel_mentions))
        }
        val card = BackgroundConnectionNotification.build(app)
        assertEquals("White Noise ist verbunden", card.extras.getString(Notification.EXTRA_TITLE))

        applyApplicationLanguageTag("")
        assertEquals("Mentions", app.getString(R.string.notification_channel_mentions))
    }

    /** Dates and untranslated text still fall back to the device's languages, each listed once. */
    @Config(sdk = [30])
    @Test
    fun deviceLanguagesStayAsFallbacksBelowAndroid13() {
        applyApplicationLanguageTag("de")
        assertEquals(
            "de,en-US",
            app.resources.configuration.locales
                .toLanguageTags(),
        )

        applyApplicationLanguageTag("en-US")
        assertEquals(
            "en-US",
            app.resources.configuration.locales
                .toLanguageTags(),
        )
    }

    /** From Android 13 the platform localizes the whole process, so the application's resources stay untouched. */
    @Test
    fun androidKeepsLocalizingTheProcessFromAndroid13() {
        applyApplicationLanguageTag("de")

        assertTrue(app.resources === app.baseContext.resources)
    }

    /** Choosing a language in Settings renames the categories although Android 11 and 12 report no change. */
    @Config(sdk = [30])
    @Test
    fun choosingALanguageBelowAndroid13RenamesTheCategories() {
        createEveryChannel()

        WhiteNoiseAppState(app).updateLanguageTag("de")

        awaitRename()
        assertGermanNames()
    }

    /** A language change reported by Android renames every category this app can have, in place. */
    @Test
    fun reportedLanguageChangeRenamesEveryCategory() {
        createEveryChannel()
        val ids = manager.notificationChannels.map { it.id }.toSet()

        reportGerman()

        awaitRename()
        assertGermanNames()
        assertEquals(ids, manager.notificationChannels.map { it.id }.toSet())
        assertEquals(
            "Globale Standardeinstellungen",
            manager.getNotificationChannelGroup(NotificationChannels.GLOBAL_DEFAULTS_GROUP_ID).name.toString(),
        )
    }

    /** Importance, sound, vibration and badge belong to the user once Android has the category. */
    @Test
    fun renamingKeepsTheUsersOwnCategorySettings() {
        val sound = Uri.parse("content://media/internal/audio/media/7")
        val pattern = longArrayOf(0, 40, 80)
        manager.createNotificationChannel(
            NotificationChannel(NotificationChannelSpec.MENTIONS.id, "Mentions", NotificationManager.IMPORTANCE_MIN)
                .apply {
                    setSound(sound, null)
                    enableVibration(true)
                    vibrationPattern = pattern
                    setShowBadge(false)
                },
        )

        reportGerman()

        awaitRename()
        val renamed = manager.getNotificationChannel(NotificationChannelSpec.MENTIONS.id)
        assertEquals(GERMAN_MENTIONS_DEFAULT, renamed.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_MIN, renamed.importance)
        assertEquals(sound, renamed.sound)
        assertEquals(pattern.toList(), renamed.vibrationPattern.toList())
        assertEquals(false, renamed.canShowBadge())
    }

    /** A category appears once its feature is used, never because the language changed. */
    @Test
    fun renamingCreatesNoCategory() {
        manager.notificationChannels.forEach { manager.deleteNotificationChannel(it.id) }

        RuntimeEnvironment.setQualifiers("de")
        renameNotificationChannels(app)

        assertEquals(emptyList<String>(), manager.notificationChannels.map { it.id })
    }

    /** Other configuration changes, such as rotation, do no work. */
    @Test
    fun unchangedLanguageStartsNoRenaming() {
        val language = NotificationLanguage(app, app.applicationScope)

        assertNull(language.refreshIfChanged())
        RuntimeEnvironment.setQualifiers("+land")
        assertNull(language.refreshIfChanged())
        RuntimeEnvironment.setQualifiers("de")
        assertNotNull(language.refreshIfChanged())
        assertNull(language.refreshIfChanged())
    }

    /** A chat's own category keeps its title, or takes the translated generic label while previews hide names. */
    @Test
    fun chatCategoriesOnlyChangeWhilePreviewsHideNames() {
        val id = "${NotificationChannelSpec.MENTIONS.id}:conv:${CONVERSATION_SHORTCUT_PREFIX}garden"
        manager.createNotificationChannel(
            NotificationChannel(id, "Garden · Mentions (custom)", NotificationManager.IMPORTANCE_DEFAULT),
        )
        RuntimeEnvironment.setQualifiers("de")

        renameNotificationChannels(app)
        assertEquals("Garden · Mentions (custom)", manager.getNotificationChannel(id).name.toString())

        runBlocking { NotificationPreviewPreferences.setMode(app, NotificationPreviewMode.NONE) { true } }
        renameNotificationChannels(app)
        assertEquals("Erwähnungen", manager.getNotificationChannel(id).name.toString())
    }

    /** A new file that creates a category must also have it renamed, or be named after a chat or person. */
    @Test
    fun everyFileThatCreatesACategoryIsAccountedFor() {
        val constructor = Regex("""(?<![\w.])NotificationChannel\(""")
        val creators = appMainKotlinFiles().filter { constructor.containsMatchIn(it.readText()) }.map { it.name }

        val renamedHere =
            setOf(
                "AttachmentUserInitiatedDownloadService.kt",
                "BackgroundConnectionNotification.kt",
                "ConversationDictationChannel.kt",
                "ConversationForegroundRecord.kt",
                "NotificationChannels.kt",
                "TtsPlaybackForegroundService.kt",
                "VoiceNoteForegroundService.kt",
            )
        val namedAfterAChatOrPerson =
            setOf(
                "ConversationChannelUpgrade.kt",
                "ConversationNotificationChannels.kt",
                "ProfileNotificationChannels.kt",
            )
        val deletedAtOnce = setOf("NotificationChannelCleanup.kt")
        assertEquals(renamedHere + namedAfterAChatOrPerson + deletedAtOnce, creators.toSet())
    }

    /** Creates each category that is not tied to a chat or person, named in the current language. */
    private fun createEveryChannel() {
        NotificationChannels.ensureChannels(app)
        ConversationDictationForegroundService.ensureChannel(app)
        ensureAttachmentDownloadChannel(app)
        listOf(
            BackgroundConnectionNotification.CHANNEL_ID to R.string.notification_channel_background_connection,
            TtsPlaybackForegroundService.CHANNEL_ID to R.string.notification_channel_read_aloud,
            VoiceNoteForegroundService.CHANNEL_ID to R.string.voice_row_recording,
            LEGACY_DICTATION_CHANNEL_ID to R.string.notification_channel_dictation,
            LEGACY_DOWNLOAD_CHANNEL_ID to R.string.media_downloading,
        ).forEach { (id, name) ->
            manager.createNotificationChannel(
                NotificationChannel(id, app.getString(name), NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    /** Gives the process a German configuration and reports it the way Android does. */
    private fun reportGerman() {
        RuntimeEnvironment.setQualifiers("de")
        app.onConfigurationChanged(Configuration(app.resources.configuration))
    }

    /** Waits for a finished renaming, which holds the lock from the first category to the last. */
    private fun awaitRename() =
        runBlocking {
            withTimeout(RENAME_TIMEOUT_MS) { while (!renamed()) delay(RENAME_POLL_MS) }
        }

    /** Reads one renamed category under the lock the renaming holds. */
    private fun renamed(): Boolean =
        synchronized(UserEventNotificationGroup.mutationLock) {
            manager.getNotificationChannel(NotificationChannelSpec.MENTIONS.id).name.toString() ==
                GERMAN_MENTIONS_DEFAULT
        }

    /** Checks each category against the German text, written out for the ones outside the shared table. */
    private fun assertGermanNames() {
        val names = manager.notificationChannels.associate { it.id to it.name.toString() }
        assertEquals(GERMAN_MENTIONS_DEFAULT, names[NotificationChannelSpec.MENTIONS.id])
        assertEquals("Hintergrundverbindung", names[BackgroundConnectionNotification.CHANNEL_ID])
        assertEquals("Diktat", names[ConversationDictationForegroundService.CHANNEL_ID])
        assertEquals("Diktat", names[LEGACY_DICTATION_CHANNEL_ID])
        assertEquals("Vorlesen", names[TtsPlaybackForegroundService.CHANNEL_ID])
        assertEquals(app.getString(R.string.voice_row_recording), names[VoiceNoteForegroundService.CHANNEL_ID])
        assertEquals("Wird heruntergeladen", names[DOWNLOAD_CHANNEL_ID])
        assertEquals("Wird heruntergeladen", names[LEGACY_DOWNLOAD_CHANNEL_ID])
    }
}
