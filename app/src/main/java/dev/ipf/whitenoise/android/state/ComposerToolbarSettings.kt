package dev.ipf.whitenoise.android.state

import org.json.JSONArray
import org.json.JSONObject

private const val MAX_STORED_COMPOSER_SHORTCUTS = 128

// Version 3 marks records whose unpinned voice launcher shares Send's slot.
// Version 4 adds the draft jump shortcuts; older records gain them at their default place.
// Version 5 adds the agent shortcut; older records gain it first on the left.
private const val COMPOSER_TOOLBAR_RECORD_VERSION = 5
private const val FIRST_RECORD_WITH_DRAFT_JUMPS = 4
private const val FIRST_RECORD_WITH_AGENT = 5

/** Stable presentation IDs only: callbacks, accounts and current capability never enter storage. */
internal enum class ComposerShortcut(
    val id: String,
) {
    SendingIdentity("sending_identity"),
    Agent("agent"),
    More("more"),
    Emoji("emoji"),
    Paste("paste"),
    Dictation("dictation"),
    Translate("translate"),
    VoiceNote("voice_note"),
    Camera("camera"),
    Gallery("gallery"),
    Files("files"),
    Location("location"),
    Person("person"),
    Contact("contact"),
    Poll("poll"),
    Sticker("sticker"),
    Gif("gif"),
    JumpTop("jump_top"),
    JumpBottom("jump_bottom"),

    /** Agent slash commands (#4463); offered only in chats where an agent's session lists commands. */
    Commands("commands"),
}

/** Draft navigation shortcuts; they appear only while a long draft is scrolled away from their edge. */
internal val composerDraftJumpShortcuts = setOf(ComposerShortcut.JumpTop, ComposerShortcut.JumpBottom)

internal enum class ComposerToolbarLayout(
    val id: String,
) {
    Automatic("automatic"),
    AlwaysExpanded("always_expanded"),
}

internal enum class ComposerShortcutSide { Left, Right }

/** Voice notes share Send's slot while the composer is empty unless pinned to a toolbar side. */
internal enum class ComposerVoicePlacement { Send, Left, Right }

internal data class ComposerToolbarSettings(
    val shortcuts: List<ComposerShortcut> = defaultComposerShortcuts,
    val layout: ComposerToolbarLayout = ComposerToolbarLayout.Automatic,
    val rightShortcuts: Set<ComposerShortcut> = defaultRightComposerShortcuts,
    /** Off hides the voice launcher everywhere while remembering its placement. */
    val voiceEnabled: Boolean = true,
) {
    /** Retains the saved overflow position; runtime hides More when its menu would be empty. */
    fun normalized(): ComposerToolbarSettings {
        val unique = shortcuts.distinct()
        return copy(shortcuts = if (ComposerShortcut.More in unique) unique else listOf(ComposerShortcut.More) + unique)
    }

    /** Where the voice launcher appears; an unpinned launcher always shares Send's slot. */
    val voicePlacement: ComposerVoicePlacement
        get() =
            when {
                ComposerShortcut.VoiceNote !in shortcuts -> ComposerVoicePlacement.Send
                side(ComposerShortcut.VoiceNote) == ComposerShortcutSide.Right -> ComposerVoicePlacement.Right
                else -> ComposerVoicePlacement.Left
            }

    /** Shown only while an enabled voice launcher shares Send's slot. */
    val voiceOnSend: Boolean get() = voiceEnabled && voicePlacement == ComposerVoicePlacement.Send

    /** Saved order without a switched-off voice launcher. */
    val displayedShortcuts: List<ComposerShortcut>
        get() = normalized().shortcuts.filter { voiceEnabled || it != ComposerShortcut.VoiceNote }

    /** Moves the voice launcher between Send's slot and either toolbar side. */
    fun withVoicePlacement(placement: ComposerVoicePlacement): ComposerToolbarSettings =
        when (placement) {
            ComposerVoicePlacement.Send -> copy(shortcuts = shortcuts - ComposerShortcut.VoiceNote)
            ComposerVoicePlacement.Left, ComposerVoicePlacement.Right -> {
                val side =
                    if (placement == ComposerVoicePlacement.Left) {
                        ComposerShortcutSide.Left
                    } else {
                        ComposerShortcutSide.Right
                    }
                if (ComposerShortcut.VoiceNote in shortcuts) {
                    withSide(ComposerShortcut.VoiceNote, side)
                } else {
                    insertOnSide(ComposerShortcut.VoiceNote, side, Int.MAX_VALUE)
                }
            }
        }

    /** Removes an optional shortcut; the saved More position remains available for future hidden attachments. */
    fun without(shortcut: ComposerShortcut): ComposerToolbarSettings =
        if (shortcut ==
            ComposerShortcut.More
        ) {
            this
        } else {
            copy(shortcuts = shortcuts - shortcut)
        }

    /** Moves or adds a shortcut at a bounded index without introducing duplicates. */
    fun insert(
        shortcut: ComposerShortcut,
        index: Int,
    ): ComposerToolbarSettings {
        val remaining = shortcuts - shortcut
        return copy(shortcuts = remaining.toMutableList().apply { add(index.coerceIn(0, size), shortcut) }).normalized()
    }

    /** Returns the shortcut's persisted physical side without applying layout direction. */
    fun side(shortcut: ComposerShortcut): ComposerShortcutSide {
        val isRight = shortcut in rightShortcuts
        return if (isRight) ComposerShortcutSide.Right else ComposerShortcutSide.Left
    }

    /** Keeps saved shortcut order while selecting one physical side. */
    fun onSide(side: ComposerShortcutSide): List<ComposerShortcut> = shortcuts.filter { this.side(it) == side }

    /** Changes a shortcut's physical side without changing its saved order. */
    fun withSide(
        shortcut: ComposerShortcut,
        side: ComposerShortcutSide,
    ): ComposerToolbarSettings =
        copy(
            rightShortcuts =
                if (side == ComposerShortcutSide.Right) rightShortcuts + shortcut else rightShortcuts - shortcut,
        )

    /** Inserts a shortcut at a bounded position among its destination-side siblings. */
    fun insertOnSide(
        shortcut: ComposerShortcut,
        side: ComposerShortcutSide,
        index: Int,
    ): ComposerToolbarSettings {
        val remaining = shortcuts - shortcut
        val siblings = remaining.filter { this.side(it) == side }
        val anchor = siblings.getOrNull(index.coerceAtLeast(0))
        val target =
            if (anchor != null) {
                remaining.indexOf(anchor)
            } else {
                siblings.lastOrNull()?.let { remaining.indexOf(it) + 1 } ?: remaining.size
            }
        return insert(shortcut, target).withSide(shortcut, side)
    }

    /** Serializes stable presentation preferences, excluding runtime account and action state. */
    fun encode(): String =
        JSONObject()
            .put("version", COMPOSER_TOOLBAR_RECORD_VERSION)
            .put("shortcuts", JSONArray(normalized().shortcuts.map { it.id }))
            .put("layout", layout.id)
            .put("rightShortcuts", JSONArray(rightShortcuts.map { it.id }))
            .put("voiceEnabled", voiceEnabled)
            .toString()

    /** Records saved before the jump shortcuts existed keep their choices and gain the default jump placement. */
    private fun withDefaultDraftJumps(): ComposerToolbarSettings =
        composerDraftJumpShortcuts.fold(this) { settings, shortcut ->
            settings.insertOnSide(shortcut, ComposerShortcutSide.Right, Int.MAX_VALUE)
        }

    /** Records saved before the agent shortcut existed keep their choices and gain it first on the left. */
    private fun withDefaultAgent() = normalized().insertOnSide(ComposerShortcut.Agent, ComposerShortcutSide.Left, 0)

    companion object {
        /** Unknown IDs are ignored without scrambling surviving choices; malformed records reset safely. */
        fun decode(encoded: String?): ComposerToolbarSettings {
            if (encoded == null) return ComposerToolbarSettings()
            return runCatching {
                val record = JSONObject(encoded)
                val version = record.get("version")
                require(version is Int)
                require(version in 1..COMPOSER_TOOLBAR_RECORD_VERSION)
                val array = record.getJSONArray("shortcuts")
                require(array.length() <= MAX_STORED_COMPOSER_SHORTCUTS)
                val ids = (0 until array.length()).map { index -> array.get(index).also { require(it is String) } }
                val shortcuts = ids.mapNotNull { id -> ComposerShortcut.entries.firstOrNull { it.id == id } }
                val layout =
                    ComposerToolbarLayout.entries.firstOrNull { it.id == record.optString("layout") }
                        ?: ComposerToolbarLayout.Automatic
                val right =
                    if (version == 1) {
                        // Version 1 did not store sides; retain its original physical assignments.
                        setOf(
                            ComposerShortcut.Emoji,
                            ComposerShortcut.Paste,
                            ComposerShortcut.Dictation,
                            ComposerShortcut.VoiceNote,
                        )
                    } else {
                        val sides = record.getJSONArray("rightShortcuts")
                        require(sides.length() <= MAX_STORED_COMPOSER_SHORTCUTS)
                        (0 until sides.length())
                            .mapNotNull { index ->
                                val id = sides.get(index).also { require(it is String) }
                                ComposerShortcut.entries.firstOrNull { it.id == id }
                            }.toSet()
                    }
                // An unpinned voice launcher from any version now shares Send's slot.
                val voiceEnabled = record.opt("voiceEnabled")?.let { it as Boolean } ?: true
                val decoded = ComposerToolbarSettings(shortcuts, layout, right, voiceEnabled)
                val withJumps =
                    if (version < FIRST_RECORD_WITH_DRAFT_JUMPS) decoded.withDefaultDraftJumps() else decoded
                (if (version < FIRST_RECORD_WITH_AGENT) withJumps.withDefaultAgent() else withJumps).normalized()
            }.getOrElse { ComposerToolbarSettings() }
        }
    }
}

internal val defaultComposerShortcuts =
    listOf(
        ComposerShortcut.Agent,
        ComposerShortcut.SendingIdentity,
        ComposerShortcut.More,
        ComposerShortcut.Emoji,
        ComposerShortcut.JumpTop,
        ComposerShortcut.JumpBottom,
    )

/** Remembered for a voice launcher moved out of Send's slot; Send placement ignores toolbar sides. */
internal val defaultRightComposerShortcuts =
    setOf(ComposerShortcut.VoiceNote, ComposerShortcut.JumpTop, ComposerShortcut.JumpBottom)
