package dev.ipf.whitenoise.android.state

/** The level a scoped setting is stored at; a chat inherits from its account, which inherits from the device. */
internal enum class SettingLevel { Device, Account, Chat }

/** Where a scoped setting is read or written. Account and chat scopes always name a recognized [SettingOwner]. */
internal sealed interface SettingScope {
    val level: SettingLevel

    /** The next scope to inherit from, or null at the device. */
    val parent: SettingScope?

    /** The account this scope belongs to, or null at the device. */
    val owner: SettingOwner?

    /** Device-wide value, available before any account loads. */
    data object Device : SettingScope {
        override val level get() = SettingLevel.Device
        override val parent: SettingScope? get() = null
        override val owner: SettingOwner? get() = null
    }

    /** One account's default for its chats. */
    data class Account(
        override val owner: SettingOwner,
    ) : SettingScope {
        override val level get() = SettingLevel.Account
        override val parent: SettingScope get() = Device
    }

    /** One chat of one account; two accounts sharing a group keep separate values. */
    data class Chat(
        override val owner: SettingOwner,
        val groupIdHex: String,
    ) : SettingScope {
        override val level get() = SettingLevel.Chat
        override val parent: SettingScope get() = Account(owner)
    }
}

/**
 * An account as scoped settings know it: the exact MDK account [label], bound to its [accountIdHex] so a reused label
 * never inherits another account's choices, and a duplicate account ID under another label keeps its own.
 */
internal data class SettingOwner(
    val label: String,
    val accountIdHex: String,
)

/** Converts one setting's value to and from its stored string. [decode] returns null for malformed data. */
internal interface SettingCodec<T : Any> {
    /** The stored string of [value]. */
    fun encode(value: T): String

    /** The value [stored] holds, or null when it is malformed. */
    fun decode(stored: String): T?
}

/** Stores booleans as `true`/`false`; anything else is malformed and treated as absent. */
internal object BooleanSettingCodec : SettingCodec<Boolean> {
    /** `true` or `false`. */
    override fun encode(value: Boolean): String = value.toString()

    /** The boolean [stored] spells exactly, or null for anything else. */
    override fun decode(stored: String): Boolean? =
        when (stored) {
            "true" -> true
            "false" -> false
            else -> null
        }
}

/**
 * A setting with a stable persisted [id] (never derived from class names, ordinals or resources), its [codec], the
 * factory [default] used when no scope stores a value, and the levels it may be stored at.
 */
internal data class SettingKey<T : Any>(
    val id: String,
    val codec: SettingCodec<T>,
    val default: () -> T,
    val allowedScopes: Set<SettingLevel>,
)

/** Which level supplied an effective value. */
internal enum class SettingSource { Factory, Device, Account, Chat }

/** The effective [value], where it came from, and the value stored at the requested scope itself (null inherits). */
internal data class ResolvedSetting<T : Any>(
    val value: T,
    val source: SettingSource,
    val explicitValue: T?,
)

/**
 * Resolves [key] at [at]: the explicit value there, else the nearest allowed ancestor's, else the factory default.
 * Only an absent value inherits; an explicit value equal to its parent still wins. [read] returns the decoded value
 * stored at one scope, or null when absent or malformed.
 */
internal fun <T : Any> resolveSetting(
    key: SettingKey<T>,
    at: SettingScope,
    read: (SettingScope) -> T?,
): ResolvedSetting<T> {
    val explicit = if (at.level in key.allowedScopes) read(at) else null
    var scope: SettingScope? = at
    while (scope != null) {
        val value = if (scope === at) explicit else scope.takeIf { it.level in key.allowedScopes }?.let(read)
        if (value != null) return ResolvedSetting(value, scope.level.source, explicit)
        scope = scope.parent
    }
    return ResolvedSetting(key.default(), SettingSource.Factory, explicit)
}

private val SettingLevel.source: SettingSource
    get() =
        when (this) {
            SettingLevel.Device -> SettingSource.Device
            SettingLevel.Account -> SettingSource.Account
            SettingLevel.Chat -> SettingSource.Chat
        }
