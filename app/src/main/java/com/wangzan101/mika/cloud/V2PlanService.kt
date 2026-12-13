package com.wangzan101.mika.cloud

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.task.TaskService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Visible lifetime of an existing, user-started task. No exported start path, persisted
 * Intent, task details in notifications or implied approval from an OS service restart. */
class V2PlanService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    private var task: String? = null

    private fun notice(id: String, paused: Boolean): Notification {
        val receiver = Intent(this, V2StopReceiver::class.java).setAction(V2StopReceiver.ACTION)
            .setData(Uri.parse("mika://plan/stop/" + id))
        val stop = PendingIntent.getBroadcast(this, 0, receiver, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val home = PendingIntent.getActivity(this, 0, TaskService.openAppIntent(this), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, TaskService.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(home).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentTitle(if (paused) "Mika 正在等待你" else "Mika 正在执行任务")
            .setContentText(if (paused) "已暂停操作并释放亮屏。点此查看进度。" else "可用灵动岛补充要求，或随时停止。")
            .addAction(Notification.Action.Builder(R.drawable.ic_notification, "停止", stop).build()).build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.data?.lastPathSegment
        if (id == null || !Regex("task_[0-9a-f]{32}").matches(id)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val plans = (application as MikaApp).cloud.plans
        TaskService.ensureChannels(this)
        startForeground(NOTICE, notice(id, false))
        watcher?.cancel()
        task?.let(::release)
        task = id
        watcher = scope.launch {
            plans.progress.map { state ->
                when {
                    state == null || state.taskId != id -> "DONE"
                    state.running -> "RUNNING"
                    state.held -> "HELD"
                    else -> "DONE"
                }
            }.distinctUntilChanged().collect { mode ->
                if (task != id) return@collect
                when (mode) {
                    "RUNNING" -> {
                        startForeground(NOTICE, notice(id, false))
                        keepAlive(this@V2PlanService, id, scope) {
                            val now = plans.progress.value
                            now?.taskId == id && now.running
                        }
                    }
                    "HELD" -> {
                        release(id)
                        startForeground(NOTICE, notice(id, true))
                    }
                    else -> {
                        release(id)
                        stopSelf(startId)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        task?.let(::release)
        scope.cancel()
        super.onDestroy()
    }

    internal companion object {
        private const val NOTICE = 7042
        private var owner: String? = null
        private var wake: PowerManager.WakeLock? = null
        private var renewal: Job? = null

        fun attach(app: Context, id: String) {
            app.startForegroundService(Intent(app, V2PlanService::class.java)
                .setData(Uri.parse("mika://plan/live/" + id)))
        }

        @Suppress("DEPRECATION")
        @Synchronized private fun keepAlive(context: Context, id: String, scope: CoroutineScope, running: () -> Boolean) {
            if (!running()) return
            owner?.let(::release)
            // DIM keeps this physical UI interactive, unlike a CPU-only partial lock.
            // No wake-up or unlock flags. Each lease expires if the renewal loop fails.
            val pm = context.getSystemService(PowerManager::class.java)
            val lock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "Mika:PlanSession")
            lock.setReferenceCounted(false)
            wake = lock
            owner = id
            renewal = scope.launch {
                while (renew(id, lock, running)) delay(60_000)
            }
        }

        @Synchronized private fun renew(id: String, lock: PowerManager.WakeLock, running: () -> Boolean): Boolean {
            if (owner != id || wake !== lock || !running()) return false
            lock.acquire(90_000L)
            Log.i("MikaPlanPower", "task_id=" + id + " running=true wake_held=" + lock.isHeld)
            return true
        }

        @Synchronized fun release(id: String) {
            if (owner != id) return
            renewal?.cancel()
            renewal = null
            val lock = wake
            if (lock != null && lock.isHeld) lock.release()
            Log.i("MikaPlanPower", "task_id=" + id + " running=false wake_held=" + (lock?.isHeld == true))
            wake = null
            owner = null
        }
    }
}
