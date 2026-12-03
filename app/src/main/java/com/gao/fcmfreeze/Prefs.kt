package com.gao.fcmfreeze

import android.content.Context

/** 冻结方式：挂起（可逆、保留数据，Android 12+）或禁用（老系统 / 挂起失败时的退路）。 */
enum class FreezeMode(val id: String, val label: String) {
    SUSPEND("suspend", "挂起"),
    DISABLE("disable", "禁用");

    companion object {
        fun of(id: String?): FreezeMode = if (id == DISABLE.id) DISABLE else SUSPEND
    }
}

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("fcmfreeze", Context.MODE_PRIVATE)

    var mode: FreezeMode
        get() = FreezeMode.of(sp.getString("mode", FreezeMode.SUSPEND.id))
        set(v) {
            sp.edit().putString("mode", v.id).apply()
        }

    /** 用户勾选的冻结清单（真值来源；实际系统状态由 Freezer 校验）。返回可修改副本。 */
    fun frozen(): MutableSet<String> = HashSet(sp.getStringSet("frozen", emptySet()) ?: emptySet())

    fun isFrozen(pkg: String): Boolean = frozen().contains(pkg)

    fun setFrozen(pkg: String, on: Boolean) {
        val s = frozen()
        if (on) s.add(pkg) else s.remove(pkg)
        sp.edit().putStringSet("frozen", s).apply()
    }

    fun replaceFrozen(pkgs: Collection<String>) {
        sp.edit().putStringSet("frozen", HashSet(pkgs)).apply()
    }

    var autoUnblock: Boolean
        get() = sp.getBoolean("auto_unblock", true)
        set(v) {
            sp.edit().putBoolean("auto_unblock", v).apply()
        }

    var autoStart: Boolean
        get() = sp.getBoolean("auto_start", true)
        set(v) {
            sp.edit().putBoolean("auto_start", v).apply()
        }

    /** 防火墙兜底放行（5228-5230 / 53）。默认关闭：会改动整机的防火墙链。 */
    var firewall: Boolean
        get() = sp.getBoolean("firewall", false)
        set(v) {
            sp.edit().putBoolean("firewall", v).apply()
        }

    var monitorOn: Boolean
        get() = sp.getBoolean("monitor_on", false)
        set(v) {
            sp.edit().putBoolean("monitor_on", v).apply()
        }

    // ── 自动冻结 ────────────────────────────────────────────────────────────
    /** 清单里的应用闲置后自动冻上。 */
    var autoFreeze: Boolean
        get() = sp.getBoolean("auto_freeze", false)
        set(v) {
            sp.edit().putBoolean("auto_freeze", v).apply()
        }

    /** 闲置多久算"不用了"，单位分钟。 */
    var idleMinutes: Int
        get() = sp.getInt("idle_minutes", 1)
        set(v) {
            sp.edit().putInt("idle_minutes", v).apply()
        }

    /** 自动冻结的手段：挂起（会被系统拦一下）或杀后台（点了直接冷启动）。 */
    var autoMode: String
        get() = sp.getString("auto_mode", Guard.MODE_SUSPEND) ?: Guard.MODE_SUSPEND
        set(v) {
            sp.edit().putString("auto_mode", v).apply()
        }
}
