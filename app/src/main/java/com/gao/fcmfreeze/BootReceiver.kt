package com.gao.fcmfreeze

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机 / 本 App 升级后：重新落一遍冻结清单（有些 ROM 重启会清掉挂起状态），
 * 并按设置把监控服务拉起来。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val prefs = Prefs(ctx)
        val action = intent.action ?: return
        // 开机、以及本 App 被升级替换后，都要把监控拉回来（否则更新一次监控就悄悄停了）
        if (prefs.autoStart || prefs.monitorOn) {
            try {
                MonitorService.start(ctx)
            } catch (_: Exception) {
            }
        }
        val frozen = prefs.frozen()
        if (frozen.isEmpty()) return
        val app = ctx.applicationContext
        Thread {
            Monitor.init(app)
            val msg = Freezer.applyAll(prefs)
            Monitor.log(app, "开机/升级：重新应用冻结 ${frozen.size} 个 → $msg")
        }.start()
    }
}
