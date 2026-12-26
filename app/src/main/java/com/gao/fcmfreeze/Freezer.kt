package com.gao.fcmfreeze

/**
 * 冻结 / 解冻。全部通过 root shell 调 pm，不依赖任何 Xposed。
 *
 * - 挂起（Android 12+）：`pm suspend --user 0`，应用进入 suspended 状态，数据保留，
 *   可被系统唤醒（后台任务、JobScheduler 会被挂起），解冻即恢复，最接近"冰箱"的体验。
 * - 禁用：`pm disable-user --user 0`，老系统或挂起不可用时的退路；会从桌面隐藏图标。
 */
object Freezer {

    private const val PM = "/system/bin/pm"
    private const val AM = "/system/bin/am"

    /** 不允许冻结的包：冻结它们会让本 App 或系统本身失去意义。 */
    private val PROTECTED = setOf(
        "android", "com.android.systemui", "com.android.settings",
        "com.android.phone", "com.android.shell",
    )

    fun protectedReason(pkg: String): String? = when {
        pkg == "com.gao.fcmfreeze" -> "不能冻结自己"
        pkg in PROTECTED -> "系统关键组件，冻结会导致无法开机或无法操作"
        pkg == Gcm.GMS_PKG -> "冻结它就没有 FCM 了，监控和推送都会失效"
        else -> null
    }

    /** 返回 null 表示成功，否则是错误描述。 */
    fun set(pkg: String, frozen: Boolean, mode: FreezeMode): String? {
        protectedReason(pkg)?.let { if (frozen) return it }

        if (frozen) Shell.su("$AM force-stop $pkg", 10_000)

        val cmd = if (frozen) {
            when (mode) {
                FreezeMode.SUSPEND -> "$PM suspend --user 0 $pkg"
                FreezeMode.DISABLE -> "$PM disable-user --user 0 $pkg"
            }
        } else {
            when (mode) {
                FreezeMode.SUSPEND -> "$PM unsuspend --user 0 $pkg"
                FreezeMode.DISABLE -> "$PM enable --user 0 $pkg"
            }
        }

        val r = Shell.su(cmd, 20_000)
        // pm 成功时一般输出 "Package xxx new state: ..."，也可能空输出
        val failed = r.code != 0 || r.out.contains("Error", ignoreCase = true) ||
            r.out.contains("Exception", ignoreCase = true) || r.out.contains("Unknown command")
        if (failed) {
            return r.firstLine().ifEmpty { "退出码 ${r.code}" }
        }

        Thread.sleep(150)
        val now = isFrozen(pkg, mode)
        if (now != frozen) {
            // 挂起在部分 ROM 上被拒绝时，明确提示可以换禁用模式
            val hint = if (frozen && mode == FreezeMode.SUSPEND) "（可改用「禁用」模式试试）" else ""
            return "系统状态未变化$hint"
        }
        return null
    }

    fun isFrozen(pkg: String, mode: FreezeMode): Boolean = when (mode) {
        FreezeMode.DISABLE -> {
            val out = Shell.su("$PM list packages -d --user 0", 10_000).out
            out.lineSequence().any { it.trim() == "package:$pkg" }
        }

        FreezeMode.SUSPEND -> {
            val out = Shell.suToFile("/system/bin/dumpsys package $pkg", 12_000).out
            val line = out.lineSequence().firstOrNull { it.contains("suspended=") } ?: return false
            line.contains("suspended=true")
        }
    }

    /** 该应用的进程还在不在（给"杀后台"模式判断要不要动手）。 */
    fun isAlive(pkg: String): Boolean {
        val out = Shell.su("/system/bin/pidof $pkg", 6_000).out
        return out.trim().isNotEmpty()
    }

    /** 杀后台：只结束进程，不改变安装/启用状态，用户点图标即可冷启动。 */
    fun stop(pkg: String): String? {
        protectedReason(pkg)?.let { return it }
        val r = Shell.su("/system/bin/am force-stop $pkg", 10_000)
        if (!r.ok) return r.firstLine().ifEmpty { "退出码 ${r.code}" }
        return null
    }

    /** 开机 / 升级后把清单重新落一遍，返回说明文字。 */
    fun applyAll(prefs: Prefs): String {
        val mode = prefs.mode
        val want = prefs.frozen()
        var ok = 0
        var failed = 0
        var dropped = 0
        for (pkg in want) {
            if (protectedReason(pkg) != null) {
                prefs.setFrozen(pkg, false)
                dropped++
                continue
            }
            if (isFrozen(pkg, mode)) {
                ok++
                continue
            }
            val err = set(pkg, true, mode)
            if (err == null) ok++ else failed++
        }
        return "已应用 $ok 个" + if (failed > 0) "，失败 $failed 个" else ""
    }

    /** 已安装应用清单（供 UI 用）。 */
    data class AppEntry(
        val pkg: String,
        val label: String,
        val system: Boolean,
        val hasLauncher: Boolean,
    )
}
