package com.lsddh.imagecompressor

import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AboutActivity : AppCompatActivity() {

    companion object {
        private const val PREFS = "img_compressor"
        private const val K_URL = "update_url"
        private const val K_ALLOW_NEWER = "allow_newer_branch"
        private const val K_ALLOW_HTTP = "allow_http_source"
    }

    private lateinit var tvSummary: TextView
    private lateinit var etUrl: EditText
    private lateinit var cbAllowNewer: CheckBox
    private lateinit var cbAllowHttp: CheckBox
    private lateinit var btnCheck: Button
    private lateinit var btnApply: Button
    private lateinit var btnVerify: Button
    private lateinit var btnRollback: Button
    private lateinit var btnExport: Button
    private lateinit var tvState: TextView
    private lateinit var tvLog: TextView
    private lateinit var svLog: ScrollView

    private var lastRemote: ComponentUpdater.Remote? = null
    private var busy = false
    private val logBuf = StringBuilder()

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) doExport(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)

        tvSummary = findViewById(R.id.tvSummary)
        etUrl = findViewById(R.id.etUrl)
        cbAllowNewer = findViewById(R.id.cbAllowNewer)
        cbAllowHttp = findViewById(R.id.cbAllowHttp)
        btnCheck = findViewById(R.id.btnCheck)
        btnApply = findViewById(R.id.btnApply)
        btnVerify = findViewById(R.id.btnVerify)
        btnRollback = findViewById(R.id.btnRollback)
        btnExport = findViewById(R.id.btnExport)
        tvState = findViewById(R.id.tvState)
        tvLog = findViewById(R.id.tvLog)
        svLog = findViewById(R.id.svLog)

        val p = getSharedPreferences(PREFS, MODE_PRIVATE)
        etUrl.setText(p.getString(K_URL, ""))
        cbAllowNewer.isChecked = p.getBoolean(K_ALLOW_NEWER, false)
        cbAllowHttp.isChecked = p.getBoolean(K_ALLOW_HTTP, false)

        btnCheck.setOnClickListener { checkUpdate() }
        btnApply.setOnClickListener { applyUpdate() }
        btnVerify.setOnClickListener { verifyComponent() }
        btnRollback.setOnClickListener { rollback() }
        btnExport.setOnClickListener { exportComponent() }

        refreshSummary()
    }

    private fun allowInsecure() = cbAllowHttp.isChecked

    private fun savePrefs() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString(K_URL, etUrl.text.toString().trim())
            .putBoolean(K_ALLOW_NEWER, cbAllowNewer.isChecked)
            .putBoolean(K_ALLOW_HTTP, cbAllowHttp.isChecked)
            .apply()
    }

    // ------------------------------------------------------------------ 展示

    private fun refreshSummary() {
        val info = FfmpegComponent.bundledInfo(this)
        val resolved = FfmpegComponent.resolve(this)
        val activeVer = FfmpegComponent.activeVersion(this)
        tvSummary.text = buildString {
            appendLine("内置版本：${info?.version ?: "未知"}（分支 ${info?.branch ?: "?"}，${info?.releaseTime ?: "?"} 发布）")
            appendLine("架构：${info?.abi ?: FfmpegComponent.ABI}    最低系统：Android 9（API ${info?.minSdk ?: 28}）")
            appendLine("许可证：${info?.license ?: "LGPL-2.1-or-later"}")
            appendLine("来源：${info?.source ?: "-"}")
            appendLine("当前生效：${resolved.label}")
            appendLine("执行路径：${resolved.binary.absolutePath}")
            if (activeVer != null) {
                appendLine("已下载组件：v$activeVer（已启用，可随时回滚）")
            } else {
                appendLine("已下载组件：无")
            }
            appendLine("系统：Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
            resolved.limitation?.let { appendLine("说明：$it") }
        }
    }

    // ------------------------------------------------------------------ 检查

    private fun checkUpdate() {
        val url = etUrl.text.toString().trim()
        if (url.isBlank()) {
            setState("请先填写组件更新源（manifest.json 地址）")
            return
        }
        val urlError = ComponentUpdater.checkUrl(url, allowInsecure())
        if (urlError != null) {
            setState(urlError)
            return
        }
        savePrefs()

        runBusy("正在检查更新…") {
            val remote = ComponentUpdater.fetchManifest(url, 15000, allowInsecure())
            lastRemote = remote
            val current = FfmpegComponent.activeVersion(this)
                ?: FfmpegComponent.bundledInfo(this)?.version ?: "0"
            val policy = ComponentUpdater.policyCheck(remote, cbAllowNewer.isChecked, Build.VERSION.SDK_INT, allowInsecure())
            val message = when {
                policy != null -> "更新被拒绝：$policy"
                ComponentUpdater.compareVersion(remote.version, current) > 0 ->
                    "发现新组件 v${remote.version}（当前 v$current，分支 ${remote.branch}，${remote.size / 1024} KB）。" +
                        "点击「下载并应用」开始更新。${remote.notes}"
                ComponentUpdater.compareVersion(remote.version, current) == 0 ->
                    "源端版本与当前一致（v$current）。如需重新安装同一版本，可直接点「下载并应用」。"
                else -> "源端版本 v${remote.version} 低于当前 v$current；如确需降级，可直接点「下载并应用」。"
            }
            log("清单：v${remote.version} 分支 ${remote.branch} ABI ${remote.abi} minSdk ${remote.minSdk}")
            setState(message)
        }
    }

    // ------------------------------------------------------------------ 应用

    private fun applyUpdate() {
        val remote = lastRemote
        if (remote == null) {
            setState("请先点击「检查更新」")
            return
        }
        val policy = ComponentUpdater.policyCheck(remote, cbAllowNewer.isChecked, Build.VERSION.SDK_INT, allowInsecure())
        if (policy != null) {
            setState("更新被拒绝：$policy")
            return
        }

        val oldLabel = FfmpegComponent.resolve(this).label
        runBusy("正在下载组件 v${remote.version}…") {
            val pkg = File(cacheDir, "ffmpeg-component-${System.nanoTime()}.bin")
            try {
                ComponentUpdater.download(
                    remote.url, pkg, remote.size, remote.sha256, allowInsecure()
                ) { read, total ->
                    val pct = if (total > 0) (read * 100 / total) else 0
                    val totalKb = if (total > 0) total / 1024 else 0
                    setState("下载中 $pct%（${read / 1024} / $totalKb KB）")
                }
                log("下载完成，SHA-256 校验通过：${remote.sha256}")

                setState("正在校验并安装组件…")
                val installed = ComponentUpdater.install(this, pkg, remote)
                log("组件安装并通过运行校验：${installed.absolutePath}")

                FfmpegComponent.setActive(this, remote.version)
                lastRemote = null
                val now = FfmpegComponent.resolve(this)
                if (now.binary.absolutePath != installed.absolutePath) {
                    throw IllegalStateException("启用后组件路径异常：${now.binary.absolutePath}")
                }
                log("已启用：${now.label}")
                log("执行路径：${now.binary.absolutePath}")
                withContext(Dispatchers.Main) { refreshSummary() }
                setState(
                    "组件 v${remote.version} 已启用（原 $oldLabel 保留，可随时回滚）。" +
                        "下次压缩即使用新组件，无需重装 APK。"
                )
            } finally {
                pkg.delete()
            }
        }
    }

    // ------------------------------------------------------------------ 校验/回滚/导出

    private fun verifyComponent() {
        runBusy("正在校验当前组件…") {
            val resolved = FfmpegComponent.resolve(this)
            val elf = FfmpegComponent.verifyElf(resolved.binary)
            if (elf.isNotEmpty()) {
                setState("ELF 校验失败：$elf")
                return@runBusy
            }
            val path = resolved.binary.absolutePath
            val sizeKb = resolved.binary.length() / 1024
            log("ELF 校验通过：64 位 / ET_DYN / AArch64，大小 $sizeKb KB")
            log("路径：$path")

            val version = FfmpegRunner.version(resolved.binary, cacheDir)
            if (version != null) {
                log("运行校验通过：ffmpeg version $version")
                setState("组件可用：$version（${resolved.label}）")
            } else {
                log("运行校验失败：当前系统不允许执行该路径，或文件损坏")
                setState("组件无法运行（${resolved.label}）")
            }
            val info = FfmpegComponent.bundledInfo(this)
            if (info?.binarySha256?.isNotEmpty() == true) {
                val sha = ComponentUpdater.sha256(FfmpegComponent.bundledBinary(this))
                if (sha.equals(info.binarySha256, ignoreCase = true)) {
                    log("内置组件 SHA-256 与清单一致")
                } else {
                    log("警告：内置组件 SHA-256 与清单不一致（$sha）")
                }
            }
        }
    }

    private fun rollback() {
        FfmpegComponent.clearActive(this)
        lastRemote = null
        refreshSummary()
        setState("已回滚：当前使用内置组件")
        log("已清除启用标记，内置组件保持不变")
    }

    private fun exportComponent() {
        val ver = FfmpegComponent.activeVersion(this)
        val binary = FfmpegComponent.activeBinary(this)
        if (ver == null || binary == null) {
            toast("当前没有已下载的组件可导出")
            return
        }
        exportLauncher.launch("ffmpeg-$ver-${FfmpegComponent.ABI}.zip")
    }

    private fun doExport(uri: Uri) {
        val binary = FfmpegComponent.activeBinary(this) ?: return
        val ver = binary.parentFile?.name ?: "unknown"
        runBusy("正在导出组件包…") {
            try {
                contentResolver.openOutputStream(uri)?.use { os ->
                    ZipOutputStream(os).use { zos ->
                        zos.putNextEntry(ZipEntry("ffmpeg"))
                        binary.inputStream().use { it.copyTo(zos, 128 * 1024) }
                        zos.closeEntry()

                        zos.putNextEntry(ZipEntry("component.json"))
                        val json = """
                            {
                              "component": "ffmpeg",
                              "version": "$ver",
                              "branch": "${FfmpegComponent.PINNED_BRANCH}",
                              "abi": "${FfmpegComponent.ABI}",
                              "minSdk": ${FfmpegComponent.MIN_API},
                              "sha256": "${ComponentUpdater.sha256(binary)}"
                            }
                        """.trimIndent()
                        zos.write(json.toByteArray())
                        zos.closeEntry()
                    }
                }
                setState("组件包已导出，可用于分发或作为更新源")
                log("导出完成：$uri")
            } catch (e: Throwable) {
                setState("导出失败：${e.message}")
            }
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun runBusy(hint: String, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        setButtonsEnabled(false)
        setState(hint)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Throwable) {
                val msg = e.message ?: e.javaClass.simpleName
                withContext(Dispatchers.Main) {
                    setState("失败：$msg")
                    log("错误：$msg")
                }
            } finally {
                busy = false
                setButtonsEnabled(true)
            }
        }
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        btnCheck.isEnabled = enabled
        btnApply.isEnabled = enabled
        btnVerify.isEnabled = enabled
        btnRollback.isEnabled = enabled
        btnExport.isEnabled = enabled
    }

    private fun setState(text: String) {
        runOnUiThread { tvState.text = text }
    }

    private fun log(msg: String) {
        runOnUiThread {
            logBuf.append(msg).append('\n')
            if (logBuf.length > 60_000) logBuf.delete(0, logBuf.length - 60_000)
            tvLog.text = logBuf
            svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
