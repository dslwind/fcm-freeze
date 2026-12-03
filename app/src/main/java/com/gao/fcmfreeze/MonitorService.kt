package com.gao.fcmfreeze

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock

/**
 * 前台服务 + AlarmManager 自唤醒：每 3 分钟做一轮检查。
 * 熄屏/Doze 下 setAndAllowWhileIdle 会被限流（可能拉到 9~15 分钟一次），
 * 但因为推送时间戳来自消息 ID，漏掉的轮次不会丢数据 —— 只是数字刷新得慢一点。
 */
class MonitorService : Service() {

    companion object {
        const val CHANNEL = "fcm_status"
        const val NOTIF_ID = 1
        const val ACTION_STATE = "com.gao.fcmfreeze.STATE_CHANGED"
        const val INTERVAL_MS = 3 * 60 * 1000L

        fun start(ctx: Context) {
            val i = Intent(ctx, MonitorService::class.java)
            ctx.startForegroundService(i)
        }

        fun stop(ctx: Context) {
            cancelAlarm(ctx)
            ctx.stopService(Intent(ctx, MonitorService::class.java))
        }

        fun armAlarm(ctx: Context) {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getForegroundService(
                ctx, 1, Intent(ctx, MonitorService::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + INTERVAL_MS, pi)
        }

        fun cancelAlarm(ctx: Context) {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getForegroundService(
                ctx, 1, Intent(ctx, MonitorService::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            am.cancel(pi)
        }
    }

    private var worker: Thread? = null

    /** 亮屏时的轻量循环：Doze 只限制熄屏，亮屏时每 60 秒刷新一次是安全且及时的。 */
    @Volatile private var screenOn = true
    private var screenThread: Thread? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    // 亮屏立刻刷一次，用户一解锁看到的就是新数据
                    Thread {
                        try {
                            Monitor.quickTick(this@MonitorService)
                        } catch (_: Exception) {
                        }
                        notify(Monitor.status)
                        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName))
                    }.also { it.isDaemon = true; it.start() }
                    startScreenLoop()
                }
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                }
            }
        }
    }

    private fun startScreenLoop() {
        if (screenThread?.isAlive == true) return
        screenThread = Thread {
            while (screenOn) {
                Thread.sleep(60_000)
                if (!screenOn) break
                try {
                    Monitor.quickTick(this)
                } catch (_: Exception) {
                }
                notify(Monitor.status)
                sendBroadcast(Intent(ACTION_STATE).setPackage(packageName))
            }
            screenThread = null
        }.also { it.isDaemon = true; it.start() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Monitor.init(this)
        ensureChannel()

        val pm = getSystemService(PowerManager::class.java)
        screenOn = pm?.isInteractive ?: true
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenReceiver, f)
        }
        if (screenOn) startScreenLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, build(Monitor.status, checking = true))
        armAlarm(this)
        val prefs = Prefs(this)
        prefs.monitorOn = true
        if (prefs.autoFreeze) Guard.start(this, prefs)
        if (screenOn) startScreenLoop()

        if (worker?.isAlive != true) {
            worker = Thread {
                val pm = getSystemService(PowerManager::class.java)
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fcmfreeze:tick")
                wl.setReferenceCounted(false)
                wl.acquire(90_000)
                val t0 = SystemClock.elapsedRealtime()
                try {
                    Monitor.tick(this)
                } catch (e: Exception) {
                    Monitor.log(this, "ERROR tick: ${e.message}")
                } finally {
                    if (wl.isHeld) wl.release()
                }
                val cost = SystemClock.elapsedRealtime() - t0
                if (cost > 20_000) Monitor.log(this, "WARN 本轮检查耗时 ${cost / 1000}s")

                notify(Monitor.status)
                sendBroadcast(Intent(ACTION_STATE).setPackage(packageName))
            }.also { it.isDaemon = false; it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        Guard.stop()
        Prefs(this).monitorOn = false
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "FCM 状态", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun notify(s: Status) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, build(s, checking = false))
    }

    private fun build(s: Status, checking: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val color = when (s.level) {
            0 -> Palette.of(this).good
            1 -> Palette.of(this).warning
            else -> Palette.of(this).critical
        }
        val text = if (checking && s.ts == 0L) {
            "正在读取状态…"
        } else {
            "今日推送 ${s.todayPush} · 断线 ${s.todayClose} · 放开 ${s.todayUnblock}" +
                if (s.frozenCount > 0) " · 已冻结 ${s.frozenCount}" else ""
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_fcm)
            .setContentTitle(s.title)
            .setContentText(text)
            .setColor(color)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }
}
