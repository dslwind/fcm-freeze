package com.gao.fcmfreeze

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Status(
    val ts: Long = 0,
    val rootOk: Boolean = false,
    val gcmOk: Boolean = false,
    val connected: Boolean = false,
    val host: String = "",
    val ip: String = "",
    val port: Int = 0,
    val network: String = "",
    val vpn: Boolean = false,
    val samsungPresent: Boolean = false,
    val samsungLimit: Boolean = false,
    val samsungCharging: Boolean = false,
    val gmsCanConnect: Boolean = true,
    val todayPush: Int = 0,
    val todayClose: Int = 0,
    val todayUnblock: Int = 0,
    val frozenCount: Int = 0,
    val lastCheck: String = "",
    val error: String = "",
    val rootError: String = "",
    val recentPushes: List<Push> = emptyList(),
) {
    /** 绿 / 黄 / 红 三档，和仓库的状态卡语义一致。 */
    val level: Int
        get() = when {
            !rootOk -> 2
            !gcmOk -> 2
            !connected -> 2
            samsungLimit && !gmsCanConnect -> 1
            else -> 0
        }

    val title: String
        get() = when {
            !rootOk -> "未取得 root"
            !gcmOk -> "读取不到 GMS 状态"
            !connected -> "推送未连接"
            samsungLimit && !gmsCanConnect -> "三星正在拦截"
            else -> "推送正常"
        }
}

/**
 * 监控核心：一轮检查 = 防火墙兜底 → 解三星拦截 → 读 GcmService → 落历史 → 汇总。
 * 所有方法都做 IO / 起 root 进程，必须在后台线程调用。
 */
object Monitor {

    @Volatile
    var status = Status()

    private var hist: History? = null

    /** 最近一次读到的三星拦截状态，给快速刷新复用（避免每次都 dumpsys alarm）。 */
    @Volatile private var lastAlarm: GmsAlarm? = null

    /** 非国行固件没有 GmsAlarmManager：确认一次就再也不要 dumpsys alarm 了（那是每轮最贵的一步）。 */
    private var samsungSkip = false
    private var cscChecked = false
    private val logRing = ArrayDeque<String>()
    private val logLock = Any()

    fun init(ctx: Context) {
        if (hist != null) return
        synchronized(this) {
            if (hist != null) return
            Shell.init(ctx)
            hist = History(ctx.filesDir)
            loadLogTail(ctx)
            loadStatus(ctx)
        }
    }

    // ── 日志 ────────────────────────────────────────────────────────────────
    private fun logFile(ctx: Context) = File(ctx.filesDir, "events.log")

    private fun fmt(t: Long): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(t))

    fun log(ctx: Context, msg: String) {
        val line = fmt(System.currentTimeMillis()) + " " + msg
        synchronized(logLock) {
            logRing.addLast(line)
            while (logRing.size > 200) logRing.removeFirst()
        }
        try {
            val f = logFile(ctx)
            if (f.length() > 1_000_000L) f.writeText("")
            f.appendText(line + "\n")
        } catch (_: Exception) {
        }
    }

    fun logs(): List<String> = synchronized(logLock) { logRing.toList() }

    private fun loadLogTail(ctx: Context) {
        try {
            val f = logFile(ctx)
            if (!f.exists()) return
            val lines = f.readLines()
            val tail = if (lines.size > 200) lines.subList(lines.size - 200, lines.size) else lines
            synchronized(logLock) {
                logRing.clear()
                logRing.addAll(tail)
            }
        } catch (_: Exception) {
        }
    }

    /** 前台快速刷新：只读 GcmService，不碰 dumpsys alarm / 防火墙，几秒一次也很便宜。 */
    fun quickTick(ctx: Context): Status {
        init(ctx)
        val h = hist ?: return status
        val st = Gcm.dump().getOrNull() ?: return status

        h.record(st, lastAlarm, true)

        val snap = h.snapshot(History.WINDOW_MS)
        val today = History.startOfToday()
        val cur = status
        status = cur.copy(
            ts = System.currentTimeMillis(),
            rootOk = true,
            gcmOk = true,
            connected = st.connected,
            host = st.host,
            ip = st.ip,
            port = st.port,
            network = st.inUse,
            vpn = st.vpn,
            todayPush = snap.pushTimes.count { it >= today },
            todayClose = snap.closeTimes.count { it >= today },
            todayUnblock = snap.unblockTimes.count { it >= today },
            recentPushes = Gcm.pushes(st.events, 40).takeLast(5).ifEmpty { h.recentPushes(5) },
            lastCheck = fmt(System.currentTimeMillis()),
            error = "",
        )
        return status
    }

    /** 每个包的推送统计，给「FCM 应用」列表用。 */
    fun pushStats(ctx: Context, todayStart: Long): Map<String, LongArray> {
        init(ctx)
        return hist?.pushStats(todayStart) ?: emptyMap()
    }

    // ── 状态持久化：进程被杀/App 升级后 UI 不至于一片空白 ────────────────
    private fun statusFile(ctx: Context) = File(ctx.filesDir, "status.json")

    private fun saveStatus(ctx: Context, s: Status) {
        try {
            val o = JSONObject()
                .put("ts", s.ts)
                .put("rootOk", s.rootOk)
                .put("gcmOk", s.gcmOk)
                .put("connected", s.connected)
                .put("host", s.host)
                .put("ip", s.ip)
                .put("port", s.port)
                .put("network", s.network)
                .put("vpn", s.vpn)
                .put("samsungPresent", s.samsungPresent)
                .put("samsungLimit", s.samsungLimit)
                .put("samsungCharging", s.samsungCharging)
                .put("gmsCanConnect", s.gmsCanConnect)
                .put("todayPush", s.todayPush)
                .put("todayClose", s.todayClose)
                .put("todayUnblock", s.todayUnblock)
                .put("frozenCount", s.frozenCount)
                .put("lastCheck", s.lastCheck)
                .put("error", s.error)
                .put("rootError", s.rootError)
            val arr = JSONArray()
            for (p in s.recentPushes) {
                arr.put(
                    JSONArray()
                        .put(p.t).put(p.pkg).put(p.delayS).put(p.dropped).put(p.id)
                )
            }
            o.put("recentPushes", arr)
            statusFile(ctx).writeText(o.toString())
        } catch (_: Exception) {
        }
    }

    private fun loadStatus(ctx: Context) {
        try {
            val f = statusFile(ctx)
            if (!f.exists()) return
            val o = JSONObject(f.readText())
            val pushes = ArrayList<Push>()
            o.optJSONArray("recentPushes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val a = arr.optJSONArray(i) ?: continue
                    pushes.add(
                        Push(
                            t = a.optLong(0), pkg = a.optString(1),
                            delayS = a.optDouble(2, 0.0), dropped = a.optBoolean(3),
                            id = a.optString(4),
                        )
                    )
                }
            }
            status = Status(
                ts = o.optLong("ts"),
                rootOk = o.optBoolean("rootOk"),
                gcmOk = o.optBoolean("gcmOk"),
                connected = o.optBoolean("connected"),
                host = o.optString("host"),
                ip = o.optString("ip"),
                port = o.optInt("port"),
                network = o.optString("network"),
                vpn = o.optBoolean("vpn"),
                samsungPresent = o.optBoolean("samsungPresent"),
                samsungLimit = o.optBoolean("samsungLimit"),
                samsungCharging = o.optBoolean("samsungCharging"),
                gmsCanConnect = o.optBoolean("gmsCanConnect", true),
                todayPush = o.optInt("todayPush"),
                todayClose = o.optInt("todayClose"),
                todayUnblock = o.optInt("todayUnblock"),
                frozenCount = o.optInt("frozenCount"),
                lastCheck = o.optString("lastCheck"),
                error = o.optString("error"),
                rootError = o.optString("rootError"),
                recentPushes = pushes,
            )
        } catch (_: Exception) {
        }
    }

    // ── 一轮检查 ────────────────────────────────────────────────────────────
    fun tick(ctx: Context): Status {
        init(ctx)
        val prefs = Prefs(ctx)
        val h = hist ?: return status
        val t0 = System.currentTimeMillis()

        val rc = Shell.checkRoot()
        if (!rc.ok) {
            log(ctx, "root 不可用：${rc.detail}")
            status = Status(
                ts = t0, rootOk = false, lastCheck = fmt(t0),
                error = rc.detail, rootError = rc.detail,
            )
            return status
        }

        // 1. 防火墙兜底
        if (prefs.firewall) {
            val n = Samsung.ensureFirewall()
            if (n > 0) log(ctx, "补上防火墙放行规则 $n 条")
            if (n < 0) log(ctx, "没有 firewall_f 链，防火墙兜底不可用（非三星国行固件）")
        }

        // 2. 三星拦截识别 + 放开（非国行直接跳过，省掉每轮一次的 dumpsys alarm）
        if (!cscChecked) {
            cscChecked = true
            val csc = Shell.raw("getprop ro.csc.country_code", 5_000).out.trim()
            if (!csc.contains("CHINA", ignoreCase = true)) {
                samsungSkip = true
                log(ctx, "非国行固件（ro.csc.country_code=$csc），跳过三星拦截检测")
            }
        }
        val sam = if (samsungSkip) GmsAlarm() else Samsung.read().also { lastAlarm = it }
        if (prefs.autoUnblock && sam.present && sam.limit && sam.gmsUid > 0) {
            if (!Samsung.uidCanConnect(sam.gmsUid)) {
                val fails = ArrayList<String>()
                for (u in sam.uids) Samsung.allowUid(u)?.let { fails.add("$u($it)") }
                val ok = Samsung.uidCanConnect(sam.gmsUid)
                h.appendUnblock()
                log(
                    ctx,
                    "三星限制了 GMS 联网（充电=${sam.charging}），放开 uid ${sam.uids} → " +
                        (if (ok) "已恢复" else "仍被拦") +
                        if (fails.isEmpty()) "" else "，失败: ${fails.joinToString(" ")}"
                )
            }
        }

        // 3. 读 GcmService
        val res = Gcm.dump()
        val st = res.getOrNull()
        val err = res.exceptionOrNull()?.message.orEmpty()
        if (st == null) log(ctx, "ERROR " + err)

        // 4. 落历史
        h.record(st, sam, st != null)

        // 5. 汇总
        val snap = h.snapshot(History.WINDOW_MS)
        val today = History.startOfToday()
        val limitOrBlocked = sam.present && sam.limit &&
            if (sam.gmsUid > 0) !Samsung.uidCanConnect(sam.gmsUid) else true

        status = Status(
            ts = System.currentTimeMillis(),
            rootOk = true,
            gcmOk = st != null,
            connected = st?.connected ?: false,
            host = st?.host.orEmpty(),
            ip = st?.ip.orEmpty(),
            port = st?.port ?: 0,
            network = st?.inUse.orEmpty(),
            vpn = st?.vpn ?: false,
            samsungPresent = sam.present,
            samsungLimit = sam.limit,
            samsungCharging = sam.charging,
            gmsCanConnect = !limitOrBlocked,
            todayPush = snap.pushTimes.count { it >= today },
            todayClose = snap.closeTimes.count { it >= today },
            todayUnblock = snap.unblockTimes.count { it >= today },
            frozenCount = prefs.frozen().size,
            lastCheck = fmt(System.currentTimeMillis()),
            error = err,
            rootError = "",
            recentPushes = (st?.let { Gcm.pushes(it.events, 40).takeLast(5) } ?: emptyList())
                .ifEmpty { h.recentPushes(5) },
        )
        saveStatus(ctx, status)
        return status
    }
}
