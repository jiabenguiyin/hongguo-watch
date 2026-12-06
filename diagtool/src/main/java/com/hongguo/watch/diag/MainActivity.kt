package com.hongguo.watch.diag

import android.Manifest
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.diag.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        renderProfile()
        binding.btnCollectUpload.setOnClickListener { runCollect(upload = true) }
        binding.btnCollectOnly.setOnClickListener { runCollect(upload = false) }
        binding.btnRequestPerms.setOnClickListener { requestAllPracticalPerms() }
    }

    private fun renderProfile() {
        val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager
        val mem = am?.memoryClass ?: 0
        val metrics = resources.displayMetrics
        binding.profileBrief.text = buildString {
            appendLine("机型 ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("ABI ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("SDK ${Build.VERSION.SDK_INT} / ${Build.VERSION.RELEASE}")
            appendLine("屏幕 ${metrics.widthPixels}x${metrics.heightPixels}")
            appendLine("memClass ${mem}MB  lowRam=${am?.isLowRamDevice == true}")
            append("目标 ${BuildConfig.TARGET_APP_ID}")
        }
    }

    private fun runCollect(upload: Boolean) {
        if (busy) return
        busy = true
        binding.status.setText(R.string.status_working)
        binding.logView.text = "采集中，请稍候…"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DiagCollector(this@MainActivity).collect() }
            }
            result.fold(
                onSuccess = { collected ->
                    val header = if (collected.logcatEmpty) {
                        "⚠️ logcat 为空（读不到系统崩溃日志）\n" +
                            "PC 执行：\nadb shell pm grant ${packageName} android.permission.READ_LOGS\n" +
                            "然后再复现闪退并采集。\n\n"
                    } else {
                        ""
                    }
                    binding.logView.text = header + collected.summary
                    if (collected.logcatEmpty) {
                        Toast.makeText(
                            this@MainActivity,
                            R.string.toast_logcat_empty,
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    if (!upload) {
                        binding.status.setText(
                            if (collected.logcatEmpty) R.string.status_logcat_empty else R.string.status_done,
                        )
                        busy = false
                        Toast.makeText(
                            this@MainActivity,
                            "已采集 ${collected.eventLines.size} 条，未上传",
                            Toast.LENGTH_SHORT,
                        ).show()
                        return@launch
                    }
                    binding.status.setText(R.string.status_uploading)
                    val uploadResult = withContext(Dispatchers.IO) {
                        runCatching {
                            DiagUploader.uploadEvents(
                                installId = collected.installId,
                                eventLines = collected.eventLines,
                            )
                        }
                    }
                    uploadResult.fold(
                        onSuccess = { ok ->
                            binding.status.text = if (collected.logcatEmpty) {
                                getString(R.string.status_logcat_empty) +
                                    " · 已上传 ${ok.uploadedEventCount} 条"
                            } else {
                                getString(R.string.status_done) +
                                    " · 已上传 ${ok.uploadedEventCount} 条"
                            }
                            binding.logView.append(
                                "\n\n上传成功 install_id=${collected.installId}\n" +
                                    "事件 ${ok.uploadedEventCount} 条\n" +
                                    "报告 ${collected.reportFile.absolutePath}",
                            )
                            Toast.makeText(
                                this@MainActivity,
                                "上传成功 ${ok.uploadedEventCount} 条",
                                Toast.LENGTH_LONG,
                            ).show()
                        },
                        onFailure = { err ->
                            binding.status.setText(R.string.status_failed)
                            binding.logView.append("\n\n上传失败：${err.message}")
                            Toast.makeText(
                                this@MainActivity,
                                err.message ?: "上传失败",
                                Toast.LENGTH_LONG,
                            ).show()
                        },
                    )
                    busy = false
                },
                onFailure = { err ->
                    binding.status.setText(R.string.status_failed)
                    binding.logView.text = "采集失败：${err.message}"
                    busy = false
                },
            )
        }
    }

    private fun requestAllPracticalPerms() {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 23) {
            val candidates = listOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
                Manifest.permission.READ_LOGS,
            )
            for (p in candidates) {
                if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                    need += p
                }
            }
        }
        if (need.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, need.toTypedArray(), REQ_PERMS)
        }
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
        }
        // 用量访问（可选）
        runCatching {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        Toast.makeText(this, "已发起权限申请；部分权限需系统授权", Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQ_PERMS = 1001
    }
}
