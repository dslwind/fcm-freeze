package com.gao.fcmfreeze

import java.util.Calendar
import java.util.TimeZone

data class GcmEvent(val t: Long, val net: Int, val msg: String)

data class GcmState(
    val connected: Boolean = false,
    val host: String = "",
    val ip: String = "",
    val port: Int = 0,
    val inUse: String = "",
    val vpn: Boolean = false,
    val events: List<GcmEvent> = emptyList(),
) {
    fun lastServerData(): Long = events.filter { Gcm.isServerData(it.msg) }.maxOfOrNull { it.t } ?: 0L

    fun findAfter(since: Long, pred: (String) -> Boolean): GcmEvent? =
        events.firstOrNull { it.t >= since && pred(it.msg) }
}

data class Push(val t: Long, val pkg: String, val delayS: Double, val dropped: Boolean, val id: String)

/**
 * Google Play 服务 MCS/FCM 长连接的状态解析。
 * 数据来源：`dumpsys activity service com.google.android.gms/.gcm.GcmService`
 * （与 fcm-keeper 的 daemon/gcm.go 同一套正则和语义）。
 */
object Gcm {
    const val GMS_PKG = "com.google.android.gms"
    const val SERVICE = "com.google.android.gms/.gcm.GcmService"

    // 09-12 14:03:55.123 net=100: Connected
    private val EV = Regex("""^\s*(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d{3}) net=(-?\d+): (.*)$""")
    private val CONN = Regex("""connected=([^/\s]+)/([0-9a-fA-F.:]+),port=(\d+)""")
    private val INUSE = Regex("""In-use by client:\s*(.*)$""")
    private val RECV = Regex("""^Received (\S+) 0:(\d{16})%""")
    private val FAIL = Regex("""^Failed to broadcast to stopped app \S+ \(id=0:(\d{16})%""")

    fun isServerData(msg: String): Boolean = msg.startsWith("Received ") || msg == "Connected"

    fun parse(out: String, nowMs: Long, tz: TimeZone = TimeZone.getDefault()): GcmState {
        var connected = false
        var host = ""
        var ip = ""
        var port = 0
        var inUse = ""
        var vpn = false
        val events = ArrayList<GcmEvent>()

        val now = Calendar.getInstance(tz).apply { timeInMillis = nowMs }
        val nowYear = now.get(Calendar.YEAR)
        val nowMonth = now.get(Calendar.MONTH) + 1

        for (line in out.lineSequence()) {
            val m = EV.find(line)
            if (m != null) {
                val mo = m.groupValues[1].toInt()
                val d = m.groupValues[2].toInt()
                val h = m.groupValues[3].toInt()
                val mi = m.groupValues[4].toInt()
                val s = m.groupValues[5].toInt()
                val ms = m.groupValues[6].toInt()
                // 跨年：12 月的日志在 1 月读到时属于上一年
                val y = if (mo > nowMonth + 1) nowYear - 1 else nowYear
                val c = Calendar.getInstance(tz).apply {
                    clear()
                    set(y, mo - 1, d, h, mi, s)
                    set(Calendar.MILLISECOND, ms)
                }
                events.add(
                    GcmEvent(c.timeInMillis, m.groupValues[7].toIntOrNull() ?: 0, m.groupValues[8])
                )
                continue
            }
            if (line.contains("Is client connected:")) {
                connected = line.contains("true")
            }
            CONN.find(line)?.let {
                host = it.groupValues[1]
                ip = it.groupValues[2]
                port = it.groupValues[3].toIntOrNull() ?: 0
            }
            INUSE.find(line)?.let {
                inUse = it.groupValues[1].trim()
                vpn = inUse.contains("VPN")
            }
        }
        return GcmState(connected, host, ip, port, inUse, vpn, events)
    }

    fun dump(): Result<GcmState> {
        val r = Shell.suToFile("/system/bin/dumpsys activity service $SERVICE", 25_000)
        if (!r.out.contains("Is client connected")) {
            val why = if (r.out.isBlank()) "dumpsys 无输出" else "GcmService 输出异常"
            return Result.failure(Exception("$why（GMS 未运行、被冻结或尚未启动？）"))
        }
        return Result.success(parse(r.out, System.currentTimeMillis()))
    }

    /** 从事件流里抠推送：延迟 = 收到时间 − 消息 ID 里的服务器时间戳（微秒）。 */
    fun pushes(events: List<GcmEvent>, max: Int = 1000): List<Push> {
        val dropped = HashSet<String>()
        for (e in events) {
            FAIL.find(e.msg)?.let { dropped.add(it.groupValues[1]) }
        }
        val out = ArrayList<Push>()
        for (e in events) {
            val m = RECV.find(e.msg) ?: continue
            val us = m.groupValues[2].toLongOrNull() ?: continue
            var d = (e.t * 1000.0 - us) / 1e6
            if (d < 0) d = 0.0
            out.add(
                Push(
                    t = e.t,
                    pkg = m.groupValues[1],
                    delayS = Math.round(d * 10).toDouble() / 10,
                    dropped = dropped.contains(m.groupValues[2]),
                    id = m.groupValues[2],
                )
            )
        }
        return if (out.size > max) out.subList(out.size - max, out.size).toList() else out
    }
}
