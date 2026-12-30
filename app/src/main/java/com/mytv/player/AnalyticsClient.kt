package com.mytv.player

import android.app.Activity
import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object AnalyticsClient {

    // TODO: 替换为你绑定到 Cloudflare Worker 的自定义域名和密钥
    private const val ENDPOINT = "https://stats.birdstudy.dpdns.org/api/collect"
    private const val APP_ID = "shellplayer"
    private const val APP_KEY = "shellplayer_Esun@1sh"

    // 报错统计预留总开关（当前按需求保持关闭，不发送任何报错数据）
    private const val ERROR_REPORTING_ENABLED = false

    private const val HEARTBEAT_INTERVAL_MS = 15L * 60L * 1000L // 15 分钟
    private const val MIN_FINAL_REPORT_GAP_MS = 10_000L

    private const val PREFS_NAME = "shell_analytics"
    private const val KEY_INSTALL_ID = "install_id"
    private const val KEY_ENABLED = "analytics_enabled"
    private const val KEY_LAST_SYNC_DATE = "last_sync_date"
    private const val KEY_LAST_SYNC_VER = "last_sync_ver"

    private val initialized = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ShellAnalytics").apply { isDaemon = true }
    }

    private lateinit var appContext: Context
    private var startedActivityCount = 0
    private var activeSessionId: String? = null
    private var sessionStartElapsedMs: Long = 0L
    private var lastSentElapsedMs: Long = 0L

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (startedActivityCount > 0 && isEnabled(appContext)) {
                sendSessionUpdate(isFinal = false)
                mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    fun init(application: Application) {
        appContext = application.applicationContext
        if (!initialized.compareAndSet(false, true)) return

        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                val wasBackground = startedActivityCount == 0
                startedActivityCount++
                if (wasBackground) {
                    onEnterForeground()
                }
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                if (startedActivityCount == 0) {
                    onEnterBackground()
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!::appContext.isInitialized) {
            appContext = context.applicationContext
        }
        if (!enabled) {
            mainHandler.removeCallbacks(heartbeatRunnable)
            activeSessionId = null
        } else if (startedActivityCount > 0 && activeSessionId == null) {
            onEnterForeground()
        }
    }

    /**
     * 预留报错上报接口（ERROR_REPORTING_ENABLED = false 时直接静默忽略）
     */
    fun reportError(errorCode: String, stage: String = "", extra: Map<String, Any> = emptyMap()) {
        if (!ERROR_REPORTING_ENABLED || !::appContext.isInitialized || !isEnabled(appContext)) return
        if (errorCode.isBlank()) return
        val eventProps = JSONObject().apply {
            if (stage.isNotBlank()) put("stage", stage)
            extra.forEach { (k, v) -> put(k, v) }
        }
        dispatchPayload(
            eventId = "err_${UUID.randomUUID()}",
            eventName = "app_error",
            durationSec = 0L,
            errorCode = errorCode.take(64),
            syncDevice = false,
            eventProps = eventProps,
            syncDateMarker = null
        )
    }

    private fun getOrCreateInstallId(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_INSTALL_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        p.edit().putString(KEY_INSTALL_ID, created).apply()
        return created
    }

    private fun todayUtc8(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT+8")
        return fmt.format(Date())
    }

    private fun isTelevision(context: Context): Boolean {
        val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    private fun onEnterForeground() {
        if (!isEnabled(appContext)) return
        val now = SystemClock.elapsedRealtime()
        activeSessionId = UUID.randomUUID().toString()
        sessionStartElapsedMs = now
        lastSentElapsedMs = 0L
        sendSessionUpdate(isFinal = false)
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
    }

    private fun onEnterBackground() {
        mainHandler.removeCallbacks(heartbeatRunnable)
        val sid = activeSessionId
        if (sid != null && isEnabled(appContext)) {
            val now = SystemClock.elapsedRealtime()
            if (lastSentElapsedMs == 0L || now - lastSentElapsedMs >= MIN_FINAL_REPORT_GAP_MS) {
                sendSessionUpdate(isFinal = true)
            }
        }
        activeSessionId = null
    }

    private fun sendSessionUpdate(isFinal: Boolean) {
        val sid = activeSessionId ?: return
        val now = SystemClock.elapsedRealtime()
        val elapsedSec = ((now - sessionStartElapsedMs) / 1000L).coerceAtLeast(0L)
        lastSentElapsedMs = now

        val today = todayUtc8()
        val p = prefs(appContext)
        val needDeviceSync = !isFinal && (
            p.getString(KEY_LAST_SYNC_DATE, "") != today ||
                p.getString(KEY_LAST_SYNC_VER, "") != BuildConfig.VERSION_NAME
            )

        dispatchPayload(
            eventId = sid,
            eventName = "app_session",
            durationSec = elapsedSec,
            errorCode = "",
            syncDevice = needDeviceSync,
            eventProps = JSONObject(),
            syncDateMarker = if (needDeviceSync) today else null
        )
    }

    private fun dispatchPayload(
        eventId: String,
        eventName: String,
        durationSec: Long,
        errorCode: String,
        syncDevice: Boolean,
        eventProps: JSONObject,
        syncDateMarker: String?
    ) {
        if (ENDPOINT.contains("yourdomain.com") || APP_KEY == "replace-with-your-app-key") return
        val ctx = appContext
        val installId = getOrCreateInstallId(ctx)
        val appVer = BuildConfig.VERSION_NAME
        val payload = JSONObject().apply {
            put("install_id", installId)
            put("app_version", appVer)
            put("event_id", eventId)
            put("event_name", eventName)
            put("duration_sec", durationSec)
            put("sync_device", syncDevice)
            if (errorCode.isNotBlank()) put("error_code", errorCode)
            if (eventProps.length() > 0) put("event_props", eventProps)
            if (syncDevice) {
                put("platform", if (isTelevision(ctx)) "android_tv" else "android")
                put("os", "Android ${Build.VERSION.RELEASE}(${Build.VERSION.SDK_INT})")
                put("device", "${Build.BRAND} ${Build.MODEL}".trim())
                put("lang", if (I18n.isChinese()) "zh" else "en")
                put("device_props", JSONObject().apply {
                    put("heap_mb", CacheConfigHelper.memoryPreset().maxHeapMb)
                })
            }
        }.toString()

        ioExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("X-App-Id", APP_ID)
                    setRequestProperty("X-App-Key", APP_KEY)
                }
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code in 200..299 && syncDateMarker != null) {
                    prefs(ctx).edit()
                        .putString(KEY_LAST_SYNC_DATE, syncDateMarker)
                        .putString(KEY_LAST_SYNC_VER, appVer)
                        .apply()
                }
            } catch (_: Throwable) {
                // 静默丢弃，绝不影响播放与界面响应
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }
}
