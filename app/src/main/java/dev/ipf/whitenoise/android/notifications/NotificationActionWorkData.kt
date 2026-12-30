package dev.ipf.whitenoise.android.notifications

import androidx.work.Data
import androidx.work.workDataOf

/** WorkManager input encoding for notification actions and their encrypted reply payloads. */
internal object NotificationActionWorkData {
    private const val KEY_ACTION = "action"
    private const val KEY_ACCOUNT_REF = "account_ref"
    private const val KEY_GROUP_ID_HEX = "group_id_hex"
    private const val KEY_MESSAGE_ID_HEX = "message_id_hex"
    private const val KEY_READ_THROUGH_MESSAGE_ID_HEX = "read_through_message_id_hex"
    private const val KEY_TARGET_KIND = "target_kind"
    private const val KEY_NOTIFICATION_TAG = "notification_tag"
    private const val KEY_NOTIFICATION_ID = "notification_id"

    /** Encodes [action] and its target into WorkManager input data, omitting the read-through key when absent. */
    fun encode(action: NotificationAction): Data {
        val entries =
            buildList {
                add(
                    KEY_ACTION to
                        when (action.kind) {
                            NotificationActionKind.REPLY -> NotificationActions.ACTION_REPLY
                            NotificationActionKind.REACT -> NotificationActions.ACTION_REACT
                            NotificationActionKind.MARK_READ -> NotificationActions.ACTION_MARK_READ
                        },
                )
                add(KEY_ACCOUNT_REF to action.target.accountRef)
                add(KEY_GROUP_ID_HEX to action.target.groupIdHex)
                add(KEY_MESSAGE_ID_HEX to action.target.messageIdHex.orEmpty())
                action.readThroughMessageIdHex?.let { add(KEY_READ_THROUGH_MESSAGE_ID_HEX to it) }
                add(KEY_TARGET_KIND to action.target.kind.name)
                add(KEY_NOTIFICATION_TAG to action.notificationTag)
                add(KEY_NOTIFICATION_ID to action.notificationId)
            }
        return workDataOf(*entries.toTypedArray())
    }

    /** Decodes and revalidates stored action fields, or null when any field is missing or invalid. */
    fun decode(data: Data): NotificationAction? =
        NotificationActions
            .parseRawFields(
                action = data.getString(KEY_ACTION),
                accountRef = accountRef(data),
                groupIdHex = data.getString(KEY_GROUP_ID_HEX),
                messageIdHex = data.getString(KEY_MESSAGE_ID_HEX),
                targetKindName = data.getString(KEY_TARGET_KIND),
                notificationTag = data.getString(KEY_NOTIFICATION_TAG),
                notificationId = data.getInt(KEY_NOTIFICATION_ID, Int.MIN_VALUE).takeUnless { it == Int.MIN_VALUE },
            )?.copy(readThroughMessageIdHex = data.getString(KEY_READ_THROUGH_MESSAGE_ID_HEX))

    /** The stored owner is still readable when another field in the action is invalid. */
    fun accountRef(data: Data): String? = data.getString(KEY_ACCOUNT_REF)

    /** Encodes [action] plus the encrypted reply payload stored under [ivKey] and [ciphertextKey]. */
    fun encodeEncrypted(
        action: NotificationAction,
        ivKey: String,
        ciphertextKey: String,
        encrypted: EncryptedNotificationReply,
        extra: Data.Builder.() -> Unit = {},
    ): Data =
        Data
            .Builder()
            .putAll(encode(action))
            .putByteArray(ivKey, encrypted.initializationVector)
            .putByteArray(ciphertextKey, encrypted.ciphertext)
            .apply(extra)
            .build()

    /** Reads the encrypted reply stored under [ivKey] and [ciphertextKey], or null when either is absent. */
    fun decodeEncrypted(
        data: Data,
        ivKey: String,
        ciphertextKey: String,
    ): EncryptedNotificationReply? {
        val iv = data.getByteArray(ivKey)
        val ciphertext = data.getByteArray(ciphertextKey)
        return if (iv != null && ciphertext != null) EncryptedNotificationReply(iv, ciphertext) else null
    }
}
