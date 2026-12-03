package com.gao.fcmfreeze

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 自动冻结引擎。
 *
 * 一条 root logcat 长连接同时干两件事：
 *   · `wm_set_resumed_activity`（events 缓冲）→ 知道当前前台是谁
 *   · `ActivityTaskManager: START u0 {… cmp=pkg/Cls}`（main 缓冲）→ 知道用户点了哪个应用
 *     （被挂起的应用也会打这条，只是 result code=3）
 *
 * 于是：
 *   · 清单里的应用闲置超过 N 分钟且不在前台 → 冻上
 *   · 检测到用户点了被挂起的应用 → 立刻解冻、关掉系统"应用已暂停"页、把目标拉起来
 *
 * 只在 prefs.autoFreeze 打开时运行。
 */
object Guard {

    /** 自动冻结的手段：挂起（会在启动时被系统拦一下）或杀后台（点了就直接冷启动）。 */
    const val MODE_SUSPEND = "suspend"
    const val MODE_STOP = "stop"

    @Volatile private var running = false
    @Volatile private var foreground = ""
    @Volatile private var startedAt = 0L

    private var proc: Process? = null
    private var streamThread: Thread? = null
    private var idleThread: Thread? = null
    private var lastMode = ""
    private val lastActive = HashMap<String, Long>()

    /** 本轮已经处置过的包：只在"刚变闲置"时动手一次，避免每 10 秒重复起 root shell。 */
    private val handled = HashSet<String>()

    /** 刚连上时 logcat 会先吐一段历史缓冲；这段时间内的行一律忽略，防止把旧启动当成本次点击。 */
    @Volatile private var ignoreUntil = 0L

    private val RE_RESUMED = Regex("""wm_set_resumed_activity:\s*\[\d+,([^/,\]]+)""")
    private val RE_START =
        Regex("""START u0 \{.*?cmp=([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)""")

    fun isRunning(): Boolean = running

    @Synchronized
    fun start(ctx: Context, prefs: Prefs) {
        if (running) return
        if (!prefs.autoFreeze) return
        val app = ctx.applicationContext
        running = true
        startedAt = System.currentTimeMillis()
        lastMode = prefs.autoMode
        lastActive.clear()
        synchronized(handled) { handled.clear() }

        // 起步时把"已经被禁用着"的应用标记掉，省掉后续无谓的 pm 调用
        Thread {
            try {
                val disabled = Shell.su("/system/bin/pm list packages -d --user 0", 10_000).out
                    .lineSequence()
                    .map { it.trim().removePrefix("package:") }
                    .filter { it.isNotEmpty() }
                    .toSet()
                synchronized(handled) { handled.addAll(disabled) }
            } catch (_: Exception) {
            }
        }.also { it.isDaemon = true; it.start() }

        streamThread = Thread { stream(app) }.also { it.isDaemon = true; it.start() }
        idleThread = Thread { idleLoop(app) }.also { it.isDaemon = true; it.start() }
    }

    @Synchronized
    fun stop() {
        running = false
        try {
            proc?.destroy()
        } catch (_: Exception) {
        }
        proc = null
    }

    // ── 日志长连接 ──────────────────────────────────────────────────────────
    private fun stream(ctx: Context) {
        val ts = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val inner =
            "logcat -b events -b main -T \"$ts\" -s wm_set_resumed_activity:I ActivityTaskManager:I"
        // 必须用解析到的 su 绝对路径：这台机器上裸 su 不在 shell 的默认 PATH 里
        val cmd = Shell.suBin() + " -c '" + inner.replace("'", "'\\''") + "'"

        val p = Shell.stream(cmd)
        if (p == null) {
            Monitor.log(ctx, "ERROR 自动冻结：起不了 logcat")
            running = false
            return
        }
        proc = p
        ignoreUntil = System.currentTimeMillis() + 1500
        Monitor.log(ctx, "自动冻结已启动（${Prefs(ctx).idleMinutes} 分钟闲置）")

        var head = ""
        var lines = 0
        try {
            BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { r ->
                while (running) {
                    val line = r.readLine() ?: break
                    lines++
                    if (head.length < 300) head += line.trim() + " | "
                    dispatch(ctx, line)
                }
            }
        } catch (_: Exception) {
        }
        if (running) {
            val why = if (lines == 0 && head.isNotEmpty()) "：$head" else ""
            Monitor.log(ctx, "自动冻结：logcat 断开$why")
            running = false
        }
    }

    private fun dispatch(ctx: Context, line: String) {
        if (System.currentTimeMillis() < ignoreUntil) return
        val fg = RE_RESUMED.find(line)
        if (fg != null) {
            val pkg = fg.groupValues[1].trim()
            foreground = pkg
            lastActive[pkg] = System.currentTimeMillis()
            synchronized(handled) { handled.remove(pkg) }
            return
        }
        val st = RE_START.find(line) ?: return
        val pkg = st.groupValues[1]
        val cls = st.groupValues[2]
        lastActive[pkg] = System.currentTimeMillis()
        synchronized(handled) { handled.remove(pkg) }
        val prefs = Prefs(ctx)
        if (!prefs.frozen().contains(pkg)) return
        if (pkg == ctx.packageName || pkg == Gcm.GMS_PKG) return
        if (prefs.autoMode != MODE_SUSPEND) return
        // 只有真的还挂起着才需要救援
        if (!Freezer.isFrozen(pkg, FreezeMode.SUSPEND)) return
        rescue(ctx, pkg, cls)
    }

    /** 解冻 → 关掉系统"应用已暂停"页 → 把用户点的目标拉起来。 */
    private fun rescue(ctx: Context, pkg: String, cls: String) {
        Thread {
            val err = Freezer.set(pkg, false, FreezeMode.SUSPEND)
            if (err != null) {
                Monitor.log(ctx, "自动解冻失败 $pkg：$err")
                return@Thread
            }
            // 系统已经弹了 SuspendedAppActivity，先把它按掉，别让用户回来时看到残页
            Thread.sleep(280)
            Shell.su("input keyevent 4", 6_000)
            Thread.sleep(80)
            val comp = if (cls.isNotEmpty()) "$pkg/$cls" else pkg
            val r = Shell.su("/system/bin/am start -n $comp -f 0x10000000", 8_000)
            Monitor.log(
                ctx,
                "自动解冻并拉起 $pkg" + if (r.ok) "" else "（拉起失败：${r.firstLine()}）"
            )
        }.start()
    }

    // ── 闲置冻结 ────────────────────────────────────────────────────────────
    private fun idleLoop(ctx: Context) {
        while (running) {
            Thread.sleep(10_000)
            if (!running) break
            try {
                sweep(ctx)
            } catch (e: Exception) {
                Monitor.log(ctx, "ERROR 自动冻结：${e.message}")
            }
        }
    }

    private fun sweep(ctx: Context) {
        val prefs = Prefs(ctx)
        if (!prefs.autoFreeze) return
        val idleMs = prefs.idleMinutes * 60_000L
        val now = System.currentTimeMillis()
        val mode = prefs.autoMode

        if (mode != lastMode) {
            lastMode = mode
            synchronized(handled) { handled.clear() }
        }

        for (pkg in prefs.frozen()) {
            if (pkg == ctx.packageName || pkg == Gcm.GMS_PKG) continue
            if (Freezer.protectedReason(pkg) != null) continue
            if (pkg == foreground) continue

            val last = lastActive[pkg] ?: startedAt
            if (now - last < idleMs) {
                synchronized(handled) { handled.remove(pkg) }
                continue
            }

            // 关键：同一段闲置只处置一次
            val first = synchronized(handled) { handled.add(pkg) }
            if (!first) continue

            if (mode == MODE_STOP) {
                if (!Freezer.isAlive(pkg)) continue
                val err = Freezer.stop(pkg)
                if (err == null) {
                    Monitor.log(ctx, "闲置 ${prefs.idleMinutes} 分钟，杀掉 $pkg 的后台")
                } else {
                    synchronized(handled) { handled.remove(pkg) }
                    Monitor.log(ctx, "杀后台失败 $pkg：$err")
                }
            } else {
                if (Freezer.isFrozen(pkg, FreezeMode.SUSPEND)) continue
                val err = Freezer.set(pkg, true, FreezeMode.SUSPEND)
                if (err == null) {
                    Monitor.log(ctx, "闲置 ${prefs.idleMinutes} 分钟，挂起 $pkg")
                } else {
                    synchronized(handled) { handled.remove(pkg) }
                    Monitor.log(ctx, "自动挂起失败 $pkg：$err")
                }
            }
        }
    }
}
