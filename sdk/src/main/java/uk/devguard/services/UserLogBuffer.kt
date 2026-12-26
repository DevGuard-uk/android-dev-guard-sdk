package uk.devguard.services

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Local ring buffer for integrator [uk.devguard.DevGuard.setUserLog] steps.
 * Persisted via encrypted prefs (same family as [UsageLogger]).
 */
internal class UserLogBuffer(private val storage: SecureStorageService) {
    private val maxEvents = 200
    private val stringMax = 80
    private val extrasJsonMax = 400
    private val dedupMs = 800L
    private val secretKeyRe = Regex("pass|token|secret|auth|cookie", RegexOption.IGNORE_CASE)
    private val actions = setOf("view", "tap", "submit", "appear", "disappear", "error", "custom")
    private val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    /** Never throws. Empty [screen] is ignored. */
    fun log(
        screen: String,
        widget: String? = null,
        className: String? = null,
        action: String = "view",
        extras: Map<String, Any?>? = null,
    ) {
        try {
            val sanitized = sanitize(screen, widget, className, action, extras) ?: return
            val logs = getLogs().toMutableList()
            val nowMs = parseIsoMs(sanitized["timestamp"] as? String)
            val key = dedupKey(sanitized)

            if (logs.isNotEmpty()) {
                val last = logs.last()
                if (dedupKey(last) == key) {
                    val lastMs = parseIsoMs(last["timestamp"] as? String)
                    if (nowMs - lastMs <= dedupMs) {
                        logs[logs.lastIndex] = sanitized
                        persist(logs)
                        return
                    }
                }
            }

            logs.add(sanitized)
            while (logs.size > maxEvents) {
                logs.removeAt(0)
            }
            persist(logs)
        } catch (_: Exception) {
            // Never throw to host app
        }
    }

    fun getLogs(): List<Map<String, Any?>> {
        val raw = storage.read(uk.devguard.core.DevGuardConstants.USER_LOGS_KEY) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                arr.getJSONObject(i).toMap()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clearLogs() {
        storage.delete(uk.devguard.core.DevGuardConstants.USER_LOGS_KEY)
    }

    private fun persist(logs: List<Map<String, Any?>>) {
        val arr = JSONArray()
        for (log in logs) {
            val obj = JSONObject()
            for ((key, value) in log) {
                when (value) {
                    null -> obj.put(key, JSONObject.NULL)
                    is Map<*, *> -> obj.put(key, JSONObject(value as Map<*, *>))
                    else -> obj.put(key, value)
                }
            }
            arr.put(obj)
        }
        storage.write(uk.devguard.core.DevGuardConstants.USER_LOGS_KEY, arr.toString())
    }

    private fun sanitize(
        screen: String,
        widget: String?,
        className: String?,
        action: String,
        extras: Map<String, Any?>?,
    ): Map<String, Any?>? {
        val s = truncate(screen, stringMax)
        if (s.isEmpty()) return null
        val out = mutableMapOf<String, Any?>(
            "screen" to s,
            "action" to normalizeAction(action),
            "timestamp" to isoFormat.format(Date()),
        )
        truncate(widget, stringMax).takeIf { it.isNotEmpty() }?.let { out["widget"] = it }
        truncate(className, stringMax).takeIf { it.isNotEmpty() }?.let { out["className"] = it }
        sanitizeExtras(extras)?.let { out["extras"] = it }
        return out
    }

    private fun normalizeAction(raw: String): String {
        val a = raw.lowercase(Locale.US).trim()
        return if (a in actions) a else "custom"
    }

    private fun truncate(value: String?, max: Int): String {
        val s = value?.trim().orEmpty()
        if (s.isEmpty()) return ""
        return if (s.length > max) s.substring(0, max) else s
    }

    private fun sanitizeExtras(extras: Map<String, Any?>?): Map<String, Any?>? {
        if (extras.isNullOrEmpty()) return null
        val out = linkedMapOf<String, Any?>()
        for (key in extras.keys.sorted()) {
            if (key.isEmpty() || secretKeyRe.containsMatchIn(key)) continue
            when (val value = extras[key]) {
                is String -> out[key] = truncate(value, stringMax)
                is Number, is Boolean -> out[key] = value
            }
        }
        if (out.isEmpty()) return null
        if (JSONObject(out).toString().length <= extrasJsonMax) return out
        val trimmed = linkedMapOf<String, Any?>()
        for ((key, value) in out) {
            trimmed[key] = value
            if (JSONObject(trimmed).toString().length > extrasJsonMax) {
                trimmed.remove(key)
                break
            }
        }
        return trimmed.takeIf { it.isNotEmpty() }
    }

    private fun dedupKey(log: Map<String, Any?>): String {
        return "${log["screen"]}|${log["widget"] ?: ""}|${log["className"] ?: ""}|${log["action"]}"
    }

    private fun parseIsoMs(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return try {
            isoFormat.parse(raw)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun JSONObject.toMap(): Map<String, Any?> {
        val map = mutableMapOf<String, Any?>()
        keys().forEach { key ->
            when (val value = get(key)) {
                is JSONObject -> map[key] = value.toMap()
                is JSONArray -> {
                    val list = mutableListOf<Any?>()
                    for (i in 0 until value.length()) list.add(value.get(i))
                    map[key] = list
                }
                else -> map[key] = value
            }
        }
        return map
    }
}
