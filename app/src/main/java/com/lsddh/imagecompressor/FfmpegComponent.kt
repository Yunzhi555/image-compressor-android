package com.lsddh.imagecompressor

import org.json.JSONObject
import java.io.File

/**
 * FFmpeg 组件管理。
 *
 * 两个来源：
 * 1. 内置组件：随 APK 一起打包在 jniLibs/arm64-v8a/libffmpeg.so，安装后解压到 nativeLibraryDir。
 * 2. 已下载组件：保存到 filesDir/ffmpeg/components/<version>/ffmpeg，安装前会实际执行
 *    `-version` 验证可用性。
 *
 * 关于 Android 10+ 的 W^X 限制：系统按应用的 targetSdkVersion 选择 SELinux 域，
 * targetSdk ≥ 29 的应用禁止 execute 私有目录中的文件。本应用 targetSdk = 28
 * （侧载工具，不通过应用商店分发），因此下载的组件可以被真正执行和替换，
 * 换组件不需要重装 APK。详见 README 第 4 节。
 */
object FfmpegComponent {

    const val ABI = "arm64-v8a"
    const val MIN_API = 28

    /** 版本策略：锁定 2026-02 前后的稳定分支 8.0.x，不自动跳到 8.1 / 9.x */
    const val PINNED_BRANCH = "8.0"
    const val PINNED_CHANNEL = "stable-2026-02"

    private const val ASSET_MANIFEST = "ffmpeg/component.json"
    private const val POINTER = "active_component.txt"

    data class Info(
        val version: String,
        val branch: String,
        val abi: String,
        val minSdk: Int,
        val license: String,
        val source: String,
        val binarySha256: String,
        val releaseTime: String
    )

    data class Resolved(val binary: File, val label: String, val limitation: String?)

    fun bundledInfo(ctx: android.content.Context): Info? = try {
        val text = ctx.assets.open(ASSET_MANIFEST).bufferedReader().use { it.readText() }
        val o = JSONObject(text)
        Info(
            version = o.optString("version", "?"),
            branch = o.optString("branch", PINNED_BRANCH),
            abi = o.optString("abi", ABI),
            minSdk = o.optInt("minSdk", MIN_API),
            license = o.optString("license", "LGPL-2.1-or-later"),
            source = o.optString("source", ""),
            binarySha256 = o.optString("binarySha256", ""),
            releaseTime = o.optString("releaseTime", "")
        )
    } catch (_: Throwable) {
        null
    }

    fun bundledBinary(ctx: android.content.Context): File =
        File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    fun componentsDir(ctx: android.content.Context): File =
        File(ctx.filesDir, "ffmpeg/components").apply { mkdirs() }

    fun activeVersion(ctx: android.content.Context): String? {
        val f = File(ctx.filesDir, POINTER)
        if (!f.exists()) return null
        val v = f.readText().trim()
        return v.ifEmpty { null }
    }

    fun activeBinary(ctx: android.content.Context): File? {
        val v = activeVersion(ctx) ?: return null
        val f = File(File(componentsDir(ctx), v), "ffmpeg")
        return if (f.exists() && f.length() > 0) f else null
    }

    fun setActive(ctx: android.content.Context, version: String) {
        File(ctx.filesDir, POINTER).writeText(version)
    }

    fun clearActive(ctx: android.content.Context) {
        File(ctx.filesDir, POINTER).delete()
    }

    /** 选出实际用于执行的组件：已下载且校验通过就用下载的，否则回退内置组件 */
    fun resolve(ctx: android.content.Context): Resolved {
        val bundledLabel = "内置组件 v${bundledInfo(ctx)?.version ?: "?"}"
        val active = activeBinary(ctx)
        if (active != null) {
            val ver = active.parentFile?.name ?: ""
            val elfError = verifyElf(active)
            if (elfError.isEmpty()) {
                return Resolved(active, "已下载组件 v$ver", null)
            }
            return Resolved(
                bundledBinary(ctx),
                bundledLabel,
                "已下载组件 v$ver 文件损坏（$elfError），已回退到内置组件；可点「回滚到内置版本」清理"
            )
        }
        return Resolved(bundledBinary(ctx), bundledLabel, null)
    }

    /** 校验 ELF 头：64 位小端、ET_DYN（PIE）、AArch64。返回空串表示通过 */
    fun verifyElf(file: File): String {
        if (!file.exists()) return "文件不存在"
        if (file.length() < 64) return "文件过小，不是有效 ELF"
        val head = ByteArray(64)
        try {
            file.inputStream().use { it.read(head) }
        } catch (e: Throwable) {
            return "无法读取：${e.message}"
        }
        if (head[0] != 0x7F.toByte() || head[1] != 'E'.code.toByte() ||
            head[2] != 'L'.code.toByte() || head[3] != 'F'.code.toByte()
        ) return "不是 ELF 可执行文件"
        if (head[4].toInt() != 2) return "不是 64 位 ELF，与 arm64-v8a 不兼容"
        if (head[5].toInt() != 1) return "非小端字节序 ELF"
        val type = (head[16].toInt() and 0xFF) or ((head[17].toInt() and 0xFF) shl 8)
        if (type != 3) return "不是 PIE（ET_DYN）可执行文件，Android 5.0+ 无法运行"
        val machine = (head[18].toInt() and 0xFF) or ((head[19].toInt() and 0xFF) shl 8)
        if (machine != 0xB7) return "CPU 架构不兼容（需要 AArch64/0xB7，实际 0x${Integer.toHexString(machine)}）"
        return ""
    }
}
