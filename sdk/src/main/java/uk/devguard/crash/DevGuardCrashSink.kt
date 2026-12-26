package uk.devguard.crash

import io.github.arsarsars1.crashreporter.AnrInfo
import io.github.arsarsars1.crashreporter.Breadcrumb
import io.github.arsarsars1.crashreporter.CrashReport
import io.github.arsarsars1.crashreporter.CrashSink
import io.github.arsarsars1.crashreporter.SignalInfo
import uk.devguard.SdkIdentity
import uk.devguard.core.DevGuardConstants
import uk.devguard.core.NativeBridge
import uk.devguard.core.StatusUrlResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * DevGuard transport for capture-only [io.github.arsarsars1.crashreporter.PluginCrashReporter]:
 * remaps schema-v2 [CrashReport] → Admin `/api/v1/telemetry/plugin-crash` body,
 * injects `projectId`, and HMAC-signs the POST.
 */
internal class DevGuardCrashSink(
    projectId: String,
    secret: String,
    baseUrl: String,
    private var outbox: uk.devguard.services.DiagnosticOutbox? = null,
) : CrashSink {
    private val lock = Any()
    private var projectId: String = projectId
    private var secret: String = secret
    private var baseUrl: String = baseUrl

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun update(
        projectId: String,
        secret: String,
        baseUrl: String,
        outbox: uk.devguard.services.DiagnosticOutbox? = null,
    ) {
        synchronized(lock) {
            this.projectId = projectId
            this.secret = secret
            this.baseUrl = baseUrl
            if (outbox != null) {
                this.outbox = outbox
            }
        }
    }

    fun setOutbox(outbox: uk.devguard.services.DiagnosticOutbox?) {
        synchronized(lock) {
            this.outbox = outbox
        }
    }

    override fun didCapture(report: CrashReport) {
        val pid: String
        val apiKey: String
        val urlBase: String
        val currentOutbox: uk.devguard.services.DiagnosticOutbox?
        synchronized(lock) {
            pid = projectId
            apiKey = secret
            urlBase = baseUrl
            currentOutbox = outbox
        }

        scope.launch {
            try {
                val deviceId = report.tags["deviceId"].orEmpty()
                val clientRecordId = uk.devguard.services.DiagnosticOutbox.generateRecordId()

                val body = JSONObject().apply {
                    put("clientRecordId", clientRecordId)
                    put("projectId", pid)
                    put("deviceId", deviceId)
                    put("errorMessage", report.detail)
                    put("errorName", report.title)
                    put("crashType", mapCrashType(report))
                    put("isFatal", report.severity == CrashReport.SEV_FATAL)
                    put("sdkRuntime", report.tags["sdkRuntime"] ?: SdkIdentity.SDK_RUNTIME)
                    put("sdkVersion", report.tags["sdkVersion"] ?: SdkIdentity.SDK_VERSION)
                    put("hostPlatform", report.tags["hostPlatform"] ?: report.env.os.ifBlank { "android" })
                    put("hostPlatformVersion", report.env.osVer)
                    put("occurredAt", report.timestamp.toString())
                    report.frames?.let { put("stackTrace", it) }
                    val appVersion = report.tags["appVersion"] ?: report.tags["version"]
                    if (appVersion != null) put("appVersion", appVersion)
                    buildClientMeta(report)?.let { put("clientMeta", it) }
                }

                // Buffer crash / ANR into outbox first
                try {
                    currentOutbox?.enqueue("crash", body, clientRecordId)
                } catch (_: Exception) {}

                if (!StatusUrlResolver.isAllowed(urlBase)) return@launch
                if (deviceId.isBlank()) return@launch

                val timestamp = System.currentTimeMillis()
                val signature = try {
                    NativeBridge.generateSignature(pid, timestamp)
                } catch (_: Throwable) {
                    ""
                }

                val connection = (URL(telemetryUrl(urlBase)).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    if (signature.isNotEmpty()) {
                        setRequestProperty(DevGuardConstants.HDR_SIG, signature)
                        setRequestProperty(DevGuardConstants.HDR_TS, timestamp.toString())
                    }
                    if (apiKey.isNotEmpty()) {
                        setRequestProperty(DevGuardConstants.HDR_API_KEY, apiKey)
                    }
                }
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                if (code in 200..299) {
                    try {
                        currentOutbox?.markAcked(listOf(clientRecordId))
                        currentOutbox?.purgeExpiredAcked(48)
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {
                // Never block app flows on crash telemetry.
            }
        }
    }

    private fun telemetryUrl(baseUrl: String): String {
        val base = baseUrl.trimEnd('/')
        return if (base.endsWith("/devguard")) {
            base.replace(Regex("/devguard$"), "/api/v1/telemetry/plugin-crash")
        } else {
            "$base/api/v1/telemetry/plugin-crash"
        }
    }

    companion object {
        /** Capture `kind` → Admin `crashType` (existing VALID_CRASH_TYPES). */
        fun mapCrashType(report: CrashReport): String {
            return when (report.kind) {
                CrashReport.KIND_MANUAL ->
                    report.tags["legacyType"]?.takeIf { it.isNotBlank() } ?: "sdk_internal"
                CrashReport.KIND_UNCAUGHT,
                CrashReport.KIND_SIGNAL,
                CrashReport.KIND_ANR,
                -> "native_crash"
                else -> report.tags["legacyType"]?.takeIf { it.isNotBlank() } ?: "sdk_internal"
            }
        }

        fun buildClientMeta(report: CrashReport): JSONObject? {
            val meta = JSONObject()
            report.where?.let { meta.put("context", it) }
            if (report.crumbs.isNotEmpty()) {
                meta.put("breadcrumbs", crumbsToJson(report.crumbs))
            }
            report.signal?.let { meta.put("signal", signalToJson(it)) }
            report.anr?.let { meta.put("anr", anrToJson(it)) }
            return if (meta.length() == 0) null else meta
        }

        private fun crumbsToJson(crumbs: List<Breadcrumb>): JSONArray {
            val arr = JSONArray()
            for (c in crumbs) {
                val data = JSONObject()
                for ((k, v) in c.data) data.put(k, v)
                arr.put(
                    JSONObject()
                        .put("ts", c.timestamp.toString())
                        .put("cat", c.category)
                        .put("msg", c.message)
                        .put("data", data),
                )
            }
            return arr
        }

        private fun signalToJson(sig: SignalInfo): JSONObject {
            val json = JSONObject().put("num", sig.number).put("name", sig.name)
            sig.code?.let { json.put("code", it) }
            return json
        }

        private fun anrToJson(anr: AnrInfo): JSONObject {
            val json = JSONObject()
            anr.reason?.let { json.put("reason", it) }
            anr.importance?.let { json.put("importance", it) }
            anr.description?.let { json.put("description", it) }
            return json
        }
    }
}
