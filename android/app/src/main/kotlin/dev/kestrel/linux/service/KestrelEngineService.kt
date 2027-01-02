package dev.kestrel.linux.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import dev.kestrel.linux.KestrelApp
import dev.kestrel.linux.MainActivity
import dev.kestrel.linux.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class ServiceRunMode {
    STOPPED,
    DESKTOP_RUNNING,
    HEADLESS_SERVER,
    SMART_FROZEN,
}

class KestrelEngineService : Service() {
    companion object {
        const val CHANNEL_ID = "kestrel_engine_status"
        const val NOTIF_ID = 1042

        const val ACTION_START_DESKTOP = "dev.kestrel.linux.action.START_DESKTOP"
        const val ACTION_START_HEADLESS = "dev.kestrel.linux.action.START_HEADLESS"
        const val ACTION_FREEZE = "dev.kestrel.linux.action.FREEZE"
        const val ACTION_THAW = "dev.kestrel.linux.action.THAW"
        const val ACTION_STOP = "dev.kestrel.linux.action.STOP"
        const val ACTION_TOGGLE_KEEP_ALIVE = "dev.kestrel.linux.action.TOGGLE_KEEP_ALIVE"
        const val ACTION_SYNC_KEEP_ALIVE = "dev.kestrel.linux.action.SYNC_KEEP_ALIVE"

        private val _runMode = MutableStateFlow(ServiceRunMode.STOPPED)
        val runMode: StateFlow<ServiceRunMode> = _runMode.asStateFlow()

        private val _keepAliveActive = MutableStateFlow(false)
        val keepAliveActive: StateFlow<Boolean> = _keepAliveActive.asStateFlow()

        fun dispatch(context: Context, action: String) {
            val intent = Intent(context, KestrelEngineService::class.java).apply {
                this.action = action
            }
            if (action == ACTION_STOP) {
                context.startService(intent)
            } else {
                context.startForegroundService(intent)
            }
        }
    }

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
    }

    private fun updateWakeLocks(shouldHold: Boolean) {
        if (shouldHold) {
            runCatching {
                if (cpuWakeLock == null) {
                    val pm = getSystemService(PowerManager::class.java)
                    cpuWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kestrel:KeepAliveCpu")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (cpuWakeLock?.isHeld == false) {
                    cpuWakeLock?.acquire()
                }
            }
            runCatching {
                if (wifiLock == null) {
                    val wm = applicationContext.getSystemService(WifiManager::class.java)
                    wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Kestrel:KeepAliveWifi")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (wifiLock?.isHeld == false) {
                    wifiLock?.acquire()
                }
            }
            _keepAliveActive.value = true
        } else {
            releaseLocks()
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release()
        }
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        _keepAliveActive.value = false
    }

    private fun refreshCurrentNotification() {
        val (title, baseSub) = when (_runMode.value) {
            ServiceRunMode.HEADLESS_SERVER ->
                getString(R.string.notif_headless_title) to getString(R.string.notif_headless_sub)
            ServiceRunMode.SMART_FROZEN ->
                getString(R.string.notif_frozen_title) to getString(R.string.notif_frozen_sub)
            else ->
                getString(R.string.notif_desktop_title) to getString(R.string.notif_desktop_sub)
        }
        val sub = if (_keepAliveActive.value) "$baseSub · 挂机保活中（防息屏休眠）" else baseSub
        promoteForeground(title, sub)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = KestrelApp.instance
        when (intent?.action) {
            ACTION_STOP -> {
                _runMode.value = ServiceRunMode.STOPPED
                releaseLocks()
                app.appScope.launch(Dispatchers.IO) {
                    runCatching { app.containerRuntime.stopDesktopProcesses() }
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_HEADLESS -> {
                _runMode.value = ServiceRunMode.HEADLESS_SERVER
                app.prefs.backgroundKeepAlive = true
                updateWakeLocks(true)
                app.appScope.launch(Dispatchers.IO) {
                    runCatching {
                        app.containerRuntime.thawProcessTree()
                        app.containerRuntime.stopDesktopProcesses()
                    }
                }
                refreshCurrentNotification()
            }
            ACTION_FREEZE -> {
                _runMode.value = ServiceRunMode.SMART_FROZEN
                releaseLocks()
                app.appScope.launch(Dispatchers.IO) {
                    runCatching { app.containerRuntime.freezeProcessTree() }
                }
                refreshCurrentNotification()
            }
            ACTION_TOGGLE_KEEP_ALIVE -> {
                val next = !app.prefs.backgroundKeepAlive
                app.prefs.backgroundKeepAlive = next
                if (_runMode.value == ServiceRunMode.STOPPED) {
                    _runMode.value = ServiceRunMode.DESKTOP_RUNNING
                }
                updateWakeLocks(next && _runMode.value != ServiceRunMode.SMART_FROZEN)
                refreshCurrentNotification()
            }
            ACTION_SYNC_KEEP_ALIVE -> {
                if (_runMode.value == ServiceRunMode.STOPPED) {
                    _runMode.value = ServiceRunMode.DESKTOP_RUNNING
                }
                updateWakeLocks(app.prefs.backgroundKeepAlive && _runMode.value != ServiceRunMode.SMART_FROZEN)
                refreshCurrentNotification()
            }
            ACTION_THAW, ACTION_START_DESKTOP, null -> {
                _runMode.value = ServiceRunMode.DESKTOP_RUNNING
                updateWakeLocks(app.prefs.backgroundKeepAlive)
                app.appScope.launch(Dispatchers.IO) {
                    runCatching { app.containerRuntime.thawProcessTree() }
                }
                refreshCurrentNotification()
            }
        }
        return START_STICKY
    }

    private fun promoteForeground(title: String, subtitle: String) {
        startForeground(NOTIF_ID, buildNotification(title, subtitle), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val openPending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopPending = PendingIntent.getService(
            this,
            1,
            Intent(this, KestrelEngineService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val freezePending = PendingIntent.getService(
            this,
            2,
            Intent(this, KestrelEngineService::class.java).apply {
                action = if (_runMode.value == ServiceRunMode.SMART_FROZEN) ACTION_THAW else ACTION_FREEZE
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val keepAlivePending = PendingIntent.getService(
            this,
            3,
            Intent(this, KestrelEngineService::class.java).apply {
                action = ACTION_TOGGLE_KEEP_ALIVE
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSmallIcon(R.drawable.ic_kestrel_mark)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (_keepAliveActive.value) "关保活" else "开保活",
                    keepAlivePending,
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (_runMode.value == ServiceRunMode.SMART_FROZEN) {
                        getString(R.string.notif_action_thaw)
                    } else {
                        getString(R.string.notif_action_freeze)
                    },
                    freezePending,
                ).build(),
            )
            .addAction(Notification.Action.Builder(null, getString(R.string.notif_action_stop), stopPending).build())
            .build()
    }
}
