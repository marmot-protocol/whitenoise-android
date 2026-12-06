package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

sealed interface AppText {
    fun resolve(context: Context): String

    data class Plain(
        val value: String,
    ) : AppText {
        override fun resolve(context: Context): String = value
    }

    data class Resource(
        @param:StringRes val resId: Int,
        val args: List<Any> = emptyList(),
    ) : AppText {
        /** Resolves the string, resolving any [AppText] argument first so one notice can nest another's text. */
        override fun resolve(context: Context): String =
            if (args.isEmpty()) {
                context.getString(resId)
            } else {
                context.getString(resId, *args.map { (it as? AppText)?.resolve(context) ?: it }.toTypedArray())
            }
    }

    /** A count-bearing resource whose [quantity] picks the locale's plural form and fills its count argument. */
    data class Plural(
        @param:PluralsRes val resId: Int,
        val quantity: Int,
    ) : AppText {
        /** Resolves the plural form for [quantity] and formats [quantity] into it. */
        override fun resolve(context: Context): String = context.resources.getQuantityString(resId, quantity, quantity)
    }
}
