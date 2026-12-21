package app.ezcall.android

const val LEGACY_CALL_HISTORY_LIMIT = 100
const val CALL_HISTORY_LIMIT = 500

fun callHistoryLimit(request: Any?) = when (request) {
    CALL_HISTORY_LIMIT -> CALL_HISTORY_LIMIT
    else -> LEGACY_CALL_HISTORY_LIMIT
}
