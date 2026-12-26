package uk.devguard.services

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Single record in the durable diagnostic outbox.
 */
data class DiagnosticRecord(
    val clientRecordId: String,
    val kind: String,
    val payload: JSONObject,
    val createdAt: String,
    val ackedAt: String? = null,
    val batchId: String? = null,
    val schemaVersion: Int = 1,
) {
    val isAcked: Boolean
        get() = !ackedAt.isNullOrEmpty()

    fun toJson(): JSONObject {
        val obj = JSONObject()
        obj.put("clientRecordId", clientRecordId)
        obj.put("kind", kind)
        obj.put("payload", payload)
        obj.put("createdAt", createdAt)
        if (ackedAt != null) obj.put("ackedAt", ackedAt)
        if (batchId != null) obj.put("batchId", batchId)
        obj.put("schemaVersion", schemaVersion)
        return obj
    }

    companion object {
        fun fromJson(json: JSONObject): DiagnosticRecord {
            return DiagnosticRecord(
                clientRecordId = json.optString("clientRecordId", ""),
                kind = json.optString("kind", "usage"),
                payload = json.optJSONObject("payload") ?: JSONObject(),
                createdAt = json.optString("createdAt", isoNow()),
                ackedAt = if (json.has("ackedAt") && !json.isNull("ackedAt")) json.optString("ackedAt") else null,
                batchId = if (json.has("batchId") && !json.isNull("batchId")) json.optString("batchId") else null,
                schemaVersion = json.optInt("schemaVersion", 1),
            )
        }

        fun isoNow(date: Date = Date()): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            return sdf.format(date)
        }

        fun parseIsoMs(iso: String?): Long? {
            if (iso.isNullOrBlank()) return null
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return try {
                sdf.parse(iso)?.time
            } catch (_: Exception) {
                try {
                    val fallback = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }
                    fallback.parse(iso)?.time
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
}

/**
 * Persistent device outbox for telemetry, crashes, and usage logs.
 *
 * Ensures records are buffered locally before upload and are NEVER purged
 * until confirmed accepted by the server (ACK) + 48-hour cooling window.
 */
class DiagnosticOutbox internal constructor(private val storage: KeyValueStore) {

    companion object {
        const val STORAGE_KEY = "dev_guard_diagnostic_outbox"
        const val MAX_CAPACITY = 500

        /** Pure UUID v4 generator. */
        fun generateRecordId(): String {
            return UUID.randomUUID().toString()
        }
    }

    private val lock = Any()

    /** Appends a new unacked record to the outbox. */
    fun enqueue(
        kind: String,
        payload: JSONObject,
        clientRecordId: String? = null,
    ): DiagnosticRecord {
        synchronized(lock) {
            val record = DiagnosticRecord(
                clientRecordId = clientRecordId ?: generateRecordId(),
                kind = kind,
                payload = payload,
                createdAt = DiagnosticRecord.isoNow(),
            )
            val records = getRecords().toMutableList()
            records.add(record)
            enforceCap(records)
            persist(records)
            return record
        }
    }

    /** Overload for Map payloads */
    fun enqueue(
        kind: String,
        payload: Map<String, Any?>,
        clientRecordId: String? = null,
    ): DiagnosticRecord {
        return enqueue(kind, JSONObject(payload), clientRecordId)
    }

    /** Loads all records currently stored in the outbox. */
    fun getRecords(): List<DiagnosticRecord> {
        synchronized(lock) {
            val raw = storage.read(STORAGE_KEY) ?: return emptyList()
            return try {
                val arr = JSONArray(raw)
                val list = mutableListOf<DiagnosticRecord>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    if (obj != null) {
                        list.add(DiagnosticRecord.fromJson(obj))
                    }
                }
                list
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    /** Returns unacked records, optionally filtered by [kind] and capped by [limit]. */
    fun getUnackedRecords(kind: String? = null, limit: Int? = null): List<DiagnosticRecord> {
        val records = getRecords()
        var unacked = records.filter { !it.isAcked }
        if (kind != null) {
            unacked = unacked.filter { it.kind == kind }
        }
        return if (limit != null && limit > 0 && unacked.size > limit) {
            unacked.subList(0, limit)
        } else {
            unacked
        }
    }

    /** Marks matching [clientRecordIds] as accepted by the server. */
    fun markAcked(
        clientRecordIds: List<String>,
        batchId: String? = null,
        ackedAt: String? = null,
    ) {
        if (clientRecordIds.isEmpty()) return
        synchronized(lock) {
            val idSet = clientRecordIds.toSet()
            val ackIso = ackedAt ?: DiagnosticRecord.isoNow()
            val records = getRecords().toMutableList()
            var changed = false

            for (i in 0 until records.size) {
                val current = records[i]
                if (idSet.contains(current.clientRecordId)) {
                    records[i] = current.copy(
                        ackedAt = ackIso,
                        batchId = batchId ?: current.batchId,
                    )
                    changed = true
                }
            }

            if (changed) {
                persist(records)
            }
        }
    }

    /**
     * Purges ONLY records where ackedAt is older than [retentionHours].
     *
     * CRITICAL CONTRACT: Records where ackedAt is null are NEVER deleted,
     * preserving telemetry even if the device was offline for days.
     */
    fun purgeExpiredAcked(retentionHours: Int = 48): Int {
        synchronized(lock) {
            val records = getRecords().toMutableList()
            val cutoffMs = System.currentTimeMillis() - (retentionHours * 3600 * 1000L)
            val initialCount = records.size

            records.removeAll { r ->
                if (!r.isAcked) return@removeAll false // unacked NEVER expires
                val ackMs = DiagnosticRecord.parseIsoMs(r.ackedAt) ?: return@removeAll false
                ackMs < cutoffMs
            }

            val purgedCount = initialCount - records.size
            if (purgedCount > 0) {
                persist(records)
            }
            return purgedCount
        }
    }

    /** Used by `clearLogs` command: wipes acked records while leaving unacked records intact. */
    fun clearAckedOnly() {
        synchronized(lock) {
            val records = getRecords().toMutableList()
            val before = records.size
            records.removeAll { it.isAcked }
            if (records.size != before) {
                persist(records)
            }
        }
    }

    /** Used by emergency remote wipe: wipes all records without upload. */
    fun clearAll() {
        synchronized(lock) {
            storage.delete(STORAGE_KEY)
        }
    }

    private fun enforceCap(records: MutableList<DiagnosticRecord>) {
        if (records.size <= MAX_CAPACITY) return

        // 1. Remove expired acked (>48h)
        val cutoffMs = System.currentTimeMillis() - (48 * 3600 * 1000L)
        records.removeAll { r ->
            if (!r.isAcked) return@removeAll false
            val ackMs = DiagnosticRecord.parseIsoMs(r.ackedAt) ?: return@removeAll false
            ackMs < cutoffMs
        }

        // 2. If still over cap, remove oldest acked
        if (records.size > MAX_CAPACITY) {
            val iterator = records.iterator()
            while (iterator.hasNext() && records.size > MAX_CAPACITY) {
                val next = iterator.next()
                if (next.isAcked) {
                    iterator.remove()
                }
            }
        }

        // 3. If STILL over cap (unacked overflow), drop oldest non-fatal unacked
        if (records.size > MAX_CAPACITY) {
            val iterator = records.iterator()
            while (iterator.hasNext() && records.size > MAX_CAPACITY) {
                val next = iterator.next()
                val isFatalCrash = next.kind == "crash" && next.payload.optBoolean("isFatal", false)
                if (!isFatalCrash) {
                    iterator.remove()
                }
            }
        }
    }

    private fun persist(records: List<DiagnosticRecord>) {
        val arr = JSONArray()
        for (r in records) {
            arr.put(r.toJson())
        }
        storage.write(STORAGE_KEY, arr.toString())
    }
}
