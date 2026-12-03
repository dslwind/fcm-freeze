package com.gao.fcmfreeze

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var pal: Palette
    private lateinit var prefs: Prefs
    private val density by lazy { resources.displayMetrics.density }
    private fun px(v: Int) = (v * density).toInt()
    private val main = Handler(Looper.getMainLooper())

    private var tab = 0
    private val tabViews = ArrayList<TextView>()
    private lateinit var content: FrameLayout
    private lateinit var panelMonitor: LinearLayout
    private lateinit var panelFreeze: LinearLayout
    private lateinit var panelSettings: LinearLayout

    private data class Entry(
        val pkg: String,
        val label: String,
        val system: Boolean,
        val icon: Drawable?,
    )

    private var entries: List<Entry> = emptyList()
    private var appsLoaded = false
    private var appsLoading = false
    private var query = ""
    private var filter = 0
    private var rootOk: Boolean? = null

    private lateinit var listContainer: LinearLayout
    private lateinit var freezeSummary: TextView
    private var gmsItems: List<GmsGroup.Item> = emptyList()
    private var fcmApps: List<FcmApps.App> = emptyList()
    private var fcmScannedAt = 0L
    private var fcmScanning = false
    private var fcmFilter = 0 // 0=只看有推送记录的 1=全部已接入
    private val fcmChips = ArrayList<TextView>()
    private lateinit var gmsContainer: LinearLayout
    private lateinit var gmsSummary: TextView
    private val modeChips = ArrayList<TextView>()
    private val filterChips = ArrayList<TextView>()

    private var quickBusy = false
    private val uiTick = object : Runnable {
        override fun run() {
            if (isFinishing) return
            if (prefs.monitorOn && !quickBusy) {
                quickBusy = true
                bg {
                    try {
                        Monitor.quickTick(this@MainActivity)
                    } catch (_: Exception) {
                    }
                    quickBusy = false
                    ui { if (!isFinishing) refreshMonitor(fast = true) }
                }
            }
            main.removeCallbacks(this)
            main.postDelayed(this, 5_000)
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) = refreshMonitor()
    }

    private fun bg(block: () -> Unit) {
        Thread(block).start()
    }

    private fun ui(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    // ── 通用小组件 ──────────────────────────────────────────────────────────
    private fun rounded(color: Int, radius: Int = 16) = GradientDrawable().apply {
        cornerRadius = px(radius).toFloat()
        setColor(color)
    }

    private fun stroke(color: Int, width: Int = 1, radius: Int = 20, fill: Int = 0) =
        GradientDrawable().apply {
            cornerRadius = px(radius).toFloat()
            setColor(fill)
            setStroke(px(width), color)
        }

    private fun text(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create(typeface, Typeface.BOLD)
    }

    private fun card(parent: LinearLayout, padV: Int = 16): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(pal.surface)
            setPadding(px(16), px(padV), px(16), px(padV))
        }
        parent.addView(c, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(12) })
        return c
    }

    private fun sectionTitle(parent: LinearLayout, title: String, right: String = ""): TextView {
        val rightView = text(12f, pal.textSecondary).apply { text = right; gravity = Gravity.END }
        parent.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(text(15f, pal.textPrimary, true).apply { text = title },
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(rightView)
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(10) })
        return rightView
    }

    private fun chip(label: String, onClick: () -> Unit): TextView =
        text(13f, pal.textSecondary, true).apply {
            text = label
            gravity = Gravity.CENTER
            setPadding(px(14), px(7), px(14), px(7))
            setOnClickListener { onClick() }
            paintChip(this, false)
        }

    private fun paintChip(v: TextView, on: Boolean) {
        v.background = if (on) rounded(pal.series, 20) else stroke(pal.neutral, 1, 20)
        v.setTextColor(if (on) 0xFFFFFFFF.toInt() else pal.textSecondary)
    }

    private fun button(label: String, primary: Boolean = false, onClick: () -> Unit) =
        text(14f, if (primary) 0xFFFFFFFF.toInt() else pal.textPrimary, true).apply {
            text = label
            gravity = Gravity.CENTER
            setPadding(px(16), px(11), px(16), px(11))
            background = if (primary) rounded(pal.series, 22) else stroke(pal.neutral, 1, 22)
            setOnClickListener { onClick() }
        }

    private fun row(vertical: Boolean = false) = LinearLayout(this).apply {
        orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = if (vertical) Gravity.NO_GRAVITY else Gravity.CENTER_VERTICAL
    }

    // ── 生命周期 ────────────────────────────────────────────────────────────
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pal = Palette.of(this)
        prefs = Prefs(this)
        Monitor.init(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.page)
        }
        setContentView(root)

        // 顶部标题
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(24), px(20), px(4))
            addView(text(22f, pal.textPrimary, true).apply { text = "FCM 冻结匣" })
            addView(text(12f, pal.textSecondary).apply {
                text = "冻结用 root · 推送统计取自 GMS 的 Mms/GcmService"
            })
        })

        // 页签
        val tabs = row().apply { setPadding(px(16), px(12), px(16), px(8)) }
        for ((i, name) in listOf("监控", "冻结", "设置").withIndex()) {
            val t = text(14f, pal.textSecondary, true).apply {
                text = name
                gravity = Gravity.CENTER
                setPadding(0, px(9), 0, px(9))
                setOnClickListener { select(i) }
            }
            tabs.addView(t, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = if (i < 2) px(6) else 0
            })
            tabViews.add(t)
        }
        root.addView(tabs, LinearLayout.LayoutParams(-1, -2))

        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        panelMonitor = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panelFreeze = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panelSettings = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(scroll(panelMonitor))
        content.addView(scroll(panelFreeze))
        content.addView(scroll(panelSettings))

        buildMonitor()
        buildFreeze()
        buildSettings()
        // 支持 adb/intent 直达：am start -n .../.MainActivity --ei tab 1
        val wantTab = intent?.getIntExtra("tab", 0) ?: 0
        select(if (wantTab in 0..2) wantTab else 0)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        val filterIntent = IntentFilter(MonitorService.ACTION_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filterIntent, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(stateReceiver, filterIntent)
        }

        bg {
            val ok = Shell.hasRoot()
            ui {
                rootOk = ok
                if (!ok) toast("未取得 root：请在 KernelSU / Magisk 里给「FCM 冻结匣」授权")
                refreshMonitor()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 进程被杀 / App 升级后服务可能已经没了：直接问系统，死了就拉起来
        if (prefs.monitorOn && !serviceAlive()) {
            try {
                MonitorService.start(this)
            } catch (_: Exception) {
            }
        }
        refreshMonitor()
        main.removeCallbacks(uiTick)
        if (prefs.monitorOn) main.postDelayed(uiTick, 1_500)
        if (tab == 1 && !appsLoaded) loadApps()
    }

    override fun onPause() {
        main.removeCallbacks(uiTick)
        super.onPause()
    }

    override fun onDestroy() {
        main.removeCallbacks(uiTick)
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun scroll(child: View) = ScrollView(this).apply {
        isFillViewport = true
        setPadding(px(16), 0, px(16), px(24))
        clipToPadding = false
        addView(child, FrameLayout.LayoutParams(-1, -2))
        visibility = View.GONE
    }

    private fun select(i: Int) {
        tab = i
        val panels = listOf(panelMonitor, panelFreeze, panelSettings)
        for ((idx, p) in panels.withIndex()) {
            (p.parent as View).visibility = if (idx == i) View.VISIBLE else View.GONE
            val t = tabViews[idx]
            t.background = if (idx == i) rounded(pal.surface, 14) else null
            t.setTextColor(if (idx == i) pal.textPrimary else pal.textSecondary)
        }
        when (i) {
            0 -> refreshMonitor()
            1 -> if (!appsLoaded) loadApps() else {
                renderGmsGroup()
                renderList()
            }
            2 -> refreshSettings()
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** 自己的前台服务还在不在（getRunningServices 对调用方自己的服务仍然有效）。 */
    private fun serviceAlive(): Boolean = try {
        val am = getSystemService(android.app.ActivityManager::class.java)
        am.getRunningServices(40).any { it.service.packageName == packageName }
    } catch (e: Exception) {
        false
    }

    // ── 监控页 ──────────────────────────────────────────────────────────────
    private lateinit var statusBadge: TextView
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusFoot: TextView
    private lateinit var tilePush: TextView
    private lateinit var tileClose: TextView
    private lateinit var tileUnblock: TextView
    private lateinit var recentBox: LinearLayout
    private lateinit var logBox: TextView
    private lateinit var monitorBtn: TextView
    private lateinit var fcmBox: LinearLayout
    private lateinit var fcmSummary: TextView

    private fun tile(parent: LinearLayout): TextView {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(pal.surface)
            setPadding(px(12), px(14), px(12), px(14))
            gravity = Gravity.CENTER
        }
        val num = text(26f, pal.textPrimary, true).apply {
            text = "—"
            gravity = Gravity.CENTER
        }
        box.addView(num)
        box.addView(text(12f, pal.textSecondary).apply { gravity = Gravity.CENTER })
        parent.addView(box, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(8) })
        return num
    }

    private fun tileLabel(parent: LinearLayout, label: String) {
        (parent.getChildAt(parent.childCount - 1) as LinearLayout).getChildAt(1).let {
            (it as TextView).text = label
        }
    }

    private fun buildMonitor() {
        val p = panelMonitor

        val sc = card(p)
        statusBadge = text(13f, pal.critical, true).apply { text = "●" }
        statusTitle = text(18f, pal.textPrimary, true).apply { text = "正在读取…" }
        sc.addView(row().apply {
            addView(statusBadge)
            addView(statusTitle, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(6) })
        })
        statusDetail = text(12f, pal.textSecondary).apply { text = "—" }
        sc.addView(statusDetail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(6) })
        statusFoot = text(11f, pal.textSecondary).apply { text = "" }
        sc.addView(statusFoot, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) })

        val tiles = row().apply { setPadding(0, px(12), 0, 0) }
        tilePush = tile(tiles)
        tileLabel(tiles, "今日推送")
        tileClose = tile(tiles)
        tileLabel(tiles, "今日断线")
        tileUnblock = tile(tiles)
        tileLabel(tiles, "自动放开拦截")
        (tiles.getChildAt(2).layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        p.addView(tiles, LinearLayout.LayoutParams(-1, -2))

        val actions = row().apply { setPadding(0, px(12), 0, 0) }
        monitorBtn = button(if (prefs.monitorOn) "停止监控" else "开始监控", primary = true) {
            if (prefs.monitorOn) {
                MonitorService.stop(this)
                prefs.monitorOn = false
                toast("已停止监控")
            } else {
                MonitorService.start(this)
                prefs.monitorOn = true
                toast("已开始监控，每 3 分钟检查一次")
            }
            refreshMonitor()
        }
        actions.addView(monitorBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(8) })
        actions.addView(button("立即检查") {
            if (!prefs.monitorOn) {
                MonitorService.start(this)
                prefs.monitorOn = true
            } else {
                MonitorService.start(this)
            }
            toast("正在检查…")
        }, LinearLayout.LayoutParams(0, -2, 1f))
        p.addView(actions, LinearLayout.LayoutParams(-1, -2))

        val rc = card(p)
        sectionTitle(rc, "最近推送")
        recentBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rc.addView(recentBox, LinearLayout.LayoutParams(-1, -2))

        val fc = card(p)
        fcmSummary = sectionTitle(fc, "在用的 FCM 应用", "正在检测…")
        val fchips = row().apply { setPadding(0, 0, 0, px(6)) }
        for ((i, name) in listOf("有推送记录", "全部已接入").withIndex()) {
            val c = chip(name) {
                fcmFilter = i
                paintFcmChips()
                renderFcmApps()
            }
            fcmChips.add(c)
            fchips.addView(c, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(6) })
        }
        fc.addView(fchips, LinearLayout.LayoutParams(-1, -2))
        fcmBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fc.addView(fcmBox, LinearLayout.LayoutParams(-1, -2))
        fc.addView(text(11f, pal.textSecondary).apply {
            text = "按应用清单里的 FCM 接收组件判断（c2dm.intent.RECEIVE / firebase.MESSAGING_EVENT）。" +
                "标绿的是最近真的收到过推送的。"
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) })

        val lc = card(p)
        sectionTitle(lc, "日志", "最近 12 条")
        logBox = text(11f, pal.textSecondary).apply {
            typeface = Typeface.MONOSPACE
            text = "—"
        }
        lc.addView(logBox, LinearLayout.LayoutParams(-1, -2))
    }

    private fun refreshMonitor(fast: Boolean = false) {
        val s = Monitor.status
        if (!::statusTitle.isInitialized) return
        val color = pal.level(s.level)
        statusBadge.setTextColor(color)
        statusTitle.text = if (s.ts == 0L) "正在读取…" else s.title
        statusTitle.setTextColor(if (s.ts == 0L) pal.textPrimary else color)

        statusDetail.text = when {
            s.ts == 0L -> "还没有检查记录"
            !s.rootOk -> s.rootError.ifEmpty { "请先在 KernelSU / Magisk 里给本应用授权 root" }
            !s.gcmOk -> s.error.ifEmpty { "读不到 GcmService" }
            s.connected -> buildString {
                append(if (s.host.isNotEmpty()) "${s.host}${if (s.port > 0) ":${s.port}" else ""}" else "已连接")
                if (s.network.isNotEmpty()) append(" · ${s.network}")
                append(if (s.vpn) "（代理）" else "（直连）")
            }
            else -> "GMS 未连接" + if (s.network.isNotEmpty()) "（${s.network}）" else ""
        }

        statusFoot.text = buildString {
            append("三星拦截：")
            append(
                when {
                    !s.samsungPresent -> "非国行固件（无 GmsAlarmManager）"
                    !s.samsungLimit -> "无"
                    s.gmsCanConnect -> "拦截中，已被放开"
                    else -> "拦截中，GMS 仍无法联网"
                }
            )
            append("   root：")
            append(if (s.rootOk) "正常" else "不可用")
            append("\n最后检查：")
            append(if (s.ts == 0L) "—" else s.lastCheck)
        }

        tilePush.text = if (s.ts == 0L) "—" else s.todayPush.toString()
        tileClose.text = if (s.ts == 0L) "—" else s.todayClose.toString()
        tileUnblock.text = if (s.ts == 0L) "—" else s.todayUnblock.toString()

        monitorBtn.text = if (prefs.monitorOn) "停止监控" else "开始监控"

        recentBox.removeAllViews()
        val recent = s.recentPushes
        if (recent.isEmpty()) {
            recentBox.addView(text(12f, pal.textSecondary).apply { text = "今天还没有经 FCM 送达的推送" })
        } else {
            val hm = SimpleDateFormat("HH:mm:ss", Locale.US)
            for (push in recent.reversed()) {
                val bad = push.dropped || push.delayS > 60
                recentBox.addView(row().apply {
                    setPadding(0, px(5), 0, px(5))
                    addView(text(12f, if (bad) pal.critical else pal.textSecondary).apply {
                        text = hm.format(Date(push.t))
                    }, LinearLayout.LayoutParams(px(66), -2))
                    val ic = appIcon(push.pkg)
                    if (ic != null) {
                        addView(ImageView(this@MainActivity).apply { setImageDrawable(ic) },
                            LinearLayout.LayoutParams(px(18), px(18)).apply { marginEnd = px(8) })
                    }
                    addView(text(12f, pal.textPrimary).apply {
                        text = appLabel(push.pkg)
                        maxLines = 1
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(text(12f, if (bad) pal.critical else pal.textSecondary).apply {
                        text = if (push.dropped) "被丢弃" else "%.1fs".format(push.delayS)
                    })
                })
            }
        }

        if (!fast) {
            ensureFcmScan()
            renderFcmApps()
        }

        val logs = Monitor.logs()
        logBox.text = if (logs.isEmpty()) "—" else logs.takeLast(12).joinToString("\n")
    }

    private val labelCache = HashMap<String, String>()
    private val iconCache = HashMap<String, Drawable?>()

    private fun appLabel(pkg: String): String {
        labelCache[pkg]?.let { return it }
        val label = try {
            packageManager.getApplicationInfo(pkg, 0).let {
                packageManager.getApplicationLabel(it).toString()
            }
        } catch (e: Exception) {
            pkg.substringAfterLast('.')
        }
        labelCache[pkg] = label
        return label
    }

    private fun appIcon(pkg: String): Drawable? {
        if (iconCache.containsKey(pkg)) return iconCache[pkg]
        val d = try {
            packageManager.getApplicationIcon(pkg)
        } catch (e: Exception) {
            null
        }
        iconCache[pkg] = d
        return d
    }

    private fun ensureFcmScan() {
        if (fcmScanning) return
        if (fcmApps.isNotEmpty() && System.currentTimeMillis() - fcmScannedAt < 10 * 60_000L) return
        fcmScanning = true
        val pm = packageManager
        bg {
            val list = FcmApps.scan(pm)
            ui {
                fcmApps = list
                fcmScannedAt = System.currentTimeMillis()
                fcmScanning = false
                renderFcmApps()
            }
        }
    }

    private fun renderFcmApps() {
        if (!::fcmBox.isInitialized) return
        fcmBox.removeAllViews()
        if (fcmApps.isEmpty()) {
            fcmSummary.text = if (fcmScanning) "正在检测…" else "没有检测到接入 FCM 的应用"
            return
        }

        val today = History.startOfToday()
        val stats = Monitor.pushStats(this, today)
        val active = fcmApps.count { (stats[it.pkg]?.get(0) ?: 0L) > 0L }
        val withPush = fcmApps.filter { (stats[it.pkg]?.get(1) ?: 0L) > 0L }

        val pool = if (fcmFilter == 0) withPush else fcmApps
        fcmSummary.text = if (fcmFilter == 0) {
            "有推送记录 ${withPush.size} 个 · 已接入共 ${fcmApps.size} 个"
        } else {
            "已接入 ${fcmApps.size} 个 · 今日有推送 $active 个"
        }
        if (pool.isEmpty()) {
            fcmBox.addView(text(12f, pal.textSecondary).apply {
                text = "最近 48 小时没有应用收到 FCM 推送"
            })
            paintFcmChips()
            return
        }

        // 今日有条数的排前面，其次按最近一条时间，最后按名称
        val sorted = pool.sortedWith(
            compareByDescending<FcmApps.App> { stats[it.pkg]?.get(0) ?: 0L }
                .thenByDescending { stats[it.pkg]?.get(1) ?: 0L }
                .thenBy { it.label.lowercase() }
        )

        val hm = SimpleDateFormat("HH:mm", Locale.US)
        val dm = SimpleDateFormat("MM-dd HH:mm", Locale.US)
        val todayStart = today

        for (app in sorted.take(80)) {
            val st = stats[app.pkg]
            val cnt = st?.get(0) ?: 0L
            val last = st?.get(1) ?: 0L
            val hot = cnt > 0L
            val right = when {
                cnt > 0L -> "今日 $cnt 条"
                last >= todayStart -> "今日 0 条"
                last > 0L -> "最近 " + dm.format(Date(last))
                else -> "未收到"
            }
            fcmBox.addView(row().apply {
                setPadding(0, px(5), 0, px(5))
                val ic = app.icon
                if (ic != null) {
                    addView(ImageView(this@MainActivity).apply { setImageDrawable(ic) },
                        LinearLayout.LayoutParams(px(20), px(20)).apply { marginEnd = px(8) })
                }
                addView(text(12f, pal.textPrimary).apply {
                    text = app.label
                    maxLines = 1
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(text(11f, if (hot) pal.good else pal.textSecondary).apply {
                    text = right
                })
            })
        }
        if (sorted.size > 80) {
            fcmBox.addView(text(11f, pal.textSecondary).apply {
                text = "还有 ${sorted.size - 80} 个未显示"
            })
        }
        paintFcmChips()
    }

    private fun paintFcmChips() {
        for ((i, v) in fcmChips.withIndex()) paintChip(v, i == fcmFilter)
    }

    // ── 冻结页 ──────────────────────────────────────────────────────────────
    private fun buildFreeze() {
        val p = panelFreeze

        val header = card(p)
        freezeSummary = text(14f, pal.textPrimary, true).apply { text = "已冻结 0 个" }
        header.addView(freezeSummary)

        val modeRow = row().apply { setPadding(0, px(10), 0, 0) }
        modeRow.addView(text(12f, pal.textSecondary).apply { text = "冻结方式" },
            LinearLayout.LayoutParams(0, -2, 1f).also { it.gravity = Gravity.CENTER_VERTICAL })
        for (m in FreezeMode.entries) {
            val c = chip(m.label) { setMode(m) }
            modeChips.add(c)
            modeRow.addView(c, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(6) })
        }
        header.addView(modeRow)

        header.addView(text(11f, pal.textSecondary).apply {
            text = "挂起：可逆、保留数据（Android 12+）。禁用：老系统退路，会从桌面隐藏。"
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) })

        // ── GMS 分组 ──
        val gcard = card(p)
        gmsSummary = sectionTitle(gcard, "GMS 相关组件", "正在读取…")
        gmsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        gcard.addView(gmsContainer, LinearLayout.LayoutParams(-1, -2))
        gcard.addView(button("冻结全部推荐项") { freezeRecommended() },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10) })
        gcard.addView(text(11f, pal.textSecondary).apply {
            text = "「推荐冻结」都是纯后台、冻了没感觉的；Play 服务本体永远不冻，否则推送会断。"
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) })

        val search = EditText(this).apply {
            hint = "搜索应用名 / 包名"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 14f
            setTextColor(pal.textPrimary)
            setHintTextColor(pal.textSecondary)
            setBackground(rounded(pal.surface, 14))
            setPadding(px(12), px(10), px(12), px(10))
            addTextChangedListenerSimple { s ->
                query = s
                main.removeCallbacks(renderTick)
                main.postDelayed(renderTick, 220)
            }
        }
        p.addView(search, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = px(12)
        })

        val chips = row().apply { setPadding(0, px(10), 0, px(4)) }
        for ((i, name) in listOf("用户应用", "全部", "已冻结").withIndex()) {
            val c = chip(name) {
                filter = i
                for ((idx, v) in filterChips.withIndex()) paintChip(v, idx == filter)
                renderList()
            }
            filterChips.add(c)
            chips.addView(c, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(6) })
        }
        p.addView(chips, LinearLayout.LayoutParams(-1, -2))

        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        p.addView(listContainer, LinearLayout.LayoutParams(-1, -2))

        val actions = row().apply { setPadding(0, px(12), 0, 0) }
        actions.addView(button("重新应用全部冻结") { reapply() },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(8) })
        actions.addView(button("全部解冻") { unfreezeAll() }, LinearLayout.LayoutParams(0, -2, 1f))
        p.addView(actions, LinearLayout.LayoutParams(-1, -2))

        syncModeChips()
        for ((idx, v) in filterChips.withIndex()) paintChip(v, idx == filter)
    }

    private val renderTick = Runnable { renderList() }

    private fun EditText.addTextChangedListenerSimple(onChange: (String) -> Unit) {
        addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                onChange(s?.toString().orEmpty())
            }
        })
    }

    private fun syncModeChips() {
        for ((idx, c) in modeChips.withIndex()) paintChip(c, idx == prefs.mode.ordinal)
    }

    private fun setMode(m: FreezeMode) {
        if (m == prefs.mode) return
        prefs.mode = m
        syncModeChips()
        toast("之后的冻结用「${m.label}」；已冻结的保持不变，可点『重新应用全部冻结』统一")
        if (tab == 1) renderList()
    }

    private fun loadApps() {
        if (appsLoading) return
        appsLoading = true
        listContainer.removeAllViews()
        listContainer.addView(text(12f, pal.textSecondary).apply { text = "正在读取应用列表…" })
        bg {
            val pm = packageManager
            val list = ArrayList<Entry>()
            for (ai in pm.getInstalledApplications(0)) {
                if (ai.packageName == packageName) continue
                val label = try {
                    pm.getApplicationLabel(ai).toString()
                } catch (e: Exception) {
                    ai.packageName
                }
                val icon = try {
                    pm.getApplicationIcon(ai)
                } catch (e: Exception) {
                    null
                }
                val system = (ai.flags and (ApplicationInfo.FLAG_SYSTEM or
                    ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                list.add(Entry(ai.packageName, label, system, icon))
            }
            val frozenNow = prefs.frozen()
            list.sortWith(
                compareBy<Entry> { if (frozenNow.contains(it.pkg)) 0 else 1 }
                    .thenBy { it.label.lowercase() }
            )
            val gms = GmsGroup.scan(pm)
            Monitor.log(
                this,
                "GMS 组：已装 ${gms.size} 个（推荐冻结 ${gms.count { it.tier == GmsGroup.Tier.FREEZE }} 个）"
            )
            ui {
                entries = list
                gmsItems = gms
                appsLoaded = true
                appsLoading = false
                renderGmsGroup()
                renderList()
            }
        }
    }

    private fun filtered(): List<Entry> {
        val q = query.trim().lowercase()
        val fr = prefs.frozen()
        return entries.filter { e ->
            val byFilter = when (filter) {
                0 -> !e.system
                1 -> true
                else -> fr.contains(e.pkg)
            }
            byFilter && (q.isEmpty() || e.label.lowercase().contains(q) ||
                e.pkg.lowercase().contains(q))
        }
    }

    private fun renderGmsGroup() {
        if (!::gmsContainer.isInitialized) return
        gmsContainer.removeAllViews()
        val fr = prefs.frozen()
        val rec = gmsItems.count { it.tier == GmsGroup.Tier.FREEZE }
        gmsSummary.text = if (gmsItems.isEmpty()) "正在读取…" else "已装 ${gmsItems.size} 个 · 推荐冻结 $rec 个"
        if (gmsItems.isEmpty()) {
            gmsContainer.addView(text(12f, pal.textSecondary).apply { text = "正在读取组件列表…" })
            return
        }
        for (item in gmsItems) gmsContainer.addView(gmsRow(item, fr.contains(item.pkg)))
    }

    private fun gmsRow(item: GmsGroup.Item, frozenNow: Boolean): View {
        val r = row().apply {
            background = rounded(pal.surfaceAlt, 14)
            setPadding(px(12), px(10), px(12), px(10))
        }
        r.addView(ImageView(this).apply {
            setImageDrawable(item.icon)
            alpha = if (frozenNow) 0.45f else 1f
        }, LinearLayout.LayoutParams(px(32), px(32)).apply { marginEnd = px(10) })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleRow = row()
        titleRow.addView(text(14f, pal.textPrimary).apply {
            text = item.title
            maxLines = 1
        }, LinearLayout.LayoutParams(-2, -2))
        titleRow.addView(text(10f, 0xFFFFFFFF.toInt(), true).apply {
            text = item.tier.label
            setPadding(px(6), px(2), px(6), px(2))
            background = rounded(
                when (item.tier) {
                    GmsGroup.Tier.FREEZE -> pal.good
                    GmsGroup.Tier.KEEP -> pal.critical
                    GmsGroup.Tier.OPTIONAL -> pal.textSecondary
                }, 6
            )
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(6) })
        col.addView(titleRow)
        col.addView(text(11f, pal.textSecondary).apply {
            text = item.why
            maxLines = 2
        })
        r.addView(col, LinearLayout.LayoutParams(0, -2, 1f))

        val sw = Switch(this).apply { isChecked = frozenNow }
        sw.setOnCheckedChangeListener { _, checked -> applyBool(item.title, item.pkg, checked, sw) }
        r.addView(sw)

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(r, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(6) })
        }
    }

    private fun freezeRecommended() {
        val targets = gmsItems.filter { it.tier == GmsGroup.Tier.FREEZE && !prefs.isFrozen(it.pkg) }
        if (targets.isEmpty()) {
            toast("推荐项都已经冻上了")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("冻结 ${targets.size} 个推荐项")
            .setMessage(targets.joinToString("\n") { "· ${it.title}" })
            .setNegativeButton("取消", null)
            .setPositiveButton("冻结") { _, _ ->
                bg {
                    var ok = 0
                    for (item in targets) {
                        if (Freezer.set(item.pkg, true, prefs.mode) == null) {
                            prefs.setFrozen(item.pkg, true)
                            ok++
                        }
                    }
                    Monitor.log(this, "冻结 GMS 推荐项：$ok/${targets.size}")
                    ui {
                        toast("已冻结 $ok 个")
                        renderGmsGroup()
                        renderList()
                    }
                }
            }
            .show()
    }

    private fun renderList() {
        if (!::listContainer.isInitialized) return
        listContainer.removeAllViews()
        val fr = prefs.frozen()
        freezeSummary.text = buildString {
            append("已冻结 ${fr.size} 个 · ${prefs.mode.label}模式")
            append(
                if (prefs.autoFreeze)
                    " · 自动冻结：开（闲置 ${prefs.idleMinutes} 分钟 / ${if (prefs.autoMode == Guard.MODE_STOP) "杀后台" else "挂起"}）"
                else " · 自动冻结：关"
            )
        }

        val list = filtered()
        if (list.isEmpty()) {
            listContainer.addView(text(12f, pal.textSecondary).apply {
                text = if (entries.isEmpty()) "正在读取应用列表…" else "没有匹配的应用"
                setPadding(0, px(8), 0, px(8))
            })
            return
        }

        val shown = list.take(400)
        for (e in shown) {
            listContainer.addView(buildRow(e, fr.contains(e.pkg)))
        }
        if (list.size > shown.size) {
            listContainer.addView(text(12f, pal.textSecondary).apply {
                text = "还有 ${list.size - shown.size} 个未显示，用搜索缩小范围"
                setPadding(0, px(8), 0, px(8))
            })
        }
    }

    private fun buildRow(e: Entry, frozenNow: Boolean): View {
        val r = row().apply {
            background = rounded(pal.surface, 14)
            setPadding(px(12), px(10), px(12), px(10))
        }
        val lp = LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(6) }

        r.addView(ImageView(this).apply {
            setImageDrawable(e.icon)
            alpha = if (frozenNow) 0.45f else 1f
        }, LinearLayout.LayoutParams(px(36), px(36)).apply { marginEnd = px(10) })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(14f, pal.textPrimary).apply {
            text = e.label
            maxLines = 1
        })
        col.addView(text(11f, pal.textSecondary).apply {
            text = e.pkg + if (e.system) "  · 系统" else ""
            maxLines = 1
        })
        r.addView(col, LinearLayout.LayoutParams(0, -2, 1f))

        val sw = Switch(this).apply {
            isChecked = frozenNow
        }
        sw.setOnCheckedChangeListener { _, checked -> toggle(e, checked, sw) }
        r.addView(sw)

        r.layoutParams = lp
        return r
    }

    private fun toggle(e: Entry, want: Boolean, sw: Switch) =
        applyBool(e.label, e.pkg, want, sw)

    private fun applyBool(label: String, pkg: String, want: Boolean, sw: Switch) {
        Freezer.protectedReason(pkg)?.let { why ->
            if (want) {
                sw.isChecked = false
                showConfirm(label, why)
                return
            }
        }
        sw.isEnabled = false
        bg {
            val err = Freezer.set(pkg, want, prefs.mode)
            ui {
                sw.isEnabled = true
                if (err == null) {
                    prefs.setFrozen(pkg, want)
                    Monitor.log(this, "${if (want) "冻结" else "解冻"} $pkg（${prefs.mode.label}）")
                    if (want) sw.isChecked = true
                    renderList()
                    renderGmsGroup()
                } else {
                    sw.isChecked = !want
                    toast("$label：$err")
                }
            }
        }
    }

    private fun showConfirm(title: String, msg: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun reapply() {
        toast("正在按清单重新应用…")
        bg {
            val msg = Freezer.applyAll(prefs)
            Monitor.log(this, "重新应用冻结：$msg")
            ui {
                toast(msg)
                renderGmsGroup()
                renderList()
            }
        }
    }

    private fun unfreezeAll() {
        val want = prefs.frozen()
        if (want.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("解冻全部")
            .setMessage("将解冻 ${want.size} 个应用。")
            .setNegativeButton("取消", null)
            .setPositiveButton("解冻") { _, _ ->
                bg {
                    var ok = 0
                    for (pkg in want) {
                        if (Freezer.set(pkg, false, prefs.mode) == null) ok++
                    }
                    prefs.replaceFrozen(emptyList())
                    Monitor.log(this, "全部解冻：恢复 $ok 个")
                    ui {
                        toast("已解冻 $ok 个")
                        renderGmsGroup()
                        renderList()
                    }
                }
            }
            .show()
    }

    // ── 设置页 ──────────────────────────────────────────────────────────────
    private fun buildSettings() {
        val p = panelSettings
        val c = card(p)
        sectionTitle(c, "监控")

        c.addView(switchRow("自动放开三星拦截", "检测到 GMS 被切断联网时，以 system 身份重新放开", prefs.autoUnblock) {
            prefs.autoUnblock = it
        })
        c.addView(switchRow("开机自动启动", "重启后自动恢复监控与冻结清单", prefs.autoStart) {
            prefs.autoStart = it
        })
        c.addView(switchRow("防火墙兜底放行", "在 firewall_f 最前面放行 53 / 5228-5230（会改整机防火墙）", prefs.firewall) { on ->
            prefs.firewall = on
            bg {
                val n = if (on) Samsung.ensureFirewall() else -1
                if (!on) Samsung.clearFirewall()
                ui {
                    if (on) toast(if (n >= 0) "已写入放行规则（新增 $n 条）" else "这台机器没有 firewall_f 链")
                    else toast("已清除放行规则")
                }
            }
        })

        // ── 自动冻结 ──
        val ca = card(p)
        sectionTitle(ca, "自动冻结")
        ca.addView(switchRow(
            "闲置后自动冻上",
            "清单里的应用在后台闲置后自动冻结；你一点它就自动解冻并打开",
            prefs.autoFreeze
        ) { on ->
            prefs.autoFreeze = on
            if (on) {
                if (!prefs.monitorOn) {
                    MonitorService.start(this)
                    prefs.monitorOn = true
                }
                Guard.start(this, prefs)
                toast("已开启：闲置 ${prefs.idleMinutes} 分钟后自动冻结")
            } else {
                Guard.stop()
                toast("已关闭自动冻结")
            }
        })

        val idleValues = listOf(1, 5, 15)
        val idleChips = ArrayList<TextView>()
        val modeValues = listOf(Guard.MODE_SUSPEND, Guard.MODE_STOP)
        val modeTexts = listOf("挂起", "杀后台")
        val modeChipsA = ArrayList<TextView>()

        fun paintAutoChips() {
            for ((i, v) in idleChips.withIndex()) paintChip(v, idleValues[i] == prefs.idleMinutes)
            for ((i, v) in modeChipsA.withIndex()) paintChip(v, modeValues[i] == prefs.autoMode)
        }

        val idleRow = row().apply { setPadding(0, px(10), 0, 0) }
        idleRow.addView(text(12f, pal.textSecondary).apply { text = "闲置时长" },
            LinearLayout.LayoutParams(0, -2, 1f).apply { gravity = Gravity.CENTER_VERTICAL })
        for (m in idleValues) {
            val chipView = chip("$m 分钟") {
                prefs.idleMinutes = m
                paintAutoChips()
            }
            idleChips.add(chipView)
            idleRow.addView(chipView, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(6) })
        }
        ca.addView(idleRow)

        val modeRowA = row().apply { setPadding(0, px(10), 0, 0) }
        modeRowA.addView(text(12f, pal.textSecondary).apply { text = "方式" },
            LinearLayout.LayoutParams(0, -2, 1f).apply { gravity = Gravity.CENTER_VERTICAL })
        for ((i, m) in modeValues.withIndex()) {
            val chipView = chip(modeTexts[i]) {
                prefs.autoMode = m
                paintAutoChips()
                toast(
                    if (m == Guard.MODE_STOP) "杀后台：点图标直接冷启动，零等待"
                    else "挂起：点图标时系统会先弹一下「应用已暂停」，我们随即解冻并打开它"
                )
            }
            modeChipsA.add(chipView)
            modeRowA.addView(chipView, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(6) })
        }
        ca.addView(modeRowA)

        ca.addView(text(11f, pal.textSecondary).apply {
            text = "「杀后台」只结束进程、不改应用状态，点击即刻冷启动，最省心；" +
                "「挂起」用 pm suspend，冻结更彻底，但系统会先拦一次启动（本应用会立刻解冻并关掉提示页）。"
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) })
        paintAutoChips()

        val c2 = card(p)
        sectionTitle(c2, "工具")
        c2.addView(button("清除防火墙放行规则") {
            bg {
                val n = Samsung.clearFirewall()
                ui { toast("删除了 $n 条规则") }
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(4) })
        c2.addView(button("忽略电池优化（避免后台被杀）") {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Exception) {
                toast("打不开系统设置页")
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) })
        c2.addView(button("重新验证 root") {
            bg {
                val ok = Shell.hasRoot()
                ui {
                    rootOk = ok
                    toast(if (ok) "root 正常" else "root 不可用")
                    refreshMonitor()
                }
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) })

        val c3 = card(p)
        sectionTitle(c3, "关于")
        c3.addView(text(12f, pal.textSecondary).apply {
            text = "冻结与监控都通过 root shell 完成，不依赖 Xposed。\n\n" +
                "推送统计来自 `dumpsys activity service com.google.android.gms/.gcm.GcmService`：\n" +
                "· 今日推送 = 今天收到的 FCM 消息条数\n" +
                "· 今日断线 = 今天 GMS 长连接被断开/重连的次数\n" +
                "· 自动放开拦截 = 今天本 App 把三星防火墙重新放开 GMS 联网的次数\n\n" +
                "延迟统计来自消息 ID 里的服务器时间戳（微秒）。\n" +
                "本 App 不修改系统分区；防火墙规则与联网放行都在运行时生效，重启即还原。" +
                "\n\n参考实现：fcm-keeper（MIT）"
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(4) })
    }

    private fun switchRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        val r = row().apply {
            background = rounded(pal.surfaceAlt, 14)
            setPadding(px(12), px(10), px(12), px(10))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(14f, pal.textPrimary).apply { text = title })
        col.addView(text(11f, pal.textSecondary).apply { text = desc })
        r.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        val sw = Switch(this).apply { isChecked = checked }
        sw.setOnCheckedChangeListener { _, on -> onChange(on) }
        r.addView(sw)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(r, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) })
        }
    }

    private fun refreshSettings() {
        // 设置页是常驻视图，开关状态由控件自己维护，这里只重绘可见性即可
    }
}
