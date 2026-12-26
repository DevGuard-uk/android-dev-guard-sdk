package uk.devguard.services

import org.json.JSONArray
import org.json.JSONObject
import uk.devguard.core.DevGuardConstants
import uk.devguard.core.NativeBridge
import uk.devguard.core.StatusUrlResolver
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Result of a diagnostic batch flush attempt.
 */
data class DiagnosticBatchResult(
    val success: Boolean,
    val batchId: String? = null,
    val flushedCount: Int = 0,
    val ackedCount: Int = 0,
    val retryAfterSeconds: Int? = null,
    val error: String? = null,
)

/**
 * Orchestrates flushing buffered unacked records from [DiagnosticOutbox]
 * to the DevGuard API `/api/v1/telemetry/diagnostic-batch` (begin + commit).
 */
class DiagnosticBatchService(
    private var projectId: String? = null,
    private var secret: String? = null,
    private var baseUrl: String = NativeBridge.defaultStatusUrl(),
    private var deviceIdProvider: (() -> String?)? = null,
    private var outbox: DiagnosticOutbox? = null,
) {
    companion object {
        @Volatile
        private var rateLimitUntilMs: Long = 0

        val isRateLimited: Boolean
            get() = System.currentTimeMillis() < rateLimitUntilMs

        val rateLimitRemainingSeconds: Int
            get() {
                val diff = rateLimitUntilMs - System.currentTimeMillis()
                return if (diff > 0) Math.ceil(diff / 1000.0).toInt() else 0
            }

        fun resetRateLimitForTesting() {
            rateLimitUntilMs = 0
        }

        fun sha256Hex(bytes: ByteArray): String {
            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }

    fun configure(
        projectId: String,
        secret: String?,
        baseUrl: String,
        deviceIdProvider: (() -> String?)? = null,
        outbox: DiagnosticOutbox? = null,
    ) {
        this.projectId = projectId
        this.secret = secret
        this.baseUrl = baseUrl
        if (deviceIdProvider != null) this.deviceIdProvider = deviceIdProvider
        if (outbox != null) this.outbox = outbox
    }

    fun flush(
        maxRecords: Int = 100,
        maxBytes: Int = 262144, // 256 KiB
    ): DiagnosticBatchResult {
        val pid = projectId
        if (pid.isNullOrBlank()) {
            return DiagnosticBatchResult(success = false, error = "Not configured (missing projectId)")
        }

        val box = outbox ?: return DiagnosticBatchResult(success = false, error = "Outbox not initialized")

        if (isRateLimited) {
            return DiagnosticBatchResult(
                success = false,
                error = "Rate limited (Retry-After active)",
                retryAfterSeconds = rateLimitRemainingSeconds,
            )
        }

        val unacked = box.getUnackedRecords(limit = maxRecords)
        if (unacked.isEmpty()) {
            return DiagnosticBatchResult(success = true, flushedCount = 0)
        }

        val deviceId = try {
            deviceIdProvider?.invoke() ?: "unknown_device"
        } catch (_: Exception) {
            "unknown_device"
        }

        // Pack batch up to maxBytes
        val batchRecords = mutableListOf<DiagnosticRecord>()
        var currentBytes = 0
        for (r in unacked) {
            val jsonStr = r.toJson().toString()
            val recordBytes = jsonStr.toByteArray(Charsets.UTF_8).size
            if (batchRecords.isNotEmpty() && currentBytes + recordBytes > maxBytes) {
                break
            }
            batchRecords.add(r)
            currentBytes += recordBytes
        }

        if (batchRecords.isEmpty()) {
            return DiagnosticBatchResult(success = true, flushedCount = 0)
        }

        val batchArray = JSONArray()
        for (r in batchRecords) {
            batchArray.put(r.toJson())
        }
        val batchPayloadStr = batchArray.toString()
        val shaDigest = sha256Hex(batchPayloadStr.toByteArray(Charsets.UTF_8))
        val kinds = batchRecords.map { it.kind }.distinct()

        val timestamp = System.currentTimeMillis()
        val signature = try {
            NativeBridge.generateSignature(pid, timestamp)
        } catch (_: Throwable) {
            ""
        }

        try {
            // 1. Begin batch
            val beginUrl = routeUrl("/api/v1/telemetry/diagnostic-batch/begin")
            val beginConn = (URL(beginUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (signature.isNotEmpty()) {
                    setRequestProperty(DevGuardConstants.HDR_SIG, signature)
                    setRequestProperty(DevGuardConstants.HDR_TS, timestamp.toString())
                }
                if (!secret.isNullOrEmpty()) {
                    setRequestProperty(DevGuardConstants.HDR_API_KEY, secret)
                }
                setRequestProperty(DevGuardConstants.HDR_TUNNEL, "1")
            }

            val kindsArray = JSONArray()
            for (k in kinds) kindsArray.put(k)

            val beginBody = JSONObject().apply {
                put("projectId", pid)
                put("deviceId", deviceId)
                put("recordCount", batchRecords.size)
                put("sha256", shaDigest)
                put("kinds", kindsArray)
                put("byteSize", currentBytes)
            }

            beginConn.outputStream.use { it.write(beginBody.toString().toByteArray(Charsets.UTF_8)) }

            val beginCode = beginConn.responseCode
            val beginRespStr = (if (beginCode in 200..299) beginConn.inputStream else beginConn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""

            if (beginCode == 429) {
                applyRateLimit(beginConn, beginRespStr)
                return DiagnosticBatchResult(
                    success = false,
                    error = "Rate limit 429 on begin",
                    retryAfterSeconds = rateLimitRemainingSeconds,
                )
            }

            if (beginCode !in 200..299) {
                return DiagnosticBatchResult(
                    success = false,
                    error = "Begin returned HTTP $beginCode: $beginRespStr",
                )
            }

            val beginJson = JSONObject(beginRespStr)
            val batchId = beginJson.optString("batchId", "")
            val mode = beginJson.optString("mode", "inline")

            if (batchId.isEmpty()) {
                return DiagnosticBatchResult(
                    success = false,
                    error = "Missing batchId in begin response",
                )
            }

            // 2. Commit batch (mode == "inline")
            if (mode == "inline") {
                val commitUrl = routeUrl("/api/v1/telemetry/diagnostic-batch/commit")
                val commitConn = (URL(commitUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 20_000
                    readTimeout = 20_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    if (signature.isNotEmpty()) {
                        setRequestProperty(DevGuardConstants.HDR_SIG, signature)
                        setRequestProperty(DevGuardConstants.HDR_TS, timestamp.toString())
                    }
                    if (!secret.isNullOrEmpty()) {
                        setRequestProperty(DevGuardConstants.HDR_API_KEY, secret)
                    }
                    setRequestProperty(DevGuardConstants.HDR_TUNNEL, "1")
                }

                val clientRecordIdsArray = JSONArray()
                for (r in batchRecords) {
                    clientRecordIdsArray.put(r.clientRecordId)
                }

                val commitBody = JSONObject().apply {
                    put("projectId", pid)
                    put("deviceId", deviceId)
                    put("batchId", batchId)
                    put("clientRecordIds", clientRecordIdsArray)
                    put("records", batchArray)
                }

                commitConn.outputStream.use { it.write(commitBody.toString().toByteArray(Charsets.UTF_8)) }

                val commitCode = commitConn.responseCode
                val commitRespStr = (if (commitCode in 200..299) commitConn.inputStream else commitConn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""

                if (commitCode == 429) {
                    applyRateLimit(commitConn, commitRespStr)
                    return DiagnosticBatchResult(
                        success = false,
                        batchId = batchId,
                        error = "Rate limit 429 on commit",
                        retryAfterSeconds = rateLimitRemainingSeconds,
                    )
                }

                if (commitCode !in 200..299) {
                    return DiagnosticBatchResult(
                        success = false,
                        batchId = batchId,
                        error = "Commit returned HTTP $commitCode: $commitRespStr",
                    )
                }

                val commitJson = JSONObject(commitRespStr)
                val acceptedIdsJson = commitJson.optJSONArray("acceptedIds") ?: JSONArray()
                val acceptedIds = mutableListOf<String>()
                for (i in 0 until acceptedIdsJson.length()) {
                    acceptedIds.add(acceptedIdsJson.getString(i))
                }

                if (acceptedIds.isNotEmpty()) {
                    box.markAcked(acceptedIds, batchId = batchId)
                    box.purgeExpiredAcked(retentionHours = 48)
                }

                return DiagnosticBatchResult(
                    success = true,
                    batchId = batchId,
                    flushedCount = batchRecords.size,
                    ackedCount = acceptedIds.size,
                )
            }

            return DiagnosticBatchResult(
                success = true,
                batchId = batchId,
                flushedCount = batchRecords.size,
                ackedCount = 0,
            )
        } catch (e: Exception) {
            return DiagnosticBatchResult(
                success = false,
                error = e.message ?: e.toString(),
            )
        }
    }

    private fun applyRateLimit(connection: HttpURLConnection, responseBody: String) {
        var seconds = 60
        val retryHeader = connection.getHeaderField("Retry-After")
        if (!retryHeader.isNullOrBlank()) {
            val parsed = retryHeader.toIntOrNull()
            if (parsed != null && parsed > 0) {
                seconds = parsed
            }
        } else {
            try {
                val json = JSONObject(responseBody)
                val parsed = json.optInt("retryAfter", 0)
                if (parsed > 0) seconds = parsed
            } catch (_: Exception) {}
        }
        rateLimitUntilMs = System.currentTimeMillis() + (seconds * 1000L)
    }

    private fun routeUrl(endpointPath: String): String {
        val base = baseUrl.trimEnd('/')
        return if (base.endsWith("/devguard")) {
            base.replace(Regex("/devguard$"), endpointPath)
        } else {
            "$base$endpointPath"
        }
    }
}
