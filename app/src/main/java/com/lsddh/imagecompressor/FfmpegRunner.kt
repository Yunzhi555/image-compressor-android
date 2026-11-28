package com.lsddh.imagecompressor

import java.io.File

/** 以独立进程调用 FFmpeg 可执行文件，捕获 stdout/stderr 并支持超时 */
object FfmpegRunner {

    data class Result(val ok: Boolean, val exitCode: Int, val output: String)

    fun run(
        binary: File,
        args: List<String>,
        workDir: File,
        timeoutMs: Long = 180_000
    ): Result {
        val cmd = ArrayList<String>(args.size + 1)
        cmd.add(binary.absolutePath)
        cmd.addAll(args)

        val pb = ProcessBuilder(cmd)
        pb.directory(workDir)
        pb.redirectErrorStream(true)

        val process = try {
            pb.start()
        } catch (e: Throwable) {
            return Result(false, -1, "无法启动进程：${e.message ?: e.javaClass.simpleName}")
        }

        val sb = StringBuilder()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(sb) { if (sb.length < 200_000) sb.append(line).append('\n') }
                }
            } catch (_: Throwable) {
            }
        }
        reader.isDaemon = true
        reader.start()

        var exit = -1
        val waiter = Thread { try { exit = process.waitFor() } catch (_: Throwable) {} }
        waiter.isDaemon = true
        waiter.start()
        waiter.join(timeoutMs)

        if (waiter.isAlive) {
            process.destroy()
            reader.join(1000)
            return Result(false, -2, "FFmpeg 执行超时")
        }
        reader.join(2000)
        val out = synchronized(sb) { sb.toString() }
        return Result(exit == 0, exit, out)
    }

    /** 读取 `ffmpeg -version` 中的版本号，失败返回 null */
    fun version(binary: File, workDir: File): String? {
        val r = run(binary, listOf("-hide_banner", "-version"), workDir, 20_000)
        val line = r.output.lineSequence().firstOrNull { it.contains("ffmpeg version") } ?: return null
        val idx = line.indexOf("ffmpeg version")
        val rest = line.substring(idx + "ffmpeg version".length).trim()
        return rest.split(' ').firstOrNull()?.ifBlank { null }
    }
}
