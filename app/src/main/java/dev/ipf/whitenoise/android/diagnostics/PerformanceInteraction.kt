package dev.ipf.whitenoise.android.diagnostics

/** Closed interaction vocabulary for `op=interaction` latency probes. */
internal enum class PerformanceInteraction(
    val wireName: String,
    /** Settles at an explicit hook (route settled, scroll stopped) instead of frame quiescence. */
    val explicitSettle: Boolean = false,
    /** Reports only `settled` and `jank_summary`: a fling has no useful frame. */
    val fling: Boolean = false,
    /** A begin while one of this kind is still open keeps the earlier start, so a typing burst is one interaction. */
    val coalesces: Boolean = false,
) {
    CHAT_OPEN("chat_open", explicitSettle = true),
    BACK_TO_LIST("back_to_list", explicitSettle = true),
    TEXT_SEND_BUBBLE("text_send_bubble"),
    MESSAGE_MENU_OPEN("message_menu_open"),
    SEARCH_RESULTS("search_results", coalesces = true),
    ACCOUNT_SWITCH("account_switch"),
    CHAT_LIST_FLING("chat_list_fling", explicitSettle = true, fling = true),
    CONVERSATION_FLING("conversation_fling", explicitSettle = true, fling = true),
}

/** Closed set of loading indicators whose visible time is reported as `loading_visible`. */
internal enum class PerformancePerceivedLoading(
    val wireName: String,
) {
    FULL_SCREEN("full_screen"),
    STARTUP("startup"),
    CONVERSATION_INITIAL("conversation_initial"),
    GLOBAL_SEARCH_RESULTS("global_search_results"),
}
