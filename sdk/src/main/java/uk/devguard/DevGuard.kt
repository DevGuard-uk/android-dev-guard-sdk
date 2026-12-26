package uk.devguard

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.content.Context
import android.os.Build
import uk.devguard.core.DevGuardConstants
import uk.devguard.core.NativeBridge
import uk.devguard.core.PolicyLock
import uk.devguard.core.StatusUrlResolver
import io.github.arsarsars1.crashreporter.PluginCrashReporter
import uk.devguard.crash.DevGuardCrashSink
import uk.devguard.models.DeviceMetadata
import uk.devguard.models.FailSafe
import uk.devguard.models.GuardResponse
import uk.devguard.models.LicenseStatus
import uk.devguard.services.CacheService
import uk.devguard.services.DeviceTokenService
import uk.devguard.services.GuardEnforcement
import uk.devguard.services.HardwareService
import uk.devguard.services.RemoteWipeService
import uk.devguard.services.RestClient
import uk.devguard.services.SecureStorageService
import uk.devguard.services.SyncPolicyService
import uk.devguard.services.UsageLogger
import uk.devguard.services.UserLogBuffer
import uk.devguard.services.WipeNonceGate
import uk.devguard.ui.DevGuardShield
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

object DevGuard {
    enum class FailSafe {
        OPEN, CLOSED,
    }

    private var application: Application? = null
    private var projectId: String? = null
    private var secret: String? = null
    private var statusUrl: String = NativeBridge.defaultStatusUrl()
    private var failSafe: FailSafe = FailSafe.OPEN

    private lateinit var storage: SecureStorageService
    private lateinit var cacheService: CacheService
    private lateinit var tokenService: DeviceTokenService
    private lateinit var usageLogger: UsageLogger
    private lateinit var userLogBuffer: UserLogBuffer
    private lateinit var syncPolicy: SyncPolicyService
    private lateinit var diagnosticOutbox: uk.devguard.services.DiagnosticOutbox
    private lateinit var diagnosticBatchService: uk.devguard.services.DiagnosticBatchService
    private var restClient: RestClient? = null

    /** Strong ref — keeps [DevGuardCrashSink] alive for the capture plugin. */
    private var crashSink: DevGuardCrashSink? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var heartbeatJob: Job? = null
    private var heartbeatPaused = false
    private var lifecycleCallbacksRegistered = false
    @Volatile private var previewModeLocked = false
    /** Epoch ms until which sync/heartbeat must defer after a 429 Retry-After. */
    @Volatile private var rateLimitUntilMs: Long = 0

    private val _currentResponse = MutableStateFlow<GuardResponse?>(null)
    val currentResponse: StateFlow<GuardResponse?> = _currentResponse.asStateFlow()

    private val _status = MutableStateFlow(LicenseStatus.PENDING)
    val status: StateFlow<LicenseStatus> = _status.asStateFlow()

    val isLocked: Boolean
        get() = _status.value == LicenseStatus.LOCKED || _status.value == LicenseStatus.EXPIRED

    @JvmStatic
    fun init(
        context: Application,
        projectId: String,
        secret: String,
        sdkKey: String? = null,
        failSafe: FailSafe = FailSafe.OPEN,
        statusUrl: String = NativeBridge.defaultStatusUrl(),
    ) {
        val authSecret = sdkKey?.takeIf { it.isNotBlank() } ?: secret
        this.application = context
        this.projectId = projectId
        this.secret = authSecret
        this.failSafe = failSafe
        val effectiveUrl = StatusUrlResolver.resolve(statusUrl)
        this.statusUrl = effectiveUrl

        storage = SecureStorageService(context)
        cacheService = CacheService(storage, projectId)
        tokenService = DeviceTokenService(storage)
        diagnosticOutbox = uk.devguard.services.DiagnosticOutbox(storage)
        usageLogger = UsageLogger(storage, diagnosticOutbox)
        userLogBuffer = UserLogBuffer(storage)
        syncPolicy = SyncPolicyService(storage)
        restClient = RestClient(effectiveUrl, authSecret)
        diagnosticBatchService = uk.devguard.services.DiagnosticBatchService(
            projectId = projectId,
            secret = authSecret,
            baseUrl = effectiveUrl,
            deviceIdProvider = { tokenService.getToken() ?: "" },
            outbox = diagnosticOutbox,
        )

        val sink = crashSink ?: DevGuardCrashSink(
            projectId = projectId,
            secret = authSecret,
            baseUrl = effectiveUrl,
            outbox = diagnosticOutbox,
        )
        sink.update(projectId = projectId, secret = authSecret, baseUrl = effectiveUrl, outbox = diagnosticOutbox)
        crashSink = sink
        PluginCrashReporter.configure(
            context = context,
            sink = sink,
            extrasProvider = extras@{
                val app = application ?: return@extras emptyMap()
                val hardware = HardwareService(
                    app,
                    storage,
                    tokenService,
                    usageLogger,
                    userLogBuffer,
                    _currentResponse.value,
                )
                crashExtras(hardware.collect().toPayloadMap())
            },
        )

        registerLifecycleCallbacks(context)
        scope.launch { backgroundInit() }
    }

    @JvmStatic
    fun attachShield(activity: Activity) {
        DevGuardShield.attach(activity)
    }

    /** Example/screenshot helper — injects a mock license response without calling the API. */
    @JvmStatic
    fun setPreviewResponse(response: GuardResponse) {
        previewModeLocked = true
        updateFromResponse(response)
    }

    /** Call before [init] when capturing README screenshots so sync does not overwrite mock UI. */
    @JvmStatic
    fun lockPreviewMode() {
        previewModeLocked = true
    }

    @JvmStatic
    fun setDeviceUser(
        username: String? = null,
        email: String? = null,
        phone: String? = null,
        customData: Map<String, Any?>? = null,
    ) {
        username?.let { storage.write(DevGuardConstants.USERNAME_KEY, it) }
            ?: storage.delete(DevGuardConstants.USERNAME_KEY)
        email?.let { storage.write(DevGuardConstants.EMAIL_KEY, it) }
            ?: storage.delete(DevGuardConstants.EMAIL_KEY)
        phone?.let { storage.write(DevGuardConstants.PHONE_KEY, it) }
            ?: storage.delete(DevGuardConstants.PHONE_KEY)
        customData?.let { storage.write(DevGuardConstants.CUSTOM_DATA_KEY, JSONObject(it).toString()) }
            ?: storage.delete(DevGuardConstants.CUSTOM_DATA_KEY)

        scope.launch { syncStatus(forceLogs = true) }
    }

    /**
     * Records a User Journey UI step. Never throws; empty [screen] is ignored.
     * Uploaded on heartbeat/verify only when `betaFeatures.userJourney` is true.
     */
    @JvmStatic
    @JvmOverloads
    fun setUserLog(
        screen: String,
        widget: String? = null,
        className: String? = null,
        action: String = "view",
        extras: Map<String, Any?>? = null,
    ) {
        if (!::userLogBuffer.isInitialized) return
        userLogBuffer.log(screen, widget, className, action, extras)
    }

    @JvmStatic
    suspend fun unlock(key: String): Boolean {
        val pid = projectId ?: return false
        val hashed = NativeBridge.hashSha256Hex(key)
        val ok = withContext(Dispatchers.IO) {
            restClient?.verifyAndUnlock(pid, hashed) == true
        }
        if (ok) syncStatus(force = true)
        return ok
    }

    @JvmStatic
    fun verify() {
        scope.launch { syncStatus(force = true) }
    }

    internal fun updateFromResponse(response: GuardResponse?) {
        val previous = _currentResponse.value
        _currentResponse.value = response
        _status.value = response?.status ?: LicenseStatus.PENDING
        handleBetaFeatures(previous, response)
        DevGuardShield.refreshAll()
    }

    private fun handleBetaFeatures(previous: GuardResponse?, response: GuardResponse?) {
        if (response == null) return
        if (response.status == LicenseStatus.WARNING &&
            response.betaFeatures["vibrateOnWarning"] == true &&
            previous?.status != LicenseStatus.WARNING
        ) {
            vibrateWarning()
        }
        val nonce = when (val wipeNonce = response.betaFeatures["wipeNonce"]) {
            is Number, is String -> WipeNonceGate.parse(wipeNonce)
            else -> response.wipeNonce
        }
        if (nonce != null && nonce > 0) {
            scope.launch { executeRemoteWipe(nonce) }
        }
    }

    private fun vibrateWarning() {
        val app = application ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = app.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = app.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(400)
                }
            }
        } catch (_: Exception) {
        }
    }

    internal suspend fun executeRemoteWipe(nonce: Long) {
        WipeNonceGate.runOnce(
            incoming = nonce,
            readLast = cacheService::getLastWipeNonce,
            saveLast = cacheService::setLastWipeNonce,
        ) {
            val box = if (::diagnosticOutbox.isInitialized) diagnosticOutbox else null
            RemoteWipeService(cacheService, usageLogger, userLogBuffer, storage, tokenService, box).execute()
        }
    }

    private suspend fun backgroundInit() {
        if (previewModeLocked) return
        val app = application ?: return
        val pid = projectId ?: return

        val hardware = HardwareService(app, storage, tokenService, usageLogger, userLogBuffer, _currentResponse.value)

        // rootPolicy default warn — defer lock vs warn to GuardEnforcement after cache/heartbeat.
        val compromisedEarly = hardware.isDeviceCompromised()

        val cached = withContext(Dispatchers.IO) { cacheService.getResponse() }
        val base = when {
            cached != null -> cached
            failSafe == FailSafe.CLOSED -> GuardResponse(
                status = LicenseStatus.PENDING,
                message = "Connecting to security server...",
            )
            else -> GuardResponse(status = LicenseStatus.ACTIVE)
        }
        val earlyMeta = DeviceMetadata(deviceId = "pending", isPhysicalDevice = true)
        updateFromResponse(GuardEnforcement.apply(base, earlyMeta, compromisedEarly))

        usageLogger.logEvent("app_open")
        syncStatus(trigger = "appLaunch")
        startHeartbeat()
    }

    private suspend fun syncStatus(
        force: Boolean = false,
        forceLogs: Boolean = false,
        trigger: String? = null,
    ) {
        if (previewModeLocked) return
        val app = application ?: return
        val pid = projectId ?: return
        val client = restClient ?: return

        if (System.currentTimeMillis() < rateLimitUntilMs) {
            android.util.Log.d("DevGuard", "Sync deferred (Retry-After backoff).")
            return
        }

        if (trigger == "foreground" || trigger == "background" || trigger == "appLaunch") {
            syncPolicy.refreshPowerState(app)
        }
        if (!force && !syncPolicy.shouldSync(_currentResponse.value, forceLogs, trigger)) {
            return
        }

        val hardware = HardwareService(app, storage, tokenService, usageLogger, userLogBuffer, _currentResponse.value)
        val metadata = withContext(Dispatchers.IO) { hardware.collect(forceLogs, trigger) }
        val compromised = hardware.isDeviceCompromised()

        val result = withContext(Dispatchers.IO) { client.fetchStatus(pid, metadata) }

        if (result.isSignatureMismatch) {
            PluginCrashReporter.report(
                error = IllegalStateException("Server response signature mismatch"),
                context = "syncStatus",
                crashType = "sdk_internal",
            )
            updateFromResponse(
                GuardResponse(
                    status = LicenseStatus.LOCKED,
                    title = "Security Alert",
                    message = "Server response could not be verified. Access restricted.",
                ),
            )
            return
        }

        val fresh = result.response
        if (fresh == null) {
            val retryAfter = result.retryAfterSeconds
            if (retryAfter != null && retryAfter >= 1) {
                val clamped = if (retryAfter > 60) 60 else retryAfter
                rateLimitUntilMs = System.currentTimeMillis() + clamped * 1000L
                android.util.Log.d("DevGuard", "Rate-limit backoff ${clamped}s (Retry-After).")
            }
            return
        }

        rateLimitUntilMs = 0

        handleRemoteCommand(fresh.remoteCommand)
        fresh.deviceToken?.let { tokenService.saveToken(it) }

        val enforced = GuardEnforcement.apply(fresh, metadata, compromised)
        updateFromResponse(enforced)
        withContext(Dispatchers.IO) { cacheService.saveResponse(enforced) }
        syncPolicy.recordSuccessfulSync()

        if (::diagnosticOutbox.isInitialized) {
            diagnosticOutbox.purgeExpiredAcked(48)
        }
        if (metadata.userLogs?.isNotEmpty() == true) {
            userLogBuffer.clearLogs()
        }

        restartHeartbeatIfNeeded(enforced)
    }

    private suspend fun handleRemoteCommand(command: String?) {
        if (command.isNullOrBlank() || command == "none") return
        when (command) {
            "syncLogs" -> {
                if (::diagnosticBatchService.isInitialized) {
                    withContext(Dispatchers.IO) {
                        diagnosticBatchService.flush()
                    }
                }
                syncStatus(force = true, forceLogs = true)
            }
            "clearLogs" -> {
                if (::diagnosticBatchService.isInitialized) {
                    withContext(Dispatchers.IO) {
                        diagnosticBatchService.flush()
                    }
                }
                if (::diagnosticOutbox.isInitialized) {
                    diagnosticOutbox.clearAckedOnly()
                }
                usageLogger.clearLogs()
                userLogBuffer.clearLogs()
            }
            "wipeCache" -> cacheService.clear()
            "revokeToken" -> tokenService.clearToken()
        }
    }

    @JvmStatic
    suspend fun flushDiagnosticOutbox(): uk.devguard.services.DiagnosticBatchResult {
        return withContext(Dispatchers.IO) {
            diagnosticBatchService.flush()
        }
    }

    @JvmStatic
    fun getDiagnosticOutbox(): uk.devguard.services.DiagnosticOutbox = diagnosticOutbox

    @JvmStatic
    fun getDiagnosticBatchService(): uk.devguard.services.DiagnosticBatchService = diagnosticBatchService

    private fun startHeartbeat() {
        if (heartbeatPaused) return
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (true) {
                val response = _currentResponse.value
                val fallbackMinutes = response?.lifecycleSync?.let {
                    ((it["fallbackIntervalHours"] as? Number)?.toInt() ?: 24) * 60
                } ?: (response?.pingInterval ?: 5)
                val jitter = response?.lifecycleSync?.let {
                    (it["jitterMaxMinutes"] as? Number)?.toInt() ?: 0
                } ?: 0
                val jitterOffset = if (jitter > 0) (System.currentTimeMillis() % jitter).toInt() else 0
                val intervalMinutes = (fallbackMinutes + jitterOffset).coerceAtLeast(1)
                delay(intervalMinutes * 60_000L)
                if (!heartbeatPaused) syncStatus(trigger = "heartbeat")
            }
        }
    }

    internal fun setHeartbeatPaused(paused: Boolean) {
        heartbeatPaused = paused
        if (paused) {
            heartbeatJob?.cancel()
            heartbeatJob = null
        } else if (heartbeatJob == null) {
            startHeartbeat()
        }
    }

    private fun restartHeartbeatIfNeeded(newResponse: GuardResponse) {
        val old = _currentResponse.value
        val changed = old?.pingInterval != newResponse.pingInterval ||
            old?.lifecycleSync != newResponse.lifecycleSync
        if (changed) startHeartbeat()
    }

    private fun registerLifecycleCallbacks(app: Application) {
        if (lifecycleCallbacksRegistered) return
        lifecycleCallbacksRegistered = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var activityCount = 0

            override fun onActivityResumed(activity: Activity) {
                activityCount++
                if (activityCount == 1) {
                    setHeartbeatPaused(false)
                    scope.launch { syncStatus(trigger = "foreground") }
                }
            }

            override fun onActivityPaused(activity: Activity) {
                activityCount--
                if (activityCount == 0) {
                    setHeartbeatPaused(true)
                    scope.launch { syncStatus(trigger = "background") }
                }
            }

            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                DevGuardShield.detach(a)
            }
        })
    }

    private fun sha256(input: String): String = NativeBridge.hashSha256Hex(input)

    /** Flatten hardware payload into string extras for CrashReport / sink upload. */
    private fun crashExtras(map: Map<String, Any?>): Map<String, String> {
        val extras = linkedMapOf<String, String>()
        for ((key, value) in map) {
            when (value) {
                is String -> extras[key] = value
                is Boolean -> extras[key] = if (value) "true" else "false"
                is Number -> extras[key] = value.toString()
            }
        }
        val version = extras["version"]
        if (version != null && extras["appVersion"] == null) {
            extras["appVersion"] = version
        }
        return extras
    }
}
