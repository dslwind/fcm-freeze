package com.gao.fcmfreeze

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * root / 指定 uid 的 shell 执行层。
 * 所有方法都阻塞，必须在后台线程调用（UI 线程会 ANR）。
 *
 * 关于 su 的路径：不同 root 方案放的位置不一样（Magisk 常见 /system/bin/su，
 * 三星 /product/bin/su，KernelSU /data/adb/ksu/bin/su，有些 ROM 在 /debug_ramdisk）。
 * 这里逐个探测并缓存，避免因为 PATH 不全而误判"没有 root"。
 */
object Shell {

    private const val WIDE_PATH =
        "/product/bin:/system/bin:/system/xbin:/vendor/bin:/sbin:/debug_ramdisk:" +
            "/data/adb/ksu/bin:/data/adb/magisk"

    private val SU_CANDIDATES = listOf(
        "/system/bin/su",
        "/product/bin/su",
        "/vendor/bin/su",
        "/sbin/su",
        "/debug_ramdisk/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/magisk/su",
    )

    data class Res(val code: Int, val out: String) {
        val ok: Boolean get() = code == 0
        fun firstLine(): String =
            out.trim().lineSequence().firstOrNull()?.trim()?.take(200).orEmpty()
    }

    data class RootCheck(val ok: Boolean, val su: String?, val detail: String)

    @Volatile
    private var suPath: String? = null

    /** 输出重定向用的临时目录（App 私有 cache），在 Monitor.init 里设置。 */
    @Volatile
    private var tmpDir: File? = null

    private const val MAX_OUT = 8 * 1024 * 1024

    fun init(ctx: Context) {
        tmpDir = ctx.cacheDir
    }

    private fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** 找到可用的 su 并缓存。 */
    fun resolveSu(refresh: Boolean = false): String? {
        if (!refresh) suPath?.let { return it }
        for (p in SU_CANDIDATES) {
            val r = raw("[ -x $p ] && echo yes", 4_000)
            if (r.out.contains("yes")) {
                suPath = p
                return p
            }
        }
        val r = raw("command -v su 2>/dev/null || which su 2>/dev/null", 5_000)
        val found = r.out.trim().lineSequence().firstOrNull { it.startsWith("/") }
        suPath = found
        return found
    }

    /** 已解析到的 su 绝对路径（找不到时退回裸 su）。 */
    fun suBin(): String = resolveSu() ?: "su"

    /** 起一个长驻进程（比如 logcat 流），PATH 与 su 解析和应用内其它调用保持一致。 */
    fun stream(cmd: String): Process? = try {
        ProcessBuilder("/system/bin/sh", "-c", cmd).apply {
            redirectErrorStream(true)
            environment()["PATH"] = WIDE_PATH
        }.start()
    } catch (e: Exception) {
        null
    }

    /** 以 root 执行。 */
    fun su(cmd: String, timeoutMs: Long = 25_000): Res = asUid(null, cmd, timeoutMs)

    /**
     * 以 root 执行，但把输出重定向到文件后再读取。
     *
     * 不能把 `dumpsys alarm` / `dumpsys activity service` 这类系统 dump 的输出接到管道上：
     * 息屏后台时系统会把本进程整个冻结（cgroup freezer），管道没人读，
     * system_server 会**持着服务锁**阻塞在 pipe_write 上（本 App 的超时线程也被一起冻结，救不了），
     * 主线程拿不到锁 → Watchdog 杀掉 system_server → 手机重启。
     * 写普通文件不会反压 system_server，即使本进程被冻结 dump 也能正常结束并释放锁。
     */
    fun suToFile(cmd: String, timeoutMs: Long = 25_000): Res {
        val dir = tmpDir ?: File(System.getProperty("java.io.tmpdir") ?: "/data/local/tmp")
        val out = File(dir, "su_${System.nanoTime()}.txt")
        val bin = resolveSu() ?: "su"
        val line = "$bin -c ${q(cmd)} > ${q(out.absolutePath)} 2>&1"
        val r = raw(line, timeoutMs)
        val text = try {
            if (out.exists()) out.readText() else r.out
        } catch (_: Exception) {
            r.out
        } finally {
            try {
                out.delete()
            } catch (_: Exception) {
            }
        }
        return Res(r.code, text)
    }

    /** 以指定 uid 身份执行（`su <uid> -c`），用于"以 GMS 身份试连"这类探针。 */
    fun asUid(uid: Int?, cmd: String, timeoutMs: Long = 25_000): Res {
        val bin = resolveSu() ?: "su"
        val line = if (uid == null) "$bin -c ${q(cmd)}" else "$bin $uid -c ${q(cmd)}"
        return raw(line, timeoutMs)
    }

    fun raw(cmd: String, timeoutMs: Long = 25_000): Res {
        val p = try {
            ProcessBuilder("/system/bin/sh", "-c", cmd).apply {
                redirectErrorStream(true)
                environment()["PATH"] = WIDE_PATH
            }.start()
        } catch (e: Exception) {
            return Res(-1, "启动失败：${e.message}")
        }

        val sb = StringBuffer()
        val reader = Thread {
            try {
                BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { r ->
                    val buf = CharArray(8192)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        // 超过上限只丢弃，不能 break/关流：否则子进程写满管道会永远阻塞
                        if (sb.length < MAX_OUT) sb.append(buf, 0, n)
                    }
                }
            } catch (_: Exception) {
            }
        }
        reader.isDaemon = true
        reader.start()

        val done = try {
            p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!done) {
            p.destroy()
            return Res(-1, sb.toString() + "\n[命令超时 ${timeoutMs / 1000}s]")
        }
        try {
            reader.join(1500)
        } catch (_: InterruptedException) {
        }
        return Res(p.exitValue(), sb.toString())
    }

    /** 探测 root，失败时给出可读的原因（授权框没点、su 找不到、被拒绝…）。 */
    fun checkRoot(): RootCheck {
        val bin = resolveSu(true)
            ?: return RootCheck(false, null, "找不到 su（常见路径与 PATH 里都没有）")
        val r = raw("$bin -c 'id'", 30_000)
        if (r.out.isBlank() && !r.ok) {
            return RootCheck(false, bin, "su 无响应（$bin），可能授权框还没点或已被拒绝")
        }
        if (!r.out.contains("uid=0")) {
            val why = r.out.trim().lineSequence().firstOrNull()?.take(120)
            return RootCheck(false, bin, "su 未返回 root：$why")
        }
        return RootCheck(true, bin, "root 可用（$bin）")
    }

    fun hasRoot(): Boolean = checkRoot().ok
}
