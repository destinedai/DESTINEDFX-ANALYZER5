package com.example.ui

/** User-visible error text must be actionable prose, never a transport/runtime diagnostic. */
object UiErrorMessages {
    private val diagnosticText = Regex(
        "(?i)\\b(?:error|exception|null(?:pointer)?|timeout|timed out|stack trace|traceback)\\b" +
            "|\\bHTTP\\s*\\d{3}\\b" +
            "|\\b(?:400|401|403|404|408|409|429|500|502|503|504)\\b" +
            "|\\b[A-Z][A-Z0-9]+(?:_[A-Z0-9]+)+\\b"
    )

    fun safeDetail(candidate: String?, fallback: String): String {
        val value = candidate?.trim().orEmpty()
        val normalized = value.lowercase(java.util.Locale.ROOT)
        val embeddedDiagnostic = listOf(
            "error", "exception", "null", "timeout", "timed out", "stack trace", "traceback",
            "htt p", "http 400", "http 401", "http 403", "http 404", "http 408", "http 409",
            "http 429", "http 500", "http 502", "http 503", "http 504"
        ).any(normalized::contains)
        if (value.isBlank() || value.any { it == '\n' || it == '\r' } ||
            diagnosticText.containsMatchIn(value) || embeddedDiagnostic) return fallback
        return value.take(180)
    }

    fun brokerLogin(code: String?, detail: String? = null): String = when (code.orEmpty().trim().uppercase()) {
        "WRONG_CREDENTIALS", "INVALID_LOGIN", "LOGIN_FAILED", "LOGIN_FAILED_UNCLASSIFIED" ->
            "The broker could not verify this login. Check the account login and password."
        "SERVER_NOT_FOUND", "INVALID_SERVER" ->
            "Server not found: that is not the exact server for this account. Check the exact server and Demo/Live mode from your broker account, then tap SIGN IN again."
        "NO_CONNECTION", "MT5_CONNECTION_FAILED" ->
            "No internet or broker connection. Check your connection; DestinedFX will try again automatically."
        "HOST_WAKE_FAILED", "HOST_NOT_READY" ->
            "The Lightning host is still waking. DestinedFX will check host readiness automatically."
        "CONFIGURATION_REQUIRED" ->
            "The Main Bridge setup is incomplete. The Lightning Main host must be ready before broker login."
        "MANAGEMENT_SIGN_IN_REQUIRED" ->
            "Sign in to your DestinedFX management account before connecting this broker."
        "PER_USER_TERMINAL_ISOLATION_REQUIRED" ->
            "The private MT5 terminal is not ready yet. Broker credentials were not submitted."
        else -> safeDetail(
            detail,
            "MT5 login could not be verified. Check the broker login, password, server and internet connection."
        )
    }
}
