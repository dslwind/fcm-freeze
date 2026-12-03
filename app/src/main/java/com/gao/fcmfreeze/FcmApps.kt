package com.gao.fcmfreeze

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable

/**
 * 检测哪些应用接入了 FCM。
 *
 * 判据全部来自应用自己的 AndroidManifest，不需要 root、不需要运行时信息：
 *   1. 有 receiver 声明接收 `com.google.android.c2dm.intent.RECEIVE` —— FCM 的下发通道
 *   2. 有 service 声明接收 `com.google.firebase.MESSAGING_EVENT` —— FirebaseMessagingService
 *   3. 组件类名里同时出现 firebase 与 messaging/iid/instanceid/c2dm
 *   4. 申请了 `com.google.android.c2dm.permission.RECEIVE`
 *
 * 注意：不能只看"有 firebase 痕迹"——只接了 Analytics / Crashlytics 的应用也会命中，
 * 所以 3 额外要求类名里带消息通道关键字。反过来，只挂了厂商推送（小米/魅族/华为）
 * 而没接 FCM 的应用（比如支付宝）会被正确排除。
 */
object FcmApps {

    data class App(
        val pkg: String,
        val label: String,
        val icon: Drawable?,
    )

    private const val ACTION_C2DM = "com.google.android.c2dm.intent.RECEIVE"
    private const val ACTION_MSG = "com.google.firebase.MESSAGING_EVENT"
    private const val PERM_C2DM = "com.google.android.c2dm.permission.RECEIVE"

    private val NAME_FIREBASE = Regex("firebase", RegexOption.IGNORE_CASE)
    private val NAME_CHANNEL = Regex("(messaging|iid|instanceid|c2dm)", RegexOption.IGNORE_CASE)

    private fun nameHit(name: String?): Boolean {
        if (name.isNullOrEmpty()) return false
        return NAME_FIREBASE.containsMatchIn(name) && NAME_CHANNEL.containsMatchIn(name)
    }

    fun scan(pm: PackageManager): List<App> {
        // 1) 按 action 反查：谁声明了 FCM 的下发通道
        val byAction = HashSet<String>()
        try {
            pm.queryBroadcastReceivers(Intent(ACTION_C2DM), 0)
                .forEach { it.activityInfo?.packageName?.let(byAction::add) }
        } catch (_: Exception) {
        }
        try {
            pm.queryIntentServices(Intent(ACTION_MSG), 0)
                .forEach { it.serviceInfo?.packageName?.let(byAction::add) }
        } catch (_: Exception) {
        }

        // 2) 逐个包看组件类名与权限
        val flags = PackageManager.GET_RECEIVERS or
            PackageManager.GET_SERVICES or
            PackageManager.GET_PERMISSIONS
        val packages = try {
            pm.getInstalledPackages(flags)
        } catch (e: Exception) {
            return emptyList()
        }

        val out = ArrayList<App>()
        for (pi in packages) {
            if (pi.packageName == "com.gao.fcmfreeze" || pi.packageName == "android") continue

            var hit = byAction.contains(pi.packageName)
            if (!hit) hit = pi.receivers.orEmpty().any { nameHit(it.name) }
            if (!hit) hit = pi.services.orEmpty().any { nameHit(it.name) }
            if (!hit) hit = pi.requestedPermissions?.contains(PERM_C2DM) == true
            if (!hit) continue

            val label = try {
                val ai = pm.getApplicationInfo(pi.packageName, 0)
                pm.getApplicationLabel(ai).toString()
            } catch (e: Exception) {
                pi.packageName
            }
            val icon = try {
                pm.getApplicationIcon(pi.packageName)
            } catch (e: Exception) {
                null
            }
            out.add(App(pi.packageName, label, icon))
        }
        return out.sortedBy { it.label.lowercase() }
    }
}
