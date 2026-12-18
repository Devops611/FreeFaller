package ai.freefall.android.brain

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AgentServiceState(
    val running: Boolean = false,
    val activeTask: String = "",
    val statusLine: String = ""
)

/**
 * Foreground `specialUse` service that keeps MobOperator's coworker loop alive
 * across app switches and exposes live `StateFlow` state.
 */
class AgentForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                releaseWakeLock()
                _state.value = AgentServiceState(running = false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val task = intent?.getStringExtra(EXTRA_TASK).orEmpty()
                val status = intent?.getStringExtra(EXTRA_STATUS).orEmpty().ifBlank { "Running coworker task..." }
                _state.value = AgentServiceState(running = true, activeTask = task, statusLine = status)
                acquireWakeLock()
                promoteForeground(status)
                return START_NOT_STICKY
            }
        }
    }

    private fun acquireWakeLock() {
        runCatching {
            val wl = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "moboperator:agent_task")
                ?.apply { setReferenceCounted(false) }
                ?.also { wakeLock = it }
            if (wl != null && !wl.isHeld) {
                wl.acquire(10 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    private fun promoteForeground(status: String) {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "MobOperator Coworker", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("MobOperator Coworker Active")
            .setContentText(status.take(80))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        _state.value = AgentServiceState(running = false)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "moboperator_agent"
        private const val NOTIF_ID = 1002
        private const val ACTION_START = "ai.freefall.android.action.START_AGENT"
        private const val ACTION_STOP = "ai.freefall.android.action.STOP_AGENT"
        private const val EXTRA_TASK = "task"
        private const val EXTRA_STATUS = "status"

        private val _state = MutableStateFlow(AgentServiceState())
        val state: StateFlow<AgentServiceState> = _state.asStateFlow()

        fun start(context: Context, task: String, status: String = "Running coworker task...") {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TASK, task)
                putExtra(EXTRA_STATUS, status)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun updateStatus(status: String) {
            val cur = _state.value
            if (cur.running) {
                _state.value = cur.copy(statusLine = status)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
