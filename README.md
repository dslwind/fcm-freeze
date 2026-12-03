# FCM 冻结匣

一个用 root 冻结应用、同时显示 FCM 推送状况的小工具。推送统计的算法来自
[fcm-keeper](https://github.com/Laiqingde/fcm-keeper)（MIT），但整套监控逻辑用 Kotlin 重写进了 App 里，
**不需要再安装那个 Go 守护进程**。

```
监控：今日推送 / 今日断线 / 自动放开拦截 + 连接状态 + 最近推送 + 日志
冻结：按应用勾选，挂起（pm suspend，Android 12+）或禁用（pm disable-user）
自动冻结：闲置 N 分钟冻上，点了自动解冻并拉起
GMS 分组：哪些组件该冻、哪些碰不得，一目了然
在用的 FCM 应用：谁真的接了 FCM、谁真的在收推送
```

## 安装

从 [Releases](../../releases) 下载最新的 `FCM-Freeze-v*.apk` 直接安装（debug 签名，个人自用）。
装好后在 KernelSU / Magisk 里给「FCM 冻结匣」授权 root，打开 App 点「开始监控」。

## 为什么要重写而不直接用 fcm-keeper

fcm-keeper 的那三个数字来自它自己的守护进程：每 3 分钟读一次
`dumpsys activity service com.google.android.gms/.gcm.GcmService`，把解析结果落到
`history.jsonl`（保留 48 小时），App 再按"今天零点"过滤出计数。

这些动作全部是 **root shell + 文本解析**，没有一项需要长期驻留的独立二进制：

| fcm-keeper 的守护进程做什么 | 本 App 怎么替代 |
|---|---|
| `dumpsys activity service …GcmService` 解析长连接 | 前台服务里同样解析（正则与它一致） |
| `dumpsys alarm` 里读 `<GmsAlarmManager>` | 同样解析，拿到 GMS uid 与被拦状态 |
| `service call network_management 91/92 i32 <uid> i32 1` 放开联网 | 同样以 system uid 调用 |
| `history.jsonl` 落盘、48 小时裁剪 | 同构的 JSON Lines，落在 App 私有目录 |
| 每 3 分钟唤醒 | 前台服务 + `AlarmManager.setAndAllowWhileIdle` |

所以本 App 是**自包含**的：装上、给 root、点开始监控就行。

## 三个数字怎么来的

| 指标 | 含义 | 来源 |
|---|---|---|
| 今日推送 | 今天收到多少条经 FCM 送达的推送 | GMS 事件流里 `Received <包名> 0:<16 位消息 id>%`，按事件时间归日 |
| 今日断线 | 今天 GMS 长连接被断开多少次 | 事件流里 `Close …` 行，去重后按时间归日 |
| 自动放开拦截 | 今天本 App 把三星防火墙"放开 GMS 联网"了多少次 | 每次真正执行 `service call … 91/92` 且探针恢复后记一条 |

推送延迟 = 收到时间 − 消息 ID 里内嵌的服务器时间戳（微秒）；超过 60 秒或"被丢弃"会标红。

> GMS 自己在 dumpsys 里只保留约 2 小时事件，所以必须落盘才能跨零点统计 —— 这也是
> `history.jsonl` 存在的唯一理由。熄屏/Doze 时 Alarm 可能被拉到 9~15 分钟一次，
> 但因为时间戳来自消息本体，漏掉的轮次不会丢数据，只是数字刷新得慢一点。

## 冻结

两种方式，可在「冻结」页切换：

| 方式 | 命令 | 特点 |
|---|---|---|
| 挂起（默认） | `pm suspend --user 0 <包>` | Android 12+。可逆、保留数据，应用被置于 suspended 状态，后台任务与网络被切断 |
| 禁用 | `pm disable-user --user 0 <包>` | 老系统退路；会从桌面隐藏图标 |

- 冻结前会先 `am force-stop`，避免进程赖着不走。
- 每次操作后都会回读系统状态校验，校验不过会直接把 `pm` 的报错告诉你。
- 开机 / App 升级后自动按清单重落一遍（有些 ROM 重启会清掉挂起状态）。
- **保护名单**：`android`、`SystemUI`、`Settings`、`Phone`、`com.google.android.gms` 等不允许冻结 ——
  冻了 GMS 就没有 FCM 了，监控和推送会一起失效。

### 为什么是 root 而不是 LSPosed

LSPosed 只能 hook 有意愿被 hook 的进程；要真正"冻结别人"，得 hook `system_server` 里的
ActivityManagerService —— 那是 Thanox 那类系统级框架在做的事，代价是它对每台 ROM 都要适配，
而我们只需要 `pm suspend` 一条命令。所以这里走 root，不引入 Xposed 依赖。

## 自动放开三星拦截

三星国行 `GmsAlarmManager` 在「系统区域中国 + 中国 SIM + 访问不了 google.com + 没在充电」时，
会用 `INetworkManagementService.setFirewallRuleWifi/MobileData(uid, false)` 切断 GMS 等应用的联网。
本 App 以 system uid（1000）调同一个 binder 事务把 uid 放开，不伪造充电状态，也不影响其他 App。

- 探针：以 GMS 的 uid 跑 `toybox nc -w 3 -z 223.5.5.5 443`，连不上才判定"确实被拦"，避免误判。
- 事务码 91 / 92 是当前固件上的值；三星改号后会失败，日志里会写明。
- 可选「防火墙兜底放行」：在 `firewall_f` 最前面放行 53 与 5228-5230。默认关闭 ——
  它会改整机的防火墙链。副作用：被三星禁网的其他 App 也能做 DNS 解析了，但实际连接仍会被拒绝。

## GMS 分组

冻结页顶部有一个「GMS 相关组件」分组，把 GMS 那些周边包集中列出来，按三档标注：

| 标记 | 含义 | 例子 |
|---|---|---|
| 推荐冻结（绿） | 纯后台耗电，冻了没感觉 | Play 商店、位置历史、设备健康服务、日历/联系人同步、配置更新、合作伙伴设置、一次性初始化、备份传输、市场反馈 |
| 按需（灰） | 看你自己用不用 | GSF、Google App、相册、地图、YouTube、Gmail、Gboard |
| 不要冻（红） | 冻了会坏事 | **Play 服务本体（FCM 推送就靠它）**、System WebView、Trichrome 库、Google 安装器、Ext Services |

只显示这台机器上真正装了的包，右上角写「已装 N 个 · 推荐冻结 M 个」，底部有「冻结全部推荐项」一键按钮。

## 在用的 FCM 应用

监控页有一张「在用的 FCM 应用」卡片，默认只列**真的收到过推送**的应用，右上角写清
「有推送记录 N 个 · 已接入共 M 个」；点「全部已接入」可以看完整清单。

接入与否的判据全部来自应用自己的 AndroidManifest，不需要 root、不读运行时不猜：

| 判据 | 说明 |
|---|---|
| `com.google.android.c2dm.intent.RECEIVE` 的 receiver | FCM 的下发通道 |
| `com.google.firebase.MESSAGING_EVENT` 的 service | FirebaseMessagingService |
| 组件类名同时含 `firebase` 与 `messaging`/`iid`/`instanceid`/`c2dm` | 兜底 |
| 申请了 `com.google.android.c2dm.permission.RECEIVE` | 老式声明 |

刻意不用「有 firebase 痕迹」当判据——只接了 Analytics / Crashlytics 的应用会误报。
只挂厂商推送（小米/魅族/华为）而没接 FCM 的应用会被正确排除（实测支付宝就只有 `com.meizu.c2dm`）。

实测一台装了 200+ 应用的机器：接入 70 个，其中真正收到过推送的只有个别几个。

## 自动冻结（闲置就冻，点了就开）

设置页「自动冻结」打开后，引擎开始工作：

1. 起**一条 root logcat 长连接**，同时盯两个源：
   - `wm_set_resumed_activity`（events 缓冲）→ 当前前台是哪个应用
   - `ActivityTaskManager: START u0 {… cmp=pkg/Cls}`（main 缓冲）→ 用户点了哪个应用
2. 清单里的应用在后台闲置超过 N 分钟（默认 1 分钟）且不在前台 → 冻上。
3. 检测到用户点了被冻结的应用 → 立刻解冻、关掉系统提示页、把目标拉起来。

两种手段，推荐「杀后台」：

| 方式 | 实际命令 | 你说"打开软件"时会发生什么 |
|---|---|---|
| 杀后台（推荐） | `am force-stop` | 图标照常在，点击**立刻冷启动**，零等待。只结束进程，不改应用状态 |
| 挂起 | `pm suspend` | 系统会先拦一次启动、弹「应用已暂停」，本应用随即解冻、按掉提示页并打开目标（约 1 秒） |

「挂起」被拦下这件事是系统行为，不是本应用能绕开的：`pm suspend` 的应用在
`ActivityTaskManager` 里会直接 `result code=3`。实测事件日志里仍留有完整的
`START u0 {… cmp=com.android.chrome/…}`，所以能准确知道"用户点的是谁"，再去救援。

**注意**：

- 自动冻结只作用于你的冻结清单，**永远不会冻 `com.google.android.gms`** ——
  冻了 FCM 推送会全部断掉，监控页也就没数据了。
- 被冻/被杀的应用自己也收不到推送，这一点和手动冻结完全一样。
- 熄屏后所有候选应用都会进入闲置倒计时，这是省电的主要来源。

## 命令行直达某一页

```sh
adb shell am start -n com.gao.fcmfreeze/.MainActivity --ei tab 1   # 0=监控 1=冻结 2=设置
```

## 耗电

守护逻辑做了两件刻意的取舍，否则后台会很贵：

1. **闲置判定 10 秒一次，但只在"某个应用刚变成闲置"那一刻动手一次**（`handled` 集合），
   之后不再重复探测。早期版本每 10 秒对清单里每个应用各跑一次
   `dumpsys package | grep` —— 8 个应用就是每分钟 48 次 root shell，已修正。
2. **没有推送事件时几乎不做事**：`logcat` 长连接是流式的，不轮询；3 分钟一轮的检查才读 dumpsys。

### 刷新及时性

「最近推送」的滞后曾经很明显，根因是 Doze：`setAndAllowWhileIdle` 在 Doze 下会被限流到
9~15 分钟才跑一次。现在按屏幕状态分三档：

| 场景 | 刷新方式 | 间隔 |
|---|---|---|
| 盯着推送页看 | 界面内循环直接读 `dumpsys …GcmService` | **5 秒** |
| 亮屏但没开界面 | 前台服务里的轻量循环（只读 GmsService，不碰 dumpsys alarm） | **60 秒**，并且**亮屏那一刻立刻刷一次** |
| 熄屏 / Doze | AlarmManager | 3 分钟（Doze 下会被系统拖到 9~15 分钟） |

熄屏时被拖慢是有意的：那时没人看，省电优先；而且推送时间戳来自消息 ID，
晚一点读到也不会算错延迟，只是列表显示得晚。

### 实测（Galaxy S24 Ultra，Android 16，Magisk root）

用 `/proc/<pid>/stat` 的 CPU 时间 + `dumpsys batterystats` 的每 uid 估算测的：

| 场景 | 每轮 CPU | 频次 | 折算 |
|---|---|---|---|
| 熄屏 / Doze | 0.11 s | 4~6 轮/小时（Doze 限流） | **0.55 mAh/h ≈ 0.011%/h ≈ 0.26%/天** |
| 亮屏、没开界面 | 0.11~0.13 s | 60 轮/小时 | ~6.6 s CPU/h |
| 开着推送页盯着看 | 0.11 s | 720 轮/小时（5 秒一次） | ~79 s CPU/h ≈ 单核 2.2%，此时系统估算 ~2.9 mAh/h |

另外 `logcat` 那条长连接在 idle 时 `top` 显示 **0.0% CPU** —— 它阻塞在读取上，
只有真有事件时才被唤醒。

结论：熄屏静置基本可以忽略（每天千分之几的电）；真正花钱的是"你开着页面看"的时候，
那 5 秒一次的刷新是刻意换及时性的，看不下去可以把间隔改大。


## 构建

```sh
# 需要 JDK 17+、Android SDK（platform 36、build-tools 35+）
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleDebug      # 产物：app/build/outputs/apk/debug/app-debug.apk
```

零第三方运行时依赖：UI 全部原生 View，没有 AppCompat / Compose / 协程。

## 安装使用

1. 装 `app-debug.apk`。
2. 在 KernelSU / Magisk 里给「FCM 冻结匣」授权 root。
3. 打开 App → 监控页点「开始监控」，通知栏会常驻状态。
4. 到冻结页勾选要冻结的应用；顺手把系统的电池优化关掉，避免前台服务被杀。

## 和 fcm-keeper 的关系

- **可以共存**。两者都只是读 dumpsys、调同一个 binder 事务，互不干扰；只是"自动放开拦截"的计数各算各的。
- 本 App **没有**实现 fcm-keeper 的保活部分：心跳（`MCS_HEARTBEAT` 广播）、假在线判定、
  `ss -K` 强制重连、mtalk 地址探测与 hosts 改写。需要"推送 3 分钟内必达"的话，
  那部分还是得用原项目的守护进程；本 App 只负责看和冻。
- 因此：如果你只是为了看数字和冻结，装这一个就够；如果想要"强制重连"级别的保活，两个一起装。

## 注意

- 只在 Galaxy Z Fold8 Ultra（SM-F9760 / Android 17 / KernelSU）这类环境上设计，
  非三星 / 非国行固件时「三星拦截」一栏会显示"无 GmsAlarmManager"，其余功能照常。
- 不修改系统分区：防火墙规则、联网放行都在运行时生效，重启即还原。
- 推送列表只包含经 FCM 送达的推送；微信等自建长连接的消息不会出现在里面。
- 与 Google、三星无关，仅限自己的设备使用。

## 许可

MIT。推送统计的解析规则与三星拦截的分析来自 fcm-keeper（作者 Sl11p），此处按其 MIT 许可使用。
