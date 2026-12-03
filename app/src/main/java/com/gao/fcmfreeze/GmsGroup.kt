package com.gao.fcmfreeze

import android.content.pm.PackageManager
import android.graphics.drawable.Drawable

/**
 * GMS 相关组件分组。
 *
 * 为什么只冻"周围那些"而不是 GMS 本体：FCM 推送完全由 com.google.android.gms 完成，
 * 冻了它推送和监控数字一起没了。真正白耗电的是它旁边这些东西 —— Play 商店、
 * 位置历史、同步适配器、设备健康、配置更新之类。
 */
object GmsGroup {

    /** 三档建议。 */
    enum class Tier(val label: String) {
        FREEZE("推荐冻结"),
        KEEP("不要冻"),
        OPTIONAL("按需"),
    }

    data class Item(
        val pkg: String,
        val title: String,
        val tier: Tier,
        val why: String,
        val label: String,
        val icon: Drawable?,
    )

    private data class Entry(val pkg: String, val title: String, val tier: Tier, val why: String)

    private val CURATED = listOf(
        // ── 绝对不能冻 ──
        Entry(
            "com.google.android.gms", "Google Play 服务", Tier.KEEP,
            "FCM 推送本体，冻了推送全断、监控也没数据"
        ),
        Entry(
            "com.google.android.webview", "Android System WebView", Tier.KEEP,
            "所有应用内网页都靠它，冻了会白屏"
        ),
        Entry(
            "com.google.android.trichromelibrary", "Trichrome 库", Tier.KEEP,
            "WebView 的运行时库"
        ),
        Entry(
            "com.google.android.packageinstaller", "Google 安装器", Tier.KEEP,
            "安装 APK 要用"
        ),
        Entry(
            "com.google.android.modulemetadata", "主组件（模块元数据）", Tier.KEEP,
            "系统模块声明，别动"
        ),
        Entry(
            "com.google.android.ext.services", "Ext Services", Tier.KEEP,
            "通知/自动填充等系统服务"
        ),

        // ── 推荐冻结：纯后台耗电，冻了没感觉 ──
        Entry(
            "com.android.vending", "Google Play 商店", Tier.FREEZE,
            "耗电最明显的一个，装完应用就可以冻上"
        ),
        Entry(
            "com.google.android.gms.location.history", "位置历史", Tier.FREEZE,
            "后台常驻收集位置，本地用不上"
        ),
        Entry(
            "com.google.android.apps.turbo", "设备健康服务", Tier.FREEZE,
            "耗电统计的后台服务，对本机没用"
        ),
        Entry(
            "com.google.android.syncadapters.contacts", "Google 联系人同步", Tier.FREEZE,
            "不用 Google 通讯录就没必要同步"
        ),
        Entry(
            "com.google.android.syncadapters.calendar", "Google 日历同步", Tier.FREEZE,
            "不用 Google 日历就没必要同步"
        ),
        Entry(
            "com.google.android.configupdater", "配置更新", Tier.FREEZE,
            "三星拦截名单里的常客，只在联网拉配置"
        ),
        Entry(
            "com.google.android.partnersetup", "合作伙伴设置", Tier.FREEZE,
            "只在首次开机跑，之后纯占位"
        ),
        Entry(
            "com.google.android.onetimeinitializer", "一次性初始化", Tier.FREEZE,
            "首次开机迁移用，之后没用了"
        ),
        Entry(
            "com.google.android.backuptransport", "备份传输", Tier.FREEZE,
            "本地备份不走它"
        ),
        Entry(
            "com.google.android.feedback", "市场反馈", Tier.FREEZE,
            "内嵌在应用里的反馈通道"
        ),

        // ── 按需：看你自己用不用 ──
        Entry(
            "com.google.android.gsf", "Google 服务框架（GSF）", Tier.OPTIONAL,
            "FCM 不依赖它；但少数应用登录/推送会用到，冻了注意观察"
        ),
        Entry(
            "com.google.android.googlequicksearchbox", "Google App", Tier.OPTIONAL,
            "搜索/语音助手，不用就冻"
        ),
        Entry(
            "com.google.android.apps.photos", "Google 相册", Tier.OPTIONAL, "照片备份"
        ),
        Entry(
            "com.google.android.apps.maps", "Google 地图", Tier.OPTIONAL, "导航"
        ),
        Entry(
            "com.google.android.youtube", "YouTube", Tier.OPTIONAL, "视频"
        ),
        Entry(
            "com.google.android.gm", "Gmail", Tier.OPTIONAL, "邮件"
        ),
        Entry(
            "com.google.android.apps.docs", "Google 云端硬盘", Tier.OPTIONAL, "云盘"
        ),
        Entry(
            "com.google.android.calendar", "Google 日历", Tier.OPTIONAL, "日历"
        ),
        Entry(
            "com.google.android.contacts", "Google 通讯录", Tier.OPTIONAL, "通讯录"
        ),
        Entry(
            "com.google.android.tts", "Google 文字转语音", Tier.OPTIONAL, "朗读引擎"
        ),
        Entry(
            "com.google.android.inputmethod.latin", "Gboard 输入法", Tier.OPTIONAL,
            "如果你在用这个输入法，就别冻"
        ),
    )

    /** 只返回这台机器上确实装了的条目。 */
    fun scan(pm: PackageManager): List<Item> {
        val out = ArrayList<Item>()
        for (e in CURATED) {
            val ai = try {
                pm.getApplicationInfo(e.pkg, 0)
            } catch (ex: Exception) {
                null
            } ?: continue
            val label = try {
                pm.getApplicationLabel(ai).toString()
            } catch (ex: Exception) {
                e.title
            }
            val icon = try {
                pm.getApplicationIcon(ai)
            } catch (ex: Exception) {
                null
            }
            out.add(Item(e.pkg, e.title, e.tier, e.why, label, icon))
        }
        // 推荐冻结的排前面，其次按需，最后是"不要冻"
        return out.sortedBy {
            when (it.tier) {
                Tier.FREEZE -> 0
                Tier.OPTIONAL -> 1
                Tier.KEEP -> 2
            }
        }
    }
}
