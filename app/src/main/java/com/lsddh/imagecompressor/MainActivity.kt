package com.lsddh.imagecompressor

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS = "img_compressor"
        private const val K_SRC = "src_uri"
        private const val K_DST = "dst_uri"
        private const val K_QUALITY = "quality"
        private const val K_SUFFIX = "suffix"
        private const val K_WORKERS = "workers"
        private const val K_PNG2JPG = "png_to_jpg"
        private const val LOG_LIMIT = 120_000
    }

    private lateinit var tvSrc: TextView
    private lateinit var tvDst: TextView
    private lateinit var btnSrc: Button
    private lateinit var btnDst: Button
    private lateinit var sbQuality: SeekBar
    private lateinit var tvQuality: TextView
    private lateinit var etSuffix: EditText
    private lateinit var sbWorkers: SeekBar
    private lateinit var tvWorkers: TextView
    private lateinit var cbPngToJpg: CheckBox
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var btnComponent: Button
    private lateinit var pb: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var svLog: ScrollView

    private var srcUri: Uri? = null
    private var dstUri: Uri? = null
    private var engine: CompressEngine? = null
    private var job: Job? = null
    private val logBuffer = StringBuilder()

    /** 进度回调是否仍然有效：任务结束后置为 false，避免最后一条进度覆盖收尾状态 */
    @Volatile
    private var progressLive = false

    private val pickSrc = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            persistPermission(uri)
            srcUri = uri
            tvSrc.text = describe(uri)
            prefs().edit().putString(K_SRC, uri.toString()).apply()
        }
    }

    private val pickDst = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            persistPermission(uri)
            dstUri = uri
            tvDst.text = describe(uri)
            prefs().edit().putString(K_DST, uri.toString()).apply()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvSrc = findViewById(R.id.tvSrc)
        tvDst = findViewById(R.id.tvDst)
        btnSrc = findViewById(R.id.btnSrc)
        btnDst = findViewById(R.id.btnDst)
        sbQuality = findViewById(R.id.sbQuality)
        tvQuality = findViewById(R.id.tvQuality)
        etSuffix = findViewById(R.id.etSuffix)
        sbWorkers = findViewById(R.id.sbWorkers)
        tvWorkers = findViewById(R.id.tvWorkers)
        cbPngToJpg = findViewById(R.id.cbPngToJpg)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        btnComponent = findViewById(R.id.btnComponent)
        pb = findViewById(R.id.pb)
        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        svLog = findViewById(R.id.svLog)

        restorePrefs()
        bindEvents()
    }

    // ------------------------------------------------------------------ 状态恢复

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    private fun restorePrefs() {
        val p = prefs()
        p.getString(K_SRC, null)?.let {
            srcUri = Uri.parse(it)
            tvSrc.text = describe(srcUri!!)
        }
        p.getString(K_DST, null)?.let {
            dstUri = Uri.parse(it)
            tvDst.text = describe(dstUri!!)
        }
        val quality = p.getInt(K_QUALITY, 80).coerceIn(1, 100)
        sbQuality.progress = quality
        tvQuality.text = "$quality%"
        val workers = p.getInt(K_WORKERS, 4).coerceIn(1, 8)
        sbWorkers.progress = workers - 1
        tvWorkers.text = workers.toString()
        etSuffix.setText(p.getString(K_SUFFIX, "_compressed"))
        cbPngToJpg.isChecked = p.getBoolean(K_PNG2JPG, false)
    }

    private fun savePrefs() {
        prefs().edit()
            .putInt(K_QUALITY, sbQuality.progress.coerceIn(1, 100))
            .putString(K_SUFFIX, etSuffix.text.toString().trim().ifBlank { "_compressed" })
            .putInt(K_WORKERS, sbWorkers.progress + 1)
            .putBoolean(K_PNG2JPG, cbPngToJpg.isChecked)
            .apply()
    }

    private fun bindEvents() {
        btnSrc.setOnClickListener { pickSrc.launch(null) }
        btnDst.setOnClickListener { pickDst.launch(null) }

        sbQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val q = progress.coerceIn(1, 100)
                tvQuality.text = "$q%"
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        sbWorkers.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                tvWorkers.text = (progress + 1).toString()
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnStart.setOnClickListener { startCompress() }
        btnComponent.setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }
        btnStop.setOnClickListener {
            engine?.stopped = true
            btnStop.isEnabled = false
            tvStatus.text = "正在停止…"
            appendLog(">>> 收到停止指令，等待当前图片处理结束…")
        }
    }

    // ------------------------------------------------------------------ 主流程

    private fun startCompress() {
        val src = srcUri
        val dst = dstUri
        if (src == null) {
            toast("请先选择源目录")
            return
        }
        if (dst == null) {
            toast("请先选择输出目录")
            return
        }
        if (src == dst) {
            toast("源目录与输出目录不能相同")
            return
        }
        savePrefs()

        val cfg = CompressEngine.Config(
            quality = sbQuality.progress.coerceIn(1, 100),
            suffix = etSuffix.text.toString().trim().ifBlank { "_compressed" },
            pngToJpeg = cbPngToJpg.isChecked,
            workers = sbWorkers.progress + 1
        )

        logBuffer.setLength(0)
        tvLog.text = ""
        pb.progress = 0
        tvStatus.text = getString(R.string.status_running)

        val component = FfmpegComponent.resolve(this)
        component.limitation?.let { appendLog("[组件] $it") }

        val eng = CompressEngine(
            contentResolver, dst, cfg, cacheDir, component.binary, component.label, filesDir
        ).apply {
            logger = { msg -> appendLog(msg) }
            progress = { done, total, name ->
                runOnUiThread {
                    if (!progressLive) return@runOnUiThread
                    pb.progress = if (total <= 0) 0 else (done * 100 / total)
                    tvStatus.text = "$done / $total   $name"
                }
            }
        }
        engine = eng
        progressLive = true
        setRunning(true)

        job = lifecycleScope.launch {
            val ok = try {
                eng.run(src)
            } catch (e: Throwable) {
                appendLog("[异常] ${e.message ?: e.javaClass.simpleName}")
                false
            }
            progressLive = false
            eng.progress = null
            setRunning(false)
            if (ok && !eng.stopped) pb.progress = 100
            tvStatus.text = when {
                eng.stopped -> getString(R.string.status_stopped)
                ok -> getString(R.string.status_done)
                else -> "处理结束（存在失败文件或未发现图片，详见日志）"
            }
        }
    }

    private fun setRunning(running: Boolean) {
        btnStart.isEnabled = !running
        btnStop.isEnabled = running
        btnSrc.isEnabled = !running
        btnDst.isEnabled = !running
        sbQuality.isEnabled = !running
        sbWorkers.isEnabled = !running
        cbPngToJpg.isEnabled = !running
        etSuffix.isEnabled = !running
        if (running) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun persistPermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: SecurityException) {
        }
    }

    private fun describe(uri: Uri): String {
        val name = DocumentTree.nameOf(
            contentResolver,
            DocumentTree.docUriOf(uri, DocumentTree.rootDocId(uri))
        ).ifBlank { "目录" }
        val path = friendlyPath(uri)
        return if (path.isBlank() || path == name) name else "$name\n$path"
    }

    /** 把 SAF 的 tree URI 转成可读路径，避免长 URI 被截断后看不到位置 */
    private fun friendlyPath(uri: Uri): String {
        var s = Uri.decode(uri.toString())
        val marker = "/tree/"
        val idx = s.indexOf(marker)
        if (idx >= 0) s = s.substring(idx + marker.length)
        s = when {
            s.startsWith("primary:") -> "内部存储/" + s.removePrefix("primary:")
            s.startsWith("primary") -> "内部存储"
            else -> s
        }
        return s.trimEnd('/')
    }

    private fun appendLog(msg: String) {
        runOnUiThread {
            logBuffer.append(msg).append('\n')
            if (logBuffer.length > LOG_LIMIT) {
                logBuffer.delete(0, logBuffer.length - LOG_LIMIT)
            }
            tvLog.text = logBuffer
            svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        engine?.stopped = true
        super.onDestroy()
    }
}
