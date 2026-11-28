package com.lsddh.imagecompressor

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 压缩引擎：与桌面脚本 compress_images.py 的扫描 / 压缩逻辑一一对应。
 *
 * 核心规则：
 * 1. 扫描：源目录若「直接包含图片」→ 整体作为 1 个任务（不递归）；否则遍历每个一级子文件夹，
 *    递归找出所有含图片的目录（越深越好，一一对应一个任务）。
 * 2. 输出：<输出根>/<一级文件夹名><后缀>/<相对路径>/<文件名>
 * 3. 断点续传：输出文件已存在且 size > 0 → 跳过
 * 4. 格式：
 *    - JPEG / WebP → 按质量重新编码（自动纠正 EXIF 方向）
 *    - PNG → 默认无损重编码，若比原图大则保留原图；开启 PNG→JPG 时白底合成后一次输出 .jpg
 *    - GIF / BMP → 原样复制（Android 无 GIF/BMP 编码器）
 */
class CompressEngine(
    private val resolver: ContentResolver,
    private val dstTree: Uri,
    private val cfg: Config,
    private val cacheDir: File,
    private val ffmpeg: File? = null,
    private val ffmpegLabel: String = "",
    /** 失败记录等运行日志的输出目录（默认与缓存同目录） */
    private val logDir: File = cacheDir
) {

    data class Config(
        val quality: Int,
        val suffix: String,
        val pngToJpeg: Boolean,
        val workers: Int
    )

    /** 日志回调（在 IO 线程调用，调用方负责切回主线程） */
    var logger: ((String) -> Unit)? = null

    /** 进度回调 (已完成, 总数, 当前文件名) */
    var progress: ((Int, Int, String) -> Unit)? = null

    @Volatile
    var stopped: Boolean = false

    /** FFmpeg 是否可用于 JPEG 编码（启动时实测，失败自动降级到系统编码器） */
    @Volatile
    private var useFfmpeg = false
    private val ffmpegDisabledLogged = AtomicBoolean(false)

    /**
     * 位图解码/合成限流：单张 24MP 图片解码后约占 96MB，若与并发数叠加会瞬间吃满堆内存，
     * 因此 PNG / WebP 这类必须走 Bitmap 的格式最多同时处理 2 张。
     */
    private val bitmapGate = Semaphore(2)

    /** 单张图片失败后的重试次数（3 次尝试仍失败则记录并跳过，继续处理后面的图片） */
    private val maxRetry = 2

    /** 失败明细，任务结束后落盘，便于事后定位或补跑 */
    private val failures = ArrayList<String>()

    private val imageExts = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

    private data class Task(
        val topName: String,
        val relPath: String,
        val dirDocId: String,
        val files: List<DocumentTree.Node>
    )

    private data class Job(
        val outDocId: String,
        val topOutName: String,
        val file: DocumentTree.Node
    )

    private data class Counters(
        val ok: AtomicInteger = AtomicInteger(0),
        val copied: AtomicInteger = AtomicInteger(0),
        val skipped: AtomicInteger = AtomicInteger(0),
        val failed: AtomicInteger = AtomicInteger(0),
        val done: AtomicInteger = AtomicInteger(0)
    )

    /** 输出目录索引缓存：docId -> (文件名 -> 节点)，避免每张图都做一次全量查询 */
    private val dirIndex = HashMap<String, MutableMap<String, DocumentTree.Node>>()

    private val dstRootId: String = DocumentTree.rootDocId(dstTree)

    private fun log(msg: String) {
        logger?.invoke(msg)
    }

    private fun isImage(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in imageExts

    // ------------------------------------------------------------------ 扫描

    suspend fun run(srcTree: Uri): Boolean = withContext(Dispatchers.IO) {
        val tasks = discover(srcTree)
        if (tasks.isEmpty()) {
            log("未发现图片：所选源目录下没有 jpg / jpeg / png / webp / bmp / gif 文件")
            return@withContext false
        }
        log("发现 ${tasks.size} 个含图片的目录，共 ${tasks.sumOf { it.files.size }} 张图片")
        val startMs = System.currentTimeMillis()
        log("质量=${cfg.quality}%，后缀=${cfg.suffix}，并发=${cfg.workers}，PNG→JPG=${if (cfg.pngToJpeg) "开" else "关"}")
        log("GIF / BMP 将原样复制（Android 无对应编码器）")

        // 实测内置 FFmpeg 组件是否可运行
        if (ffmpeg != null) {
            val v = FfmpegRunner.version(ffmpeg, cacheDir)
            if (v != null) {
                useFfmpeg = true
                log("JPEG 编码引擎：FFmpeg $v（$ffmpegLabel）")
            } else {
                log("FFmpeg 组件无法运行，JPEG 自动降级为 Android 原生编码器")
            }
        } else {
            log("JPEG 编码引擎：Android 原生编码器（未启用 FFmpeg 组件）")
        }

        // 1. 预创建输出目录，生成任务列表
        val jobs = ArrayList<Job>(tasks.sumOf { it.files.size })
        for (task in tasks) {
            if (stopped) break
            val topOutName = task.topName + cfg.suffix
            val outDocId = ensureDirChain(task, topOutName)
            if (outDocId == null) {
                log("[跳过] 无法创建输出目录：$topOutName${if (task.relPath.isEmpty()) "" else "/" + task.relPath}")
                continue
            }
            task.files.forEach { jobs.add(Job(outDocId, topOutName, it)) }
        }

        val total = jobs.size
        if (total == 0) return@withContext false
        val c = Counters()

        // 2. 并发处理：真实并发数严格等于设置值，FFmpeg 子进程 / 位图解码都受此限制
        val workers = cfg.workers.coerceIn(1, 8)
        val gate = Semaphore(workers)
        for (chunk in jobs.chunked(workers * 4)) {
            if (stopped) break
            coroutineScope {
                chunk.map { job ->
                    async { gate.withPermit { processOne(job, total, c) } }
                }.awaitAll()
            }
        }

        log("——————————————————————————")
        log("处理完成：成功压缩 ${c.ok.get()} 张，原样复制 ${c.copied.get()} 张，跳过（已存在）${c.skipped.get()} 张，失败 ${c.failed.get()} 张")
        val costMs = System.currentTimeMillis() - startMs
        val doneCount = c.ok.get() + c.copied.get()
        if (doneCount > 0) {
            val perSec = doneCount * 1000.0 / costMs.coerceAtLeast(1)
            log("总耗时 ${String.format("%.1f", costMs / 1000.0)} 秒，平均 ${String.format("%.1f", perSec)} 张/秒（并发 $workers）")
        }
        if (stopped) log("已手动停止，可再次点击「开始」继续（已完成的文件会自动跳过）")
        if (failures.isNotEmpty()) {
            val f = writeFailureLog(c.failed.get(), costMs)
            if (f != null) {
                log("失败记录已保存：${f.absolutePath}（${failures.size} 条，修好后重跑会自动跳过已成功的文件）")
            }
        }
        c.failed.get() == 0 && !stopped
    }

    /** 失败明细写入应用私有目录（不污染用户的输出目录），便于事后定位与补跑 */
    private fun writeFailureLog(failed: Int, costMs: Long): File? = try {
        val dir = File(logDir, "logs").apply { mkdirs() }
        val file = File(dir, "failed_${System.currentTimeMillis()}.txt")
        val sb = StringBuilder()
        sb.appendLine("# 图片压缩失败记录")
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        sb.appendLine("时间：$time    失败数：$failed    并发：${cfg.workers}    耗时：${costMs / 1000.0} 秒")
        sb.appendLine("输出根：$dstTree")
        sb.appendLine("# 顶层输出目录 <TAB> 文件名 <TAB> 尝试次数 <TAB> 原因")
        synchronized(failures) { failures.forEach { sb.appendLine(it) } }
        file.writeText(sb.toString())
        file
    } catch (_: Throwable) {
        null
    }

    /** 与 find_image_dirs 完全对齐的扫描逻辑 */
    private fun discover(srcTree: Uri): List<Task> {
        val rootChildren = DocumentTree.children(resolver, srcTree, dstRootOf(srcTree))
        val rootImages = rootChildren.filter { !it.isDir && isImage(it.name) }.sortedBy { it.name }
        if (rootImages.isNotEmpty()) {
            val rootName = DocumentTree.nameOf(
                resolver, DocumentTree.docUriOf(srcTree, dstRootOf(srcTree))
            ).ifBlank { "root" }
            log("源目录本身包含图片，整体作为一个任务处理：$rootName")
            return listOf(Task(rootName, "", dstRootOf(srcTree), rootImages))
        }

        val tasks = ArrayList<Task>()
        for (child in rootChildren.filter { it.isDir }.sortedBy { it.name }) {
            walk(srcTree, child, child.name, "", tasks)
        }
        return tasks
    }

    private fun dstRootOf(srcTree: Uri): String = DocumentTree.rootDocId(srcTree)

    private fun walk(
        srcTree: Uri,
        dir: DocumentTree.Node,
        topName: String,
        relPath: String,
        out: MutableList<Task>
    ) {
        val kids = DocumentTree.children(resolver, srcTree, dir.docId)
        val imgs = kids.filter { !it.isDir && isImage(it.name) }.sortedBy { it.name }
        if (imgs.isNotEmpty()) {
            out.add(Task(topName, relPath, dir.docId, imgs))
        }
        for (sub in kids.filter { it.isDir }.sortedBy { it.name }) {
            walk(
                srcTree, sub, topName,
                if (relPath.isEmpty()) sub.name else "$relPath/${sub.name}",
                out
            )
        }
    }

    /** 创建 <topOutName>[/relPath...] 目录链，返回最深层 docId */
    private fun ensureDirChain(task: Task, topOutName: String): String? {
        var cur = DocumentTree.createDir(resolver, dstTree, dstRootId, topOutName) ?: return null
        if (task.relPath.isNotEmpty()) {
            for (seg in task.relPath.split('/')) {
                if (seg.isBlank()) continue
                cur = DocumentTree.createDir(resolver, dstTree, cur, seg) ?: return null
            }
        }
        return cur
    }

    // -------------------------------------------------------------- 单文件处理

    /**
     * 单个文件的外层壳：失败自动重试（最多 [maxRetry] 次），最终失败则记录并继续下一个，
     * 单张失败不会拖垮整批任务。
     */
    private suspend fun processOne(job: Job, total: Int, c: Counters) {
        if (stopped) return
        val file = job.file
        var attempt = 0
        try {
            while (true) {
                try {
                    processFile(job, c)
                    return
                } catch (e: Throwable) {
                    attempt++
                    val msg = e.message ?: e.javaClass.simpleName
                    if (attempt > maxRetry || stopped) {
                        c.failed.incrementAndGet()
                        recordFailure(job, msg, attempt)
                        log("[失败] ${file.name}：$msg" + if (attempt > 1) "（已重试 ${attempt - 1} 次）" else "")
                        return
                    }
                    log("[重试 $attempt] ${file.name}：$msg")
                    delay(300L * attempt)
                }
            }
        } finally {
            report(c, total, file.name)
        }
    }

    /** 真正处理一个文件；抛异常由 [processOne] 决定是否重试 */
    private suspend fun processFile(job: Job, c: Counters) {
        if (stopped) return
        val file = job.file
        val ext = file.name.substringAfterLast('.', "").lowercase()
        val outName: String = if (cfg.pngToJpeg && ext == "png") {
            file.name.substringBeforeLast('.') + ".jpg"
        } else {
            file.name
        }

        val index = indexOf(job.outDocId)
        val existing = synchronized(index) { index[outName] }
        if (existing != null && existing.size > 0) {
            c.skipped.incrementAndGet()
            return
        }

        val target: Uri = existing?.uri
            ?: DocumentTree.createFile(
                resolver, dstTree, job.outDocId, outName, mimeOf(outName)
            )?.also { uri ->
                synchronized(index) {
                    index[outName] = DocumentTree.Node(uri, "", outName, false, 0L)
                }
            } ?: throw IllegalStateException("无法在输出目录创建文件 $outName")

        try {
            when (ext) {
                // Android 无 GIF / BMP 编码器 → 原样复制
                "gif", "bmp" -> {
                    copyRaw(file.uri, target)
                    c.copied.incrementAndGet()
                }
                "png" -> {
                    if (cfg.pngToJpeg) {
                        bitmapGate.withPermit { compressToJpeg(file.uri, target) }
                        c.ok.incrementAndGet()
                    } else {
                        bitmapGate.withPermit { recompressPng(file, target) }
                        c.ok.incrementAndGet()
                    }
                }
                "jpg", "jpeg" -> {
                    val ok = if (useFfmpeg) encodeJpegWithFfmpeg(file.uri, target) else false
                    if (!ok) bitmapGate.withPermit { compressToJpeg(file.uri, target) }
                    c.ok.incrementAndGet()
                }
                "webp" -> {
                    bitmapGate.withPermit {
                        compressTo(Bitmap.CompressFormat.WEBP, cfg.quality, file.uri, target)
                    }
                    c.ok.incrementAndGet()
                }
                else -> {
                    copyRaw(file.uri, target)
                    c.copied.incrementAndGet()
                }
            }
        } catch (e: Throwable) {
            // 清掉半成品：否则下次续跑会因「文件已存在且非空」把损坏文件误判为已完成
            synchronized(index) { index.remove(outName) }
            runCatching { resolver.delete(target, null, null) }
            throw e
        }
    }

    private fun recordFailure(job: Job, reason: String, attempts: Int) {
        val line = "${job.topOutName}\t${job.file.name}\tattempts=$attempts\treason=$reason"
        synchronized(failures) { failures.add(line) }
    }

    private fun report(c: Counters, total: Int, name: String) {
        val d = c.done.incrementAndGet()
        // 5000 张的长任务：只按 200 张一档打点，避免日志刷屏拖慢 UI
        if (d == 1 || d % 200 == 0 || d == total) {
            log("进度 $d / $total（失败 ${c.failed.get()}，当前：$name）")
        }
        progress?.invoke(d, total, name)
    }

    private fun indexOf(docId: String): MutableMap<String, DocumentTree.Node> = synchronized(dirIndex) {
        dirIndex.getOrPut(docId) {
            val map = HashMap<String, DocumentTree.Node>()
            DocumentTree.children(resolver, dstTree, docId).forEach { map[it.name] = it }
            map
        }
    }

    // ------------------------------------------------------------ 具体编码实现

    /**
     * 用内置 FFmpeg 对 JPEG 重新编码。
     * SAF 的 content:// URI 无法直接交给 FFmpeg，因此先落地到缓存文件，输出后再写回目标文档。
     * 质量 1-100 映射到 FFmpeg mjpeg 的 -q:v（2-31，数值越小质量越高），与桌面脚本 GPU 分支一致。
     */
    private fun encodeJpegWithFfmpeg(src: Uri, target: Uri): Boolean {
        val bin = ffmpeg ?: return false
        val inTmp = File(cacheDir, "ff_in_${System.nanoTime()}.img")
        val outTmp = File(cacheDir, "ff_out_${System.nanoTime()}.jpg")
        try {
            resolver.openInputStream(src)?.use { ins ->
                inTmp.outputStream().use { outs -> ins.copyTo(outs, 128 * 1024) }
            } ?: return false

            val result = FfmpegRunner.run(
                bin,
                listOf(
                    "-hide_banner", "-loglevel", "error", "-y",
                    "-i", inTmp.absolutePath,
                    "-frames:v", "1",
                    "-q:v", qualityToQv(cfg.quality).toString(),
                    outTmp.absolutePath
                ),
                cacheDir,
                120_000
            )

            if (!result.ok || !outTmp.exists() || outTmp.length() <= 0L) {
                if (ffmpegDisabledLogged.compareAndSet(false, true)) {
                    useFfmpeg = false
                    log("FFmpeg 执行失败（${result.output.take(160).trim()}），后续 JPEG 改用 Android 原生编码器")
                }
                return false
            }

            resolver.openOutputStream(target, "wt")?.use { outs ->
                outTmp.inputStream().use { ins -> ins.copyTo(outs, 128 * 1024) }
            } ?: return false
            return true
        } catch (e: Throwable) {
            if (ffmpegDisabledLogged.compareAndSet(false, true)) {
                useFfmpeg = false
                log("FFmpeg 调用异常（${e.message}），后续 JPEG 改用 Android 原生编码器")
            }
            return false
        } finally {
            inTmp.delete()
            outTmp.delete()
        }
    }

    private fun qualityToQv(quality: Int): Int =
        (31 - ((quality.coerceIn(1, 100) - 1) * 29) / 99).coerceIn(1, 31)

    private fun compressToJpeg(src: Uri, target: Uri) {
        var bitmap: Bitmap? = null
        try {
            bitmap = decodeScaled(src) ?: throw IllegalStateException("图片解码失败")
            val out = if (bitmap.hasAlpha()) flattenToWhite(bitmap) else bitmap
            val os = resolver.openOutputStream(target, "wt")
                ?: throw IllegalStateException("无法写入输出文件")
            os.use { out.compress(Bitmap.CompressFormat.JPEG, cfg.quality.coerceIn(1, 100), it) }
            if (out !== bitmap) out.recycle()
        } finally {
            bitmap?.recycle()
        }
    }

    private fun compressTo(format: Bitmap.CompressFormat, quality: Int, src: Uri, target: Uri) {
        var bitmap: Bitmap? = null
        try {
            bitmap = decodeScaled(src) ?: throw IllegalStateException("图片解码失败")
            val out = if (format == Bitmap.CompressFormat.JPEG && bitmap.hasAlpha()) {
                flattenToWhite(bitmap)
            } else {
                bitmap
            }
            val os = resolver.openOutputStream(target, "wt")
                ?: throw IllegalStateException("无法写入输出文件")
            os.use { out.compress(format, quality.coerceIn(1, 100), it) }
            if (out !== bitmap) out.recycle()
        } finally {
            bitmap?.recycle()
        }
    }

    /** PNG 无损重编码：若新文件不比原图小，则保留原图（对应 oxipng 的「无损压缩」意图） */
    private fun recompressPng(file: DocumentTree.Node, target: Uri) {
        var bitmap: Bitmap? = null
        // 编码结果先落到临时文件，避免把整张 PNG（大图可达上百 MB）全部塞进内存
        val tmp = File(cacheDir, "png_recompress_${System.nanoTime()}.png")
        try {
            bitmap = decodeScaled(file.uri) ?: throw IllegalStateException("图片解码失败")
            val ok = tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (!ok) {
                copyRaw(file.uri, target)
                return
            }
            if (file.size > 0 && tmp.length() >= file.size) {
                copyRaw(file.uri, target)
            } else {
                val os = resolver.openOutputStream(target, "wt")
                    ?: throw IllegalStateException("无法写入输出文件")
                os.use { out -> tmp.inputStream().use { it.copyTo(out, 64 * 1024) } }
            }
        } finally {
            bitmap?.recycle()
            tmp.delete()
        }
    }

    private fun copyRaw(src: Uri, target: Uri) {
        val ins = resolver.openInputStream(src) ?: throw IllegalStateException("无法读取源文件")
        ins.use { input ->
            val os = resolver.openOutputStream(target, "wt")
                ?: throw IllegalStateException("无法写入输出文件")
            os.use { output -> input.copyTo(output, 64 * 1024) }
        }
    }

    /** 解码并按 EXIF 方向纠正（Android 重新编码会丢弃 EXIF，需手动旋转） */
    private fun decodeScaled(src: Uri): Bitmap? {
        var orientation = ExifInterface.ORIENTATION_NORMAL
        try {
            resolver.openInputStream(src)?.use { ins ->
                orientation = ExifInterface(ins).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )
            }
        } catch (_: Throwable) {
            // 无 EXIF 或读取失败：按原样处理
        }

        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = try {
            resolver.openInputStream(src)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Throwable) {
            null
        } ?: return null

        return applyOrientation(bmp, orientation)
    }

    private fun applyOrientation(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.postRotate(90f); m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.postRotate(270f); m.postScale(-1f, 1f)
            }
            else -> return src
        }
        return try {
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        } catch (_: Throwable) {
            src
        }
    }

    private fun flattenToWhite(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(src, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        else -> "application/octet-stream"
    }
}
