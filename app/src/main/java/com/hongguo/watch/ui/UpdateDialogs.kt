package com.hongguo.watch.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.LanzouShare
import com.hongguo.watch.data.LanzouResolver
import com.hongguo.watch.data.UpdateApkExport
import com.hongguo.watch.data.UpdateApkInstaller
import com.hongguo.watch.data.UpdateChecker
import com.hongguo.watch.data.UpdateMirrorPolicy
import com.hongguo.watch.data.UpdateMirrorSpeedTest
import com.hongguo.watch.databinding.DialogUpdateAvailableBinding
import com.hongguo.watch.databinding.DialogUpdateProgressBinding
import com.hongguo.watch.databinding.DialogUpdateReadyBinding
import com.hongguo.watch.player.PlayerDiagLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** The same update, download and install UI for startup and Settings. */
internal class UpdateDialogs(
    private val activity: WatchDisplayActivity,
) : DefaultLifecycleObserver {
    private var activeDialog: WatchPanel? = null
    private var downloadJob: Job? = null
    private var downloadCancellation: AtomicBoolean? = null
    private var checkingExport = false
    private data class ExportRequest(val file: File, val release: UpdateChecker.Result) {
        val name get() = UpdateApkInstaller.sanitizeFileName(release.apkName ?: file.name)
    }
    private var exportSource: ExportRequest? = null
    private val savePicker = activity.activityResultRegistry.register(
        "save-update-apk", ActivityResultContracts.CreateDocument(UpdateApkInstaller.APK_MIME),
    ) { uri ->
        val request = exportSource
        exportSource = null
        if (request == null) return@register
        if (uri != null) {
            exportFile(request, uri)
        } else if (activeDialog?.isShowing != true && !activity.isFinishing) {
            // Android 10+ 媒体库回退或旧版取消自选文档后，恢复「下载完成」面板以便直接安装或重试。
            showDownloadDone(request.file, request.release)
        }
    }

    init {
        activity.lifecycle.addObserver(this)
    }

    override fun onDestroy(owner: LifecycleOwner) {
        savePicker.unregister()
        downloadCancellation?.set(true)
        downloadJob?.cancel()
        activeDialog?.dismiss()
    }

    fun showLatest() {
        val panel = WatchPanel(activity, activity.getText(R.string.update_latest_title))
        panel.message(activity.getString(R.string.update_latest, "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"))
        panel.confirm(activity.getText(R.string.update_ok)) {}
        show(panel)
    }

    fun showAvailable(result: UpdateChecker.Result) {
        val views = DialogUpdateAvailableBinding.inflate(activity.layoutInflater)
        val hotfix = result.versionName == BuildConfig.VERSION_NAME && result.versionCode != null
        val title = activity.getString(
            if (hotfix) R.string.update_hotfix_title else R.string.update_available_title, result.versionName,
        )
        val dialog = WatchPanel(activity, title)
        dialog.body(views.root)
        views.updateMeta.text = if (hotfix) {
            activity.getString(R.string.update_hotfix_meta, BuildConfig.VERSION_CODE, result.versionCode)
        } else {
            activity.getString(R.string.update_available_meta, BuildConfig.VERSION_NAME, result.versionName)
        }
        val notesColors = ReleaseNotesFormatter.Colors(
            heading = ContextCompat.getColor(activity, R.color.text_primary),
            body = ContextCompat.getColor(activity, R.color.text_primary),
            muted = ContextCompat.getColor(activity, R.color.text_secondary),
        )
        val formatted = ReleaseNotesFormatter.format(result.body, notesColors)
        views.updateNotes.text = formatted.ifBlank {
            activity.getString(R.string.update_notes_missing)
        }
        views.updateNotes.setLineSpacing(0f, 1.15f)

        val pageUrl = result.htmlUrl.ifBlank { UpdateChecker.releasesPageUrl() }
        val later = activity.getText(R.string.update_later)
        if (result.apkUrl.isNullOrBlank()) {
            dialog.actions(activity.getText(R.string.update_open_page), later) {
                dialog.dismiss()
                openUrl(pageUrl)
            }
        } else {
            // 先用轻量信息选择按钮，SHA-256 和系统包校验只在 IO 线程进行。
            val existing = UpdateApkInstaller.localFile(activity, result)
            val downloaded = UpdateApkInstaller.hasCandidate(existing, result.apkSize)
            val action = if (downloaded) R.string.update_install_apk else R.string.update_download_apk
            dialog.actions(activity.getText(action), later) {
                dialog.dismiss()
                if (downloaded) useCached(result, save = false) else startDownload(result)
            }
            views.updateMirrorButton.visibility = View.VISIBLE
            if (downloaded) {
                views.updateMirrorButton.setText(R.string.update_apk_save_short)
                views.updateMirrorButton.setOnClickListener {
                    dialog.dismiss()
                    useCached(result, save = true)
                }
            } else {
                views.updateMirrorButton.setOnClickListener { UpdateMirrorActivity.open(activity, result) }
            }
            views.updateTertiaryButton.visibility = View.VISIBLE
            views.updateTertiaryButton.setOnClickListener {
                dialog.dismiss()
                openUrl(pageUrl)
            }
        }
        result.lanzou?.let { lanzou ->
            views.updateLanzouButton.visibility = View.VISIBLE
            views.updateLanzouButton.setOnClickListener {
                dialog.dismiss()
                openLanzou(lanzou)
            }
        }
        show(dialog)
    }

    private fun startDownload(result: UpdateChecker.Result) {
        val url = result.apkUrl
        if (url.isNullOrBlank()) {
            Toast.makeText(activity, R.string.update_no_apk, Toast.LENGTH_LONG).show()
            return
        }
        downloadCancellation?.set(true)
        downloadJob?.cancel()
        val cancel = AtomicBoolean(false)
        downloadCancellation = cancel

        val views = DialogUpdateProgressBinding.inflate(activity.layoutInflater)
        views.progressLabel.text = activity.getString(R.string.update_downloading_body, 0)
        val dialog = WatchPanel(activity, activity.getText(R.string.update_downloading_title))
        dialog.body(views.root)
        dialog.setOnCancelListener {
            cancel.set(true)
            downloadJob?.cancel()
        }
        dialog.confirm(activity.getText(R.string.update_cancel)) {
            cancel.set(true)
            downloadJob?.cancel()
        }
        show(dialog)

        downloadJob = activity.lifecycleScope.launch {
            try {
                var file: File? = if (result.lanzou != null) {
                    downloadViaLanzou(result, cancel, views, dialog)
                } else {
                    null
                }
                if (file == null) {
                    val preference = (activity.application as HongguoWatchApp)
                        .container.settings.updateMirrorPreferenceNow()
                    val fallback = UpdateMirrorPolicy.downloadCandidateUrls(preference, url)
                    val connection = UpdateTestNetwork.capture(activity)
                    val target = UpdateMirrorSpeedTest.targetFrom(result)
                    val probed = if (preference.mode == UpdateMirrorPolicy.Mode.AUTO &&
                        connection != null && !connection.metered && target != null
                    ) {
                        views.progressBar.isIndeterminate = true
                        views.progressLabel.setText(R.string.update_mirror_test_progress)
                        val measurements = try {
                            withTimeoutOrNull(3_500) {
                                UpdateMirrorSpeedTest.measure(connection.network, target, UpdateMirrorSpeedTest.Profile.QUICK)
                            }
                        } catch (_: IOException) {
                            null
                        }
                        if (connection.isCurrent) {
                            measurements.orEmpty().filter { it.elapsedMs != null }
                                .map { UpdateMirrorPolicy.rewrite(url, it.base) }
                        } else {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                    val candidates = (probed + fallback).distinct()
                    views.progressBar.isIndeterminate = false
                    views.progressLabel.text = activity.getString(R.string.update_downloading_body, 0)
                    file = withContext(Dispatchers.IO) {
                        UpdateApkInstaller.download(
                            context = activity.applicationContext,
                            url = url,
                            apkName = result.apkName,
                            versionName = result.versionName,
                            cancel = cancel,
                            urls = candidates,
                            expectedSize = result.apkSize,
                            expectedSha256 = result.apkSha256,
                            expectedVersionCode = result.versionCode,
                        ) { percent ->
                            activity.runOnUiThread {
                                if (!activity.isDestroyed && dialog.isShowing) {
                                    views.progressBar.progress = percent
                                    views.progressLabel.text = activity.getString(R.string.update_downloading_body, percent)
                                }
                            }
                        }
                    }
                }
                val completed = file
                PlayerDiagLog.i("UpdateApk verified code=${result.versionCode} bytes=${completed.length()}")
                activity.lifecycle.withResumed {
                    if (!activity.isFinishing) {
                        dialog.dismiss()
                        showDownloadDone(completed, result)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!cancel.get() && error !is InterruptedException) {
                    val lanzou = result.lanzou
                    PlayerDiagLog.w("UpdateApk failed reason=${error.javaClass.simpleName}")
                    if (error is UpdateApkInstaller.InvalidPackage) {
                        if (dialog.isShowing) dialog.dismiss()
                        showInvalid(result, error.message)
                    } else if (lanzou != null) {
                        if (dialog.isShowing) dialog.dismiss()
                        showDownloadFailed(result, lanzou, error)
                    } else {
                        val message = activity.getString(
                            R.string.update_download_failed,
                            error.message ?: activity.getString(R.string.error_network),
                        )
                        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                if (dialog.isShowing) dialog.dismiss()
            }
        }
    }

    private suspend fun downloadViaLanzou(
        result: UpdateChecker.Result,
        cancel: AtomicBoolean,
        views: DialogUpdateProgressBinding,
        dialog: WatchPanel,
    ): File? {
        val lanzou = result.lanzou ?: return null
        return try {
            views.progressBar.isIndeterminate = true
            views.progressLabel.setText(R.string.update_lanzou_resolving)
            val resolved = withContext(Dispatchers.IO) { LanzouResolver.resolve(lanzou, cancel) }
            if (cancel.get()) throw InterruptedException("cancelled")
            views.progressBar.isIndeterminate = false
            views.progressLabel.text = activity.getString(R.string.update_downloading_body, 0)
            withContext(Dispatchers.IO) {
                UpdateApkInstaller.download(
                    context = activity.applicationContext,
                    url = resolved.url,
                    apkName = result.apkName,
                    versionName = result.versionName,
                    cancel = cancel,
                    urls = listOf(resolved.url),
                    expectedSize = result.apkSize,
                    expectedSha256 = result.apkSha256,
                    expectedVersionCode = result.versionCode,
                    headers = resolved.headers,
                ) { percent ->
                    activity.runOnUiThread {
                        if (!activity.isDestroyed && dialog.isShowing) {
                            views.progressBar.progress = percent
                            views.progressLabel.text = activity.getString(R.string.update_downloading_body, percent)
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cancelled: InterruptedException) {
            throw cancelled
        } catch (invalid: UpdateApkInstaller.InvalidPackage) {
            throw invalid
        } catch (error: Exception) {
            if (cancel.get()) throw InterruptedException("cancelled")
            Log.w("UpdateApk", "lanzou auto download failed: ${error.javaClass.simpleName}")
            null
        }
    }

    private fun useCached(result: UpdateChecker.Result, save: Boolean) {
        val progress = WatchPanel(activity, activity.getText(R.string.update_verifying))
        show(progress)
        activity.lifecycleScope.launch {
            val file = try {
                withContext(Dispatchers.IO) {
                    UpdateApkInstaller.verifiedCache(activity.applicationContext, result)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PlayerDiagLog.w("UpdateApk cache_invalid reason=${e.javaClass.simpleName}")
                if (progress.isShowing) showInvalid(result, (e as? UpdateApkInstaller.InvalidPackage)?.message)
                return@launch
            }
            activity.lifecycle.withResumed {
                if (!progress.isShowing || activity.isFinishing) return@withResumed
                progress.dismiss()
                when {
                    file == null -> showInvalid(result)
                    save -> saveApk(file, result)
                    else -> {
                        showDownloadDone(file, result)
                        installApk(file)
                    }
                }
            }
        }
    }

    private fun showInvalid(result: UpdateChecker.Result, reason: String? = null) {
        val dialog = WatchPanel(activity, activity.getText(R.string.update_apk_invalid))
        dialog.message(reason ?: activity.getString(R.string.update_apk_incomplete))
        dialog.actions(activity.getText(R.string.update_download_apk), activity.getText(R.string.update_later)) {
            dialog.dismiss()
            startDownload(result)
        }
        show(dialog)
    }

    private fun saveApk(file: File, result: UpdateChecker.Result) {
        val request = ExportRequest(file, result)
        if (Build.VERSION.SDK_INT >= 29) exportFile(request, null)
        else pickDestination(request)
    }

    private fun pickDestination(request: ExportRequest) {
        exportSource = request
        runCatching { savePicker.launch(request.name) }.onFailure {
            exportSource = null
            Toast.makeText(activity, R.string.update_apk_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun exportFile(request: ExportRequest, uri: Uri?) {
        val progress = WatchPanel(activity, activity.getText(R.string.update_apk_saving))
        show(progress)
        activity.lifecycleScope.launch {
            val saved = try {
                withContext(Dispatchers.IO) {
                    val resolver = activity.contentResolver
                    when {
                        uri != null -> {
                            UpdateApkExport.copy(resolver, request.file, uri)
                            uri
                        }
                        Build.VERSION.SDK_INT >= 29 -> UpdateApkExport.toDownloads(resolver, request.file, request.name)
                        else -> throw IOException()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PlayerDiagLog.w("UpdateApk save_failed reason=${e.javaClass.simpleName}")
                activity.lifecycle.withResumed {
                    if (!progress.isShowing || activity.isFinishing) return@withResumed
                    progress.dismiss()
                    if (uri == null) pickDestination(request)
                    else Toast.makeText(activity, R.string.update_apk_save_failed, Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            activity.lifecycle.withResumed {
                if (!progress.isShowing || activity.isFinishing) return@withResumed
                val done = WatchPanel(activity, activity.getText(R.string.update_apk_saved))
                val hint = if (uri == null) R.string.update_apk_saved_downloads else R.string.update_apk_saved_document
                val ready = bindPackageInfo(done, request.file, request.release, hint)
                if (uri == null) {
                    // 只直接打开应用刚写入 Downloads 的副本。自选文档交给用户的文件管理器。
                    done.actions(activity.getText(R.string.update_apk_open_saved), activity.getText(R.string.update_later)) {
                        openSaved(done, saved, request, ready)
                    }
                } else done.confirm(activity.getText(R.string.update_ok)) {}
                show(done)
            }
        }
    }

    private fun openSaved(dialog: WatchPanel, saved: Uri, request: ExportRequest, ready: DialogUpdateReadyBinding) {
        if (checkingExport) return
        checkingExport = true
        ready.apkHint.setText(R.string.update_verifying)
        activity.lifecycleScope.launch {
            try {
                val valid = withContext(Dispatchers.IO) {
                    runCatching {
                        UpdateApkExport.matches(activity.contentResolver, saved, request.file, request.release.apkSha256)
                    }.getOrDefault(false)
                }
                activity.lifecycle.withResumed {
                    if (!dialog.isShowing || activity.isFinishing) return@withResumed
                    if (valid) installApk(request.file, saved)
                    else {
                        showDownloadDone(request.file, request.release)
                        Toast.makeText(activity, R.string.update_apk_saved_changed, Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                checkingExport = false
                if (dialog.isShowing) ready.apkHint.setText(R.string.update_apk_saved_downloads)
            }
        }
    }

    private fun bindPackageInfo(
        dialog: WatchPanel, file: File, result: UpdateChecker.Result, hint: Int,
    ): DialogUpdateReadyBinding {
        val ready = DialogUpdateReadyBinding.inflate(activity.layoutInflater)
        val version = result.versionCode?.let { "${result.versionName} ($it)" } ?: result.versionName
        ready.apkInfo.text = activity.getString(
            R.string.update_apk_info, version, Formatter.formatShortFileSize(activity, file.length()),
        )
        ready.apkHint.setText(hint)
        dialog.body(ready.root)
        return ready
    }

    private fun showDownloadDone(file: File, result: UpdateChecker.Result) {
        val dialog = WatchPanel(activity, activity.getText(R.string.update_download_done))
        bindPackageInfo(dialog, file, result, R.string.update_signing_note)
        dialog.option(activity.getText(R.string.update_apk_save)) { saveApk(file, result) }
        dialog.actions(activity.getText(R.string.update_install_apk), activity.getText(R.string.update_later)) {
            // 保留窗口。授权、取消或系统安装失败后返回，仍可重试或另存。
            installApk(file)
        }
        show(dialog)
    }

    private fun showDownloadFailed(result: UpdateChecker.Result, lanzou: LanzouShare, error: Exception) {
        val panel = WatchPanel(activity, activity.getText(R.string.update_download_failed_title))
        panel.message(
            activity.getString(
                R.string.update_download_failed_body,
                error.message ?: activity.getString(R.string.error_network),
            ),
        )
        panel.actions(
            accept = activity.getText(R.string.update_lanzou_download),
            decline = activity.getText(R.string.update_retry),
            onDecline = {
                panel.dismiss()
                startDownload(result)
            },
            onAccept = {
                panel.dismiss()
                openLanzou(lanzou)
            },
        )
        show(panel)
    }

    private fun installApk(file: File, saved: Uri? = null) {
        runCatching {
            if (saved == null) UpdateApkInstaller.install(activity, file)
            else UpdateApkInstaller.requestInstall(activity, saved)
        }.onSuccess {
            PlayerDiagLog.i("UpdateApk installer_requested exported=${saved != null} bytes=${file.length()}")
        }.onFailure { error ->
            PlayerDiagLog.w("UpdateApk installer_not_started reason=${error.javaClass.simpleName}")
            val message = if (error is SecurityException && error.message == "need_install_permission") {
                activity.getString(R.string.update_install_permission)
            } else activity.getString(R.string.update_install_failed, error.message ?: activity.getString(R.string.error_generic))
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun openUrl(url: String) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.onFailure {
            Toast.makeText(activity, R.string.error_generic, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openLanzou(share: LanzouShare) {
        share.password?.let { password ->
            copyToClipboard("lanzou_password", password)
            Toast.makeText(
                activity,
                activity.getString(R.string.update_lanzou_password_copied, password),
                Toast.LENGTH_LONG,
            ).show()
        }
        val opened = runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(share.url)))
        }.isSuccess
        if (!opened) {
            copyToClipboard("lanzou_url", share.url)
            Toast.makeText(activity, R.string.update_lanzou_copied_fallback, Toast.LENGTH_LONG).show()
        }
    }

    private fun copyToClipboard(label: String, value: String) {
        runCatching {
            activity.getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText(label, value))
        }
    }

    private fun show(dialog: WatchPanel) {
        if (activity.isFinishing || activity.isDestroyed) return
        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.show()
    }
}
