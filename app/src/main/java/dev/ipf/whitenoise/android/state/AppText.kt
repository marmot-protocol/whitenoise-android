package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R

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

    /** People by name in the locale's own list style, with [unnamed] more counted after them. */
    data class People(
        val names: List<String>,
        val unnamed: Int,
    ) : AppText {
        /** Joins the names and adds the count only when somebody is left out. */
        override fun resolve(context: Context): String {
            val listed = names.joinToString(context.getString(R.string.group_change_question_people_separator))
            return if (unnamed == 0) {
                listed
            } else {
                context.resources.getQuantityString(
                    R.plurals.group_change_question_more_people,
                    unnamed,
                    listed,
                    unnamed,
                )
            }
        }
    }
}

/** How many people one message names before it counts the rest, so a large removal still fits a notice. */
internal const val MAX_NAMED_PEOPLE = 5

/** Names the first [MAX_NAMED_PEOPLE] of [memberIds]. Someone without a name joins the count of the rest. */
internal fun namedPeople(
    memberIds: List<String>,
    displayName: (String) -> String,
): AppText {
    val names = memberIds.take(MAX_NAMED_PEOPLE).map(displayName).filter(String::isNotBlank)
    return if (names.isEmpty()) {
        AppText.Plural(R.plurals.group_member_count, memberIds.size)
    } else {
        AppText.People(names, memberIds.size - names.size)
    }
}
