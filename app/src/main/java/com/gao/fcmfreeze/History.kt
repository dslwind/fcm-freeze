package com.gao.fcmfreeze

import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 本地历史（JSON Lines，保留 48 小时），与 fcm-keeper 的 daemon/history.go 同构：
 *   s 采样   {t, c 已连接, v 走 VPN, l 三星限制中, g GMS 能联网}
 *   p 推送   {t, i 消息 id, p 包名, d 延迟秒, x 被丢弃}
 *   c 断开   {t, m 原始日志}
 *   u 自动放开三星拦截 {t}
 *
 * 存在的理由：GMS 自己在 dumpsys 里只留约 2 小时事件，而"今日"统计要跨零点。
 */
class History(dir: File) {

    private val file = File(dir, "history.jsonl")
    private val seen = HashSet<String>()
    private val lock = Any()
    private var lastPrune = 0L
    private var lastSampleAt = 0L

    data class Rec(
        val k: String,
        val t: Long,
        val c: Boolean = false,
        val v: Boolean = false,
        val l: Boolean = false,
        val g: Boolean = false,
        val i: String = "",
        val p: String = "",
        val d: Double = 0.0,
        val x: Boolean = false,
        val m: String = "",
    )

    class Snap(
        val since: Long,
        val samples: List<LongArray>,   // [t, 已连接, 走VPN, 三星限制, GMS能联网]
        val pushTimes: LongArray,
        val closeTimes: LongArray,
        val unblockTimes: LongArray,
    )

    init {
        synchronized(lock) {
            for (r in read(System.currentTimeMillis() - 3 * 3600_000L)) {
                key(r)?.let { seen.add(it) }
            }
        }
    }

    private fun hhmmss(t: Long): String =
        SimpleDateFormat("HHmmss", Locale.US).format(Date(t))

    private fun key(r: Rec): String? = when (r.k) {
        "p" -> "p" + r.i
        "c" -> "c" + hhmmss(r.t) + r.m
        else -> null
    }

    private fun toJson(r: Rec): String {
        val o = JSONObject()
        o.put("k", r.k)
        o.put("t", r.t)
        if (r.c) o.put("c", true)
        if (r.v) o.put("v", true)
        if (r.l) o.put("l", true)
        if (r.g) o.put("g", true)
        if (r.i.isNotEmpty()) o.put("i", r.i)
        if (r.p.isNotEmpty()) o.put("p", r.p)
        if (r.d != 0.0) o.put("d", r.d)
        if (r.x) o.put("x", true)
        if (r.m.isNotEmpty()) o.put("m", r.m)
        return o.toString()
    }

    private fun fromJson(line: String): Rec? = try {
        val o = JSONObject(line)
        Rec(
            k = o.optString("k"),
            t = o.optLong("t"),
            c = o.optBoolean("c"),
            v = o.optBoolean("v"),
            l = o.optBoolean("l"),
            g = o.optBoolean("g"),
            i = o.optString("i"),
            p = o.optString("p"),
            d = o.optDouble("d", 0.0),
            x = o.optBoolean("x"),
            m = o.optString("m"),
        )
    } catch (e: Exception) {
        null
    }

    fun read(since: Long): List<Rec> {
        if (!file.exists()) return emptyList()
        val out = ArrayList<Rec>()
        try {
            file.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.isBlank()) continue
                    val r = fromJson(line) ?: continue
                    if (r.t >= since) out.add(r)
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun append(recs: List<Rec>) {
        if (recs.isEmpty()) return
        try {
            file.appendText(recs.joinToString("") { toJson(it) + "\n" })
        } catch (_: Exception) {
        }
    }

    private fun prune() {
        if (System.currentTimeMillis() - lastPrune < 3600_000L) return
        lastPrune = System.currentTimeMillis()
        val keep = read(System.currentTimeMillis() - KEEP_MS)
        try {
            val tmp = File(file.parentFile, "history.jsonl.tmp")
            tmp.writeText(keep.joinToString("") { toJson(it) + "\n" })
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    /** 每轮检查落一次：采样 + 尚未记录过的推送与断开。 */
    fun record(state: GcmState?, sam: GmsAlarm?, gmsOK: Boolean) {
        synchronized(lock) {
            val recs = ArrayList<Rec>()
            val now = System.currentTimeMillis()
            if (state != null) {
                // 采样合并到每分钟一条：前台快速刷新（5 秒一次）不会把历史写爆
                if (now - lastSampleAt >= 60_000L) {
                    lastSampleAt = now
                    recs.add(
                        Rec("s", now, c = state.connected, v = state.vpn, l = sam?.limit ?: false, g = gmsOK)
                    )
                }
                for (p in Gcm.pushes(state.events, 1000)) {
                    val r = Rec("p", p.t, i = p.id, p = p.pkg, d = p.delayS, x = p.dropped)
                    if (seen.add(key(r)!!)) recs.add(r)
                }
                for (e in state.events) {
                    if (!e.msg.startsWith("Close ")) continue
                    val r = Rec("c", e.t, m = e.msg)
                    if (seen.add(key(r)!!)) recs.add(r)
                }
            }
            append(recs)
            prune()
        }
    }

    fun appendUnblock() {
        synchronized(lock) { append(listOf(Rec("u", System.currentTimeMillis()))) }
    }

    fun snapshot(windowMs: Long): Snap {
        synchronized(lock) {
            val since = System.currentTimeMillis() - windowMs
            val samples = ArrayList<LongArray>()
            val pushes = ArrayList<Long>()
            val closes = ArrayList<Long>()
            val unblocks = ArrayList<Long>()
            for (r in read(since)) {
                when (r.k) {
                    "s" -> samples.add(longArrayOf(r.t, b2i(r.c), b2i(r.v), b2i(r.l), b2i(r.g)))
                    "p" -> pushes.add(r.t)
                    "c" -> closes.add(r.t)
                    "u" -> unblocks.add(r.t)
                }
            }
            return Snap(since, samples, pushes.toLongArray(), closes.toLongArray(), unblocks.toLongArray())
        }
    }

    /** 每个包在窗口内的推送情况：[今日条数, 最近一条时间]。 */
    fun pushStats(todayStart: Long): Map<String, LongArray> {
        synchronized(lock) {
            val m = HashMap<String, LongArray>()
            for (r in read(System.currentTimeMillis() - KEEP_MS)) {
                if (r.k != "p" || r.p.isEmpty()) continue
                val e = m.getOrPut(r.p) { longArrayOf(0L, 0L) }
                if (r.t >= todayStart) e[0]++
                if (r.t > e[1]) e[1] = r.t
            }
            return m
        }
    }

    /** 最近若干条推送（从本地历史里取，避免 GMS 日志被心跳冲掉后列表变空）。 */
    fun recentPushes(limit: Int): List<Push> {
        synchronized(lock) {
            val list = ArrayList<Push>()
            for (r in read(System.currentTimeMillis() - KEEP_MS)) {
                if (r.k != "p") continue
                list.add(Push(r.t, r.p, r.d, r.x, r.i))
            }
            return list.sortedBy { it.t }.takeLast(limit)
        }
    }

    private fun b2i(b: Boolean): Long = if (b) 1L else 0L

    companion object {
        const val KEEP_MS = 48 * 3600_000L
        const val WINDOW_MS = 24 * 3600_000L

        fun startOfToday(): Long = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
}
