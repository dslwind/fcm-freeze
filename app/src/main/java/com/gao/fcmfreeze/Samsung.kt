package com.gao.fcmfreeze

data class GmsAlarm(
    val present: Boolean = false,
    val limit: Boolean = false,
    val charging: Boolean = false,
    val gmsUid: Int = 0,
    val uids: List<Int> = emptyList(),
)

/**
 * 三星国行 GmsAlarmManager 的识别与"放开联网"。
 *
 * 原理（来自 fcm-keeper 的 docs/how-it-works.md）：当系统区域是中国、默认卡是中国 SIM、
 * 访问不了 google.com、并且**没在充电**时，system_server 会用
 * INetworkManagementService.setFirewallRuleWifi/MobileData(uid, false) 切断 GMS 等应用的联网。
 * 这里以 system uid（1000）调同一个 binder 事务把 uid 放开，不伪造充电状态，也不影响其他应用。
 *
 * 事务码 91 / 92 是当前固件上的值；三星改号后会失败，日志里会明确写出。
 */
object Samsung {

    private const val TX_FIREWALL_WIFI = 91
    private const val TX_FIREWALL_MOBILE = 92

    /** 探针：国内可达的地址，用来判断某个 uid 是否真的被拦。 */
    private const val PROBE_ADDR = "223.5.5.5"
    private const val PROBE_PORT = "443"

    private val PARCEL_OK = Regex("""Parcel\(\s*00000000\s+'\.\.\.\.'\s*\)""")
    private val GA_BOOL = Regex("""^\s*(isGmsNetWorkLimt|isCharging):(true|false)""")
    private val GA_UID =
        Regex("""^\s*(mGmsPkgUid|mConfigupdaterUid|mGoogleCalendarUid|MultiUidList):\s*(\d+)""")

    fun parse(dumpsysAlarm: String): GmsAlarm {
        var present = false
        var limit = false
        var charging = false
        var gmsUid = 0
        val uids = ArrayList<Int>()
        val seen = HashSet<Int>()
        var inside = false

        for (line in dumpsysAlarm.lineSequence()) {
            if (!inside) {
                if (line.contains("<GmsAlarmManager>")) {
                    inside = true
                    present = true
                }
                continue
            }

            val b = GA_BOOL.find(line)
            if (b != null) {
                val v = b.groupValues[2] == "true"
                if (b.groupValues[1] == "isGmsNetWorkLimt") limit = v else charging = v
                continue
            }

            val u = GA_UID.find(line)
            if (u != null) {
                val uid = u.groupValues[2].toIntOrNull() ?: 0
                if (uid > 0 && seen.add(uid)) {
                    uids.add(uid)
                    if (u.groupValues[1] == "mGmsPkgUid") gmsUid = uid
                }
                continue
            }

            // 段落结束：遇到下一个 <xxx> 段
            if (line.contains("<") && line.contains(">")) break
        }
        return GmsAlarm(present, limit, charging, gmsUid, uids)
    }

    fun read(): GmsAlarm {
        val r = Shell.suToFile("/system/bin/dumpsys alarm", 30_000)
        if (r.out.isBlank()) return GmsAlarm()
        return parse(r.out)
    }

    /** 以该 uid 身份去连一个国内地址：连不上说明被防火墙拦了。 */
    fun uidCanConnect(uid: Int): Boolean =
        Shell.asUid(uid, "/system/bin/toybox nc -w 3 -z $PROBE_ADDR $PROBE_PORT", 15_000).ok

    /** 以 system uid 调 binder，放开该 uid 的 Wi-Fi 与移动数据联网。返回 null 表示成功。 */
    fun allowUid(uid: Int): String? {
        for (tx in intArrayOf(TX_FIREWALL_WIFI, TX_FIREWALL_MOBILE)) {
            val r = Shell.asUid(
                1000,
                "/system/bin/service call network_management $tx i32 $uid i32 1",
                15_000,
            )
            if (!r.ok) return "tx $tx: ${r.firstLine()}"
            // 成功返回 Result: Parcel(00000000 '....')；失败会带异常文本
            if (!PARCEL_OK.containsMatchIn(r.out)) return "tx $tx: ${r.firstLine()}"
        }
        return null
    }

    // ── 防火墙兜底 ───────────────────────────────────────────────────────────
    // 三星重建防火墙规则后，在最前面放行 DNS(53) 与 FCM 端口(5228-5230)。
    // 内核没有 xt_owner 无法按 uid 放行，只能按端口。
    private const val FW_CHAIN = "firewall_f"
    private const val FW_COMMENT = "fcm-freeze"

    private val FW_RULES = listOf(
        listOf("-p", "tcp", "--dport", "5228:5230"),
        listOf("-p", "udp", "--dport", "53"),
        listOf("-p", "tcp", "--dport", "53"),
    )

    private fun ruleText(rule: List<String>, forInsert: Boolean): String {
        val head = if (forInsert) "-w -I $FW_CHAIN 1" else "-w -C $FW_CHAIN"
        val tail = rule + listOf("-m", "comment", "--comment", FW_COMMENT, "-j", "RETURN")
        return "$head ${tail.joinToString(" ")}"
    }

    /** 返回补上的条数；-1 表示这台机器没有该防火墙链（非三星国行）。 */
    fun ensureFirewall(): Int {
        var chainExists = false
        var added = 0
        for (bin in listOf("/system/bin/iptables", "/system/bin/ip6tables")) {
            val listing = Shell.su("$bin -w -S $FW_CHAIN", 10_000)
            if (!listing.out.contains(FW_CHAIN)) continue
            chainExists = true
            for (rule in FW_RULES) {
                if (Shell.su("$bin " + ruleText(rule, false), 10_000).ok) continue
                if (Shell.su("$bin " + ruleText(rule, true), 10_000).ok) added++
            }
        }
        return if (chainExists) added else -1
    }

    /** 删除自己加的放行规则，返回删除条数。 */
    fun clearFirewall(): Int {
        var removed = 0
        for (bin in listOf("/system/bin/iptables", "/system/bin/ip6tables")) {
            val listing = Shell.su("$bin -w -S $FW_CHAIN", 10_000).out
            if (!listing.contains(FW_COMMENT)) continue
            for (line in listing.lineSequence()) {
                if (!line.contains(FW_COMMENT)) continue
                if (!line.startsWith("-A ")) continue
                val spec = line.removePrefix("-A $FW_CHAIN ").trim()
                if (spec.isEmpty()) continue
                if (Shell.su("$bin -w -D $FW_CHAIN $spec", 8_000).ok) removed++
            }
        }
        return removed
    }
}
