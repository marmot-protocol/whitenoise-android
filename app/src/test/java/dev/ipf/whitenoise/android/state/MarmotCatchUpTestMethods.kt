package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface

/** JVM name of `MarmotInterface.catchUpAccountsWithId`, which Kotlin mangles because it returns `ULong`. */
internal val CATCH_UP_WITH_ID_METHOD: String =
    MarmotInterface::class.java.methods
        .first { it.name.substringBefore('-') == "catchUpAccountsWithId" }
        .name
