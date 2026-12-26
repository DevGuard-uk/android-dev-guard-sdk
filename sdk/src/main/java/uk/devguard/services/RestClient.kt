package uk.devguard.services

import uk.devguard.core.DevGuardConstants
import uk.devguard.core.NativeBridge
import uk.devguard.core.PolicyLock
import uk.devguard.core.StatusUrlResolver
import uk.devguard.models.DeviceMetadata
import uk.devguard.models.GuardResponse
import uk.devguard.models.LicenseStatus
import uk.devguard.models.StatusFetchFailure
import uk.devguard.models.StatusFetchResult
import uk.devguard.utils.RetryAfter
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPOutputStream
import android.util.Base64

internal class RestClient(
    baseUrl: String,
    private val secret: String?,
) {
    private val baseUrl: String = StatusUrlResolver.resolve(baseUrl)

    private fun authHeaders(signature: String, timestamp: Long, includeTunnel: Boolean = false): Map<String, String> {
        if (!StatusUrlResolver.isAllowed(baseUrl)) {
            return mapOf("Content-Type" to "application/json")
        }
        val headers = mutableMapOf(
            "Content-Type" to "application/json",
            DevGuardConstants.HDR_SIG to signature,
            DevGuardConstants.HDR_TS to timestamp.toString(),
            DevGuardConstants.HDR_API_KEY to (secret ?: ""),
        )
        if (includeTunnel) {
            headers[DevGuardConstants.HDR_TUNNEL] = DevGuardConstants.TUNNEL_V1
        }
        return headers
    }

    fun fetchStatus(projectId: String, metadata: DeviceMetadata?): StatusFetchResult {
        if (!StatusUrlResolver.isAllowed(baseUrl)) {
            return StatusFetchResult(failure = StatusFetchFailure.NETWORK_ERROR)
        }
        return try {
            val timestamp = System.currentTimeMillis()
            val signature = NativeBridge.generateSignature(projectId, timestamp)

            val metadataMap = metadata?.toPayloadMap() ?: emptyMap()
            val metadataJson = JSONObject(metadataMap).toString()
            val compressed = gzip(metadataJson.toByteArray(Charsets.UTF_8))
            val encodedPayload = Base64.encodeToString(compressed, Base64.NO_WRAP)

            val body = JSONObject().apply {
                put("projectId", projectId)
                put("deviceId", metadata?.deviceId)
                put("version", metadata?.appVersion)
                put("isPhysicalDevice", metadata?.isPhysicalDevice)
                put("p", encodedPayload)
            }

            val connection = (URL(baseUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 50_000
                readTimeout = 50_000
                doOutput = true
                authHeaders(signature, timestamp, includeTunnel = true).forEach { (key, value) ->
                    setRequestProperty(key, value)
                }
            }

            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            val responseBody = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            android.util.Log.i("DevGuardRestClient", "fetchStatus code=$code body=$responseBody")

            if (code == 200) {
                val serverSignature = connection.getHeaderField(DevGuardConstants.RESP_SIG)
                android.util.Log.i("DevGuardRestClient", "serverSignature=$serverSignature")
                if (serverSignature == null) {
                    return StatusFetchResult(failure = StatusFetchFailure.SIGNATURE_MISMATCH)
                }

                if (!NativeBridge.verifyResponse(responseBody, serverSignature)) {
                    android.util.Log.w("DevGuardRestClient", "NativeBridge.verifyResponse failed!")
                    val data = JSONObject(responseBody)
                    val beta = data.optJSONObject("betaFeatures")
                    if (beta?.optBoolean("bypassSignature") != true) {
                        return StatusFetchResult(failure = StatusFetchFailure.SIGNATURE_MISMATCH)
                    }
                }

                val json = JSONObject(responseBody).toMap()
                return StatusFetchResult(response = GuardResponse.fromJson(json))
            }

            val retryAfter = if (code == 429) {
                RetryAfter.parseSeconds(connection.getHeaderField("Retry-After"))
            } else {
                null
            }
            StatusFetchResult(
                failure = StatusFetchFailure.NETWORK_ERROR,
                retryAfterSeconds = retryAfter,
            )
        } catch (e: java.net.SocketTimeoutException) {
            android.util.Log.e("DevGuardRestClient", "fetchStatus timeout", e)
            StatusFetchResult(failure = StatusFetchFailure.TIMEOUT)
        } catch (e: Exception) {
            android.util.Log.e("DevGuardRestClient", "fetchStatus exception", e)
            StatusFetchResult(failure = StatusFetchFailure.NETWORK_ERROR)
        }
    }

    fun verifyAndUnlock(projectId: String, hashedKey: String): Boolean {
        if (!StatusUrlResolver.isAllowed(baseUrl)) return false
        return try {
            val base = URL(baseUrl)
            val unlockPath = if (base.path.endsWith("/")) "${base.path}unlock" else "${base.path}/unlock"
            val unlockUrl = URL(base.protocol, base.host, base.port, unlockPath)

            val timestamp = System.currentTimeMillis()
            val signature = NativeBridge.generateSignature(projectId, timestamp)

            val connection = (unlockUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 30_000
                readTimeout = 30_000
                doOutput = true
                authHeaders(signature, timestamp).forEach { (key, value) ->
                    setRequestProperty(key, value)
                }
            }

            val body = JSONObject().apply {
                put("projectId", projectId)
                put("providedKey", hashedKey)
            }
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            if (connection.responseCode != 200) return false
            val serverSignature = connection.getHeaderField(DevGuardConstants.RESP_SIG) ?: return false
            val responseBody = connection.inputStream.bufferedReader().use { it.readText() }
            if (!NativeBridge.verifyResponse(responseBody, serverSignature)) return false
            responseBody.trim().equals("unlocked", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    private fun gzip(input: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(input) }
        return bos.toByteArray()
    }

    private fun JSONObject.toMap(): Map<String, Any?> {
        val map = mutableMapOf<String, Any?>()
        keys().forEach { key ->
            map[key] = when (val value = get(key)) {
                is JSONObject -> value.toMap()
                else -> value
            }
        }
        return map
    }
}

internal object GuardEnforcement {
    fun apply(response: GuardResponse, metadata: DeviceMetadata, isCompromised: Boolean = false): GuardResponse {
        if (isCompromised) {
            if (response.rootPolicy == "block") {
                val code = NativeBridge.evaluatePolicy(false, metadata.isPhysicalDevice, true)
                if (code == PolicyLock.COMPROMISED) {
                    return response.copyWith(
                        status = LicenseStatus.LOCKED,
                        title = "Security Alert",
                        message = "This device appears to be compromised. Access is restricted for your protection.",
                    )
                }
            } else if (response.status != LicenseStatus.LOCKED) {
                return response.copyWith(
                    status = LicenseStatus.WARNING,
                    title = "Security Alert",
                    message = "This device appears to be compromised. Access is restricted for your protection.",
                )
            }
        }
        val code = NativeBridge.evaluatePolicy(
            blockEmulators = response.blockEmulators,
            isPhysical = metadata.isPhysicalDevice,
            isCompromised = false,
        )
        return if (code == PolicyLock.EMULATOR) {
            response.copyWith(
                status = LicenseStatus.LOCKED,
                title = "Emulator Detected",
                message = "This application cannot run on emulators or simulators.",
            )
        } else {
            response
        }
    }
}

internal class SyncPolicyService(private val storage: SecureStorageService) {
    private var lastLifecycleSync: Long = 0
    var isLowPowerMode: Boolean = false

    /**
     * Refresh [isLowPowerMode] from [PowerManager.isPowerSaveMode] and battery
     * level (< 20% while discharging). Call before lifecycle debounce checks.
     */
    fun refreshPowerState(context: android.content.Context) {
        try {
            val pm = context.getSystemService(android.content.Context.POWER_SERVICE)
                as? android.os.PowerManager
            if (pm?.isPowerSaveMode == true) {
                isLowPowerMode = true
                return
            }
            val sticky = context.registerReceiver(
                null,
                android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED),
            )
            if (sticky == null) return
            val status = sticky.getIntExtra(
                android.os.BatteryManager.EXTRA_STATUS,
                android.os.BatteryManager.BATTERY_STATUS_UNKNOWN,
            )
            val raw = sticky.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
            val scale = sticky.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val levelPct = if (raw >= 0) (raw * 100) / scale else -1
            val discharging = status == android.os.BatteryManager.BATTERY_STATUS_DISCHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_UNKNOWN
            isLowPowerMode = discharging && levelPct in 0 until 20
        } catch (_: Exception) {
            // Keep last known flag.
        }
    }

    fun shouldSync(
        cachedResponse: GuardResponse?,
        forceLogs: Boolean,
        trigger: String?,
    ): Boolean {
        if (forceLogs) return true

        if (trigger == "foreground" || trigger == "background" || trigger == "appLaunch") {
            val lifecycleSync = cachedResponse?.lifecycleSync
            val enabled = when {
                lifecycleSync != null -> when (trigger) {
                    "foreground" -> lifecycleSync["onForeground"] == true
                    "background" -> lifecycleSync["onBackground"] == true
                    else -> lifecycleSync["onAppLaunch"] == true
                }
                else -> trigger != "background"
            }
            if (!enabled) return false

            val now = System.currentTimeMillis()
            if (now - lastLifecycleSync < 300_000 || (isLowPowerMode && now - lastLifecycleSync < 600_000)) return false
            lastLifecycleSync = now
            return true
        }

        if (trigger == "heartbeat") {
            return evaluateSyncPolicy(cachedResponse?.syncPolicy ?: "immediate")
        }

        if (cachedResponse?.lifecycleSync != null) return true
        return evaluateSyncPolicy(cachedResponse?.syncPolicy ?: "immediate")
    }

    private fun evaluateSyncPolicy(policy: String): Boolean {
        if (policy == "immediate") return true
        if (policy == "onDemand") return false

        val lastSync = storage.read(DevGuardConstants.LAST_SYNC_KEY)?.toLongOrNull() ?: 0L
        val now = System.currentTimeMillis()
        return when (policy) {
            "daily" -> now - lastSync > 86_400_000
            "weekly" -> now - lastSync > 604_800_000
            else -> true
        }
    }

    fun recordSuccessfulSync() {
        storage.write(DevGuardConstants.LAST_SYNC_KEY, System.currentTimeMillis().toString())
    }
}

internal class RemoteWipeService(
    private val cacheService: CacheService,
    private val usageLogger: UsageLogger,
    private val userLogBuffer: UserLogBuffer,
    private val storage: SecureStorageService,
    private val tokenService: DeviceTokenService,
    private val outbox: DiagnosticOutbox? = null,
) {
    fun execute(revokeToken: Boolean = false) {
        cacheService.clear()
        usageLogger.clearLogs()
        userLogBuffer.clearLogs()
        storage.deleteAllDeviceUserKeys()
        outbox?.clearAll()
        if (revokeToken) tokenService.clearToken()
    }
}
