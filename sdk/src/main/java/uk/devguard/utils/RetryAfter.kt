package uk.devguard.utils

/**
 * Parse HTTP `Retry-After` (delta-seconds) and clamp to the SDK honor window (1–60).
 * Invalid / empty / HTTP-date → null (no multi-minute sleep on bad headers).
 */
internal object RetryAfter {
    fun parseSeconds(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val secs = raw.trim().toIntOrNull() ?: return null
        if (secs < 1) return null
        return if (secs > 60) 60 else secs
    }
}
