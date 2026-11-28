package com.lsddh.imagecompressor

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * FFmpeg 组件的检查 / 下载 / 校验 / 安装 / 回滚。
 *
 * 组件包可以是 zip（内含 `ffmpeg`，也可放在 bin/ 目录），也可以直接是裸 ELF 可执行文件。
 * 更新清单（manifest.json）：
 * {
 *   "component": "ffmpeg",
 *   "version": "8.0.1",
 *   "branch": "8.0",
 *   "abi": "arm64-v8a",
 *   "minSdk": 28,
 *   "url": "https://example.com/ffmpeg-8.0.1-arm64-v8a.zip",
 *   "size": 15309144,
 *   "sha256": "……64 位十六进制……",
 *   "notes": "更新说明"
 * }
 *
 * 安装流程刻意做成「先落盘到 staging → 校验 ELF → 实际执行 -version 验证 → 原子替换」，
 * 任何一步失败都不会破坏当前正在使用的组件。
 */
object ComponentUpdater {

    data class Remote(
        val component: String,
        val version: String,
        val branch: String,
        val abi: String,
        val minSdk: Int,
        val url: String,
        val sha256: String,
        val size: Long,
        val notes: String
    )

    // ------------------------------------------------------------------ 清单

    fun fetchManifest(url: String, timeoutMs: Int = 15000, allowInsecure: Boolean = false): Remote {
        val conn = openFollowing(url, timeoutMs, allowInsecure)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("获取清单失败：HTTP $code")
            val text = conn.inputStream.bufferedReader().use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(4096)
                while (sb.length < 256 * 1024) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }
            val o = try {
                JSONObject(text)
            } catch (e: Throwable) {
                throw IllegalStateException("清单格式错误（不是有效 JSON）：${e.message}")
            }
            return Remote(
                component = o.optString("component", "ffmpeg"),
                version = o.optString("version", "").trim(),
                branch = o.optString("branch", "").trim(),
                abi = o.optString("abi", "").trim(),
                minSdk = o.optInt("minSdk", 0),
                url = o.optString("url", "").trim(),
                sha256 = o.optString("sha256", "").trim().lowercase(),
                size = o.optLong("size", 0L),
                notes = o.optString("notes", "")
            )
        } finally {
            conn.disconnect()
        }
    }

    /** 版本策略 / ABI / 完整性前置校验，返回 null 表示允许安装 */
    fun policyCheck(
        remote: Remote,
        allowNewerBranch: Boolean,
        deviceSdk: Int,
        allowInsecure: Boolean = false
    ): String? {
        if (remote.version.isBlank()) return "清单缺少 version"
        if (remote.abi != FfmpegComponent.ABI) {
            return "组件 ABI 为「${remote.abi.ifBlank { "空" }}」，本机需要 ${FfmpegComponent.ABI}"
        }
        if (remote.minSdk > deviceSdk) {
            return "组件要求 Android API ${remote.minSdk}，当前设备为 API $deviceSdk"
        }
        val urlError = checkUrl(remote.url, allowInsecure)
        if (urlError != null) return urlError
        if (remote.sha256.length != 64 || !remote.sha256.all { it in "0123456789abcdef" }) {
            return "组件缺少有效的 SHA-256 校验值"
        }
        if (remote.branch.isNotBlank() && remote.branch != FfmpegComponent.PINNED_BRANCH && !allowNewerBranch) {
            return "组件 ${remote.version} 属于 ${remote.branch} 分支，超出稳定策略" +
                "（锁定 ${FfmpegComponent.PINNED_BRANCH}.x，不自动跳到过新的版本）。如确需安装，请勾选「允许超前分支」。"
        }
        return null
    }

    /** 下载地址校验：默认必须 HTTPS；勾选调试开关后允许本机地址走 HTTP */
    fun checkUrl(url: String, allowInsecure: Boolean): String? {
        if (url.startsWith("https://")) return null
        if (url.startsWith("http://") && allowInsecure && isLocalHost(url)) return null
        return if (url.startsWith("http://") && !isLocalHost(url)) {
            "组件下载地址必须是 HTTPS（HTTP 仅允许 127.0.0.1 / localhost 调试）"
        } else {
            "组件下载地址必须是 HTTPS"
        }
    }

    private fun isLocalHost(url: String): Boolean {
        val host = try {
            URL(url).host ?: ""
        } catch (_: Throwable) {
            ""
        }
        return host == "127.0.0.1" || host == "localhost"
    }

    // -------------------------------------------------------------- 下载 / 校验

    fun download(
        url: String,
        dest: File,
        expectedSize: Long,
        expectedSha: String,
        allowInsecure: Boolean,
        onProgress: (Long, Long) -> Unit
    ): File {
        val conn = openFollowing(url, 30000, allowInsecure)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("下载失败：HTTP $code")
            val total = if (expectedSize > 0) expectedSize else conn.contentLength.toLong()
            dest.delete()
            var read = 0L
            conn.inputStream.use { ins ->
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        read += n
                        onProgress(read, if (total > 0) total else 0L)
                    }
                }
            }
            if (read <= 0) {
                dest.delete()
                throw IllegalStateException("下载失败：服务器返回空内容")
            }
            if (expectedSize > 0 && dest.length() != expectedSize) {
                val actual = dest.length()
                dest.delete()
                throw IllegalStateException("组件大小不符（期望 $expectedSize，实际 $actual）")
            }
            val sha = sha256(dest)
            if (!sha.equals(expectedSha, ignoreCase = true)) {
                dest.delete()
                throw IllegalStateException("组件 SHA-256 校验失败，已丢弃该文件")
            }
            return dest
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 安装组件到 filesDir/ffmpeg/components/<version>/ffmpeg。
     * 顺序：staging 写入 → ELF 校验 → 实际执行 `-version` → 原子替换旧文件。
     * 任一步失败都会清理 staging，原有可用组件保持不变。
     */
    fun install(ctx: Context, pkg: File, remote: Remote): File {
        val root = FfmpegComponent.componentsDir(ctx)
        val staging = File(root, "_staging").apply { mkdirs() }
        val tmp = File(staging, "ffmpeg-${System.nanoTime()}.tmp")
        try {
            if (isElfFile(pkg)) {
                pkg.inputStream().use { ins ->
                    FileOutputStream(tmp).use { ins.copyTo(it, 128 * 1024) }
                }
            } else {
                extractFfmpeg(pkg, tmp)
            }
            tmp.setExecutable(true, true)

            val elfError = FfmpegComponent.verifyElf(tmp)
            if (elfError.isNotEmpty()) throw IllegalStateException("组件校验失败：$elfError")

            // 真正跑一次 -version：能跑才算可用（Android 10+ 若执行被系统拦截会在这里暴露）
            val running = FfmpegRunner.version(tmp, ctx.cacheDir)
                ?: throw IllegalStateException(
                    "组件已下载并校验，但当前系统不允许执行应用私有目录中的文件（W^X），" +
                        "无法启用；原组件保持不变"
                )
            val runningNorm = normalizeVersion(running)
            if (compareVersion(runningNorm, remote.version) != 0) {
                throw IllegalStateException(
                    "组件实际版本 $running 与清单 ${remote.version} 不一致，已丢弃；原组件保持不变"
                )
            }

            val dir = File(root, remote.version).apply { mkdirs() }
            val target = File(dir, "ffmpeg")
            val backup = File(dir, "ffmpeg.bak")
            backup.delete()
            if (target.exists() && !target.renameTo(backup)) {
                throw IllegalStateException("旧组件备份失败，已中止更新；原组件保持不变")
            }
            if (!tmp.renameTo(target)) {
                if (backup.exists()) backup.renameTo(target)
                throw IllegalStateException("写入组件文件失败；原组件保持不变")
            }
            backup.delete()
            return target
        } finally {
            tmp.delete()
            if (staging.listFiles()?.isEmpty() == true) staging.delete()
        }
    }

    /** 从 zip 中取出 ffmpeg 可执行文件 */
    private fun extractFfmpeg(zip: File, dest: File) {
        ZipFile(zip).use { z ->
            val entry = z.entries().asSequence().firstOrNull {
                val n = it.name
                n == "ffmpeg" || n.endsWith("/ffmpeg") || n.endsWith("bin/ffmpeg")
            } ?: throw IllegalStateException("组件包内未找到 ffmpeg 可执行文件")
            z.getInputStream(entry).use { ins ->
                FileOutputStream(dest).use { ins.copyTo(it, 128 * 1024) }
            }
        }
    }

    private fun isElfFile(file: File): Boolean {
        if (file.length() < 4) return false
        val head = ByteArray(4)
        file.inputStream().use { it.read(head) }
        return head[0] == 0x7F.toByte() && head[1] == 'E'.code.toByte() &&
            head[2] == 'L'.code.toByte() && head[3] == 'F'.code.toByte()
    }

    // ------------------------------------------------------------------ 工具

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 把 "8.0.1-static" 之类的版本串归一成 "8.0.1" */
    fun normalizeVersion(v: String): String =
        v.trim().takeWhile { it.isDigit() || it == '.' }.trimEnd('.')

    /** 数值比较版本号，如 8.0.1 vs 8.0.2 */
    fun compareVersion(a: String, b: String): Int {
        val pa = a.split('.', '-', '+')
        val pb = b.split('.', '-', '+')
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
            val y = pb.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    /**
     * 打开连接并手动跟进 3xx 跳转（HTTPS → HTTPS、相对 Location 都能处理）。
     * 默认关闭自动跳转，避免 HttpURLConnection 跨协议跳转时静默失败。
     */
    private fun openFollowing(url: String, timeoutMs: Int, allowInsecure: Boolean): HttpURLConnection {
        checkUrl(url, allowInsecure)?.let { throw IllegalStateException(it) }
        var current = url
        repeat(6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "ImageCompressor-Android")
                setRequestProperty("Accept", "*/*")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("下载失败：HTTP $code 但缺少 Location")
                current = URL(URL(current), loc).toString()
                return@repeat
            }
            return conn
        }
        throw IllegalStateException("下载失败：重定向次数过多")
    }
}
