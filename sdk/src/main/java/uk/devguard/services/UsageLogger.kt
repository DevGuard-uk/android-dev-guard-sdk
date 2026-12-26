package uk.devguard.services

import org.json.JSONArray
import org.json.JSONObject

internal class UsageLogger(
    private val storage: SecureStorageService,
    private var outbox: DiagnosticOutbox? = null,
) {
    private val maxEvents = 100

    fun setOutbox(outbox: DiagnosticOutbox?) {
        this.outbox = outbox
    }

    fun logEvent(type: String, data: Map<String, Any?> = emptyMap()) {
        val payload = mapOf(
            "type" to type,
            "timestamp" to System.currentTimeMillis(),
            "data" to data,
        )
        val logs = getLogs().toMutableList()
        logs.add(payload)
        while (logs.size > maxEvents) {
            logs.removeAt(0)
        }
        storage.write(
            uk.devguard.core.DevGuardConstants.USAGE_LOGS_KEY,
            JSONArray(logs.map { JSONObject(it) }).toString(),
        )
        try {
            outbox?.enqueue("usage", payload)
        } catch (_: Exception) {
            // Outbox failure must never crash the host application
        }
    }

    fun getLogs(): List<Map<String, Any?>> {
        val raw = storage.read(uk.devguard.core.DevGuardConstants.USAGE_LOGS_KEY) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                obj.toMap()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clearLogs() {
        storage.delete(uk.devguard.core.DevGuardConstants.USAGE_LOGS_KEY)
        try {
            outbox?.clearAckedOnly()
        } catch (_: Exception) {
            // Never throw
        }
    }

    private fun JSONObject.toMap(): Map<String, Any?> {
        val map = mutableMapOf<String, Any?>()
        keys().forEach { key -> map[key] = get(key) }
        return map
    }
}
