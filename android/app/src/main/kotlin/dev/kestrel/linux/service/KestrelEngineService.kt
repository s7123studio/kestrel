package dev.kestrel.linux.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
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

        private val _runMode = MutableStateFlow(ServiceRunMode.STOPPED)
        val runMode: StateFlow<ServiceRunMode> = _runMode.asStateFlow()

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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = KestrelApp.instance
        when (intent?.action) {
            ACTION_STOP -> {
                _runMode.value = ServiceRunMode.STOPPED
                app.appScope.launch(Dispatchers.IO) {
                    runCatching { app.containerRuntime.stopDesktopProcesses() }
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_HEADLESS -> {
                _runMode.value = ServiceRunMode.HEADLESS_SERVER
                app.appScope.launch(Dispatchers.IO) {
                    runCatching {
                        app.containerRuntime.thawProcessTree()
                        app.containerRuntime.stopDesktopProcesses()
                    }
                }
                promoteForeground(getString(R.string.notif_headless_title), getString(R.string.notif_headless_sub))
            }
            ACTION_FREEZE -> {
                _runMode.value = ServiceRunMode.SMART_FROZEN
                app.appScope.launch(Dispatchers.IO) {
                    runCatching { app.containerRuntime.freezeProcessTree() }
                }
                promoteForeground(getString(R.string.notif_frozen_title), getString(R.string.notif_frozen_sub))
            }
            ACTION_THAW, ACTION_START_DESKTOP, null -> {
                _runMode.value = ServiceRunMode.DESKTOP_RUNNING
                app.appScope.launch(Dispatchers.IO) {
                    runCatching { app.containerRuntime.thawProcessTree() }
                }
                promoteForeground(getString(R.string.notif_desktop_title), getString(R.string.notif_desktop_sub))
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
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSmallIcon(R.drawable.ic_kestrel_mark)
            .setOngoing(true)
            .setContentIntent(openPending)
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
