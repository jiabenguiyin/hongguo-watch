package com.hongguo.watch.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import android.util.Log
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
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
import com.hongguo.watch.data.UpdatePhoneLinks
import com.hongguo.watch.data.UpdateTransfer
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

/** The same update, download and install UI for startup and Settings. */
internal class UpdateDialogs(
    private val activity: WatchDisplayActivity,
) : DefaultLifecycleObserver {
    private var activeDialog: WatchPanel? = null
    private var downloadJob: Job? = null
    private var activeTransfer: UpdateTransfer? = null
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
        activeTransfer?.cancel()
        downloadJob?.cancel()
        activeDialog?.dismiss()
    }

    fun showLatest(result: UpdateChecker.Result) {
        val panel = WatchPanel(activity, activity.getText(R.string.update_latest_title))
        panel.message(activity.getString(R.string.update_latest, "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"))
        panel.option(activity.getText(R.string.update_phone_download)) { showPhone(result) }
        panel.confirm(activity.getText(R.string.update_ok)) {}
        show(panel)
    }

    fun showCheckFailed(retry: () -> Unit) {
        val panel = WatchPanel(activity, activity.getText(R.string.update_check_failed_title))
        panel.message(activity.getString(R.string.update_check_failed_hint))
        panel.option(activity.getText(R.string.update_phone_download)) { showPhone(null) }
        panel.actions(activity.getText(R.string.watch_try_again)) {
            panel.dismiss()
            retry()
        }
        show(panel)
    }

    private fun showPhone(result: UpdateChecker.Result?, preferShare: Boolean = true) {
        if (activity.isDestroyed || activity.isFinishing) return
        val share = UpdatePhoneLinks.lanzou(result?.lanzou)
        val useShare = preferShare && share != null
        val url = if (useShare) checkNotNull(share) else UpdatePhoneLinks.github(result?.tagName)
        val title = if (useShare) R.string.update_phone_lanzou else R.string.update_phone_github
        val panel = WatchPanel(activity, activity.getText(title))
        val image = ImageView(activity).apply {
            contentDescription = activity.getString(title)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        panel.listBody(image)
        if (share == null) {
            panel.confirm(activity.getText(R.string.update_phone_back)) {}
        } else {
            panel.actions(
                accept = if (useShare) "GitHub" else activity.getText(R.string.update_lanzou_short),
                decline = activity.getText(R.string.update_phone_back),
            ) {
                panel.dismiss()
                showPhone(result, !useShare)
            }
        }
        image.doOnLayout {
            val size = minOf(it.width, it.height).coerceIn(96, 640)
            activity.lifecycleScope.launch {
                val code = withContext(Dispatchers.Default) { readerQr(url, size) }
                if (panel.isShowing) image.setImageBitmap(code)
            }
        }
        panel.show()
    }

    fun showAvailable(result: UpdateChecker.Result) {
        val views = DialogUpdateAvailableBinding.inflate(activity.layoutInflater)
        val hotfix = result.versionName == BuildConfig.VERSION_NAME && result.versionCode != null
        val title = when {
            hotfix -> activity.getString(R.string.update_hotfix_title, result.versionName)
            WatchUi.isCompactWatch(activity) -> activity.getString(R.string.update_compact_title)
            else -> activity.getString(R.string.update_available_title, result.versionName)
        }
        val dialog = WatchPanel(activity, title)
        dialog.body(views.root)
        views.updatePhoneButton.setOnClickListener { showPhone(result) }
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

    private enum class Source { AUTO, SELECTED, GITHUB }

    private fun chooseSource(result: UpdateChecker.Result) {
        val panel = WatchPanel(activity, activity.getText(R.string.update_change_source))
        panel.option(activity.getText(R.string.update_use_mirror)) { startDownload(result, Source.SELECTED) }
        panel.option(activity.getText(R.string.update_pick_again)) {
            showAvailable(result)
            UpdateMirrorActivity.open(activity, result)
        }
        panel.option(activity.getText(R.string.update_use_github)) { startDownload(result, Source.GITHUB) }
        result.lanzou?.let { share ->
            panel.option(activity.getText(R.string.update_lanzou_download)) { openLanzou(share) }
        }
        panel.option(activity.getText(R.string.update_phone_download)) { showPhone(result) }
        show(panel)
    }

    private fun startDownload(result: UpdateChecker.Result, source: Source = Source.AUTO) {
        val url = result.apkUrl
        if (url.isNullOrBlank()) {
            Toast.makeText(activity, R.string.update_no_apk, Toast.LENGTH_LONG).show()
            return
        }
        activeTransfer?.cancel()
        downloadJob?.cancel()
        val transfer = UpdateTransfer()
        activeTransfer = transfer
        val views = DialogUpdateProgressBinding.inflate(activity.layoutInflater)
        val dialog = WatchPanel(activity, activity.getText(R.string.update_downloading_title))
        dialog.body(views.root)
        fun stop() {
            transfer.cancel()
            if (activeTransfer === transfer) downloadJob?.cancel()
        }
        dialog.setOnCancelListener { stop() }
        dialog.actions(activity.getText(R.string.update_change_source)) {
            stop()
            dialog.dismiss()
            chooseSource(result)
        }
        fun connecting(label: String) {
            views.progressBar.isIndeterminate = true
            views.progressLabel.text = label
        }
        connecting(activity.getString(R.string.update_connecting))
        show(dialog)

        suspend fun fetch(candidates: List<String>, headers: Map<String, String> = emptyMap()): File =
            withContext(Dispatchers.IO) {
                transfer.run {
                    UpdateApkInstaller.download(
                        context = activity.applicationContext,
                        url = candidates.first(),
                        apkName = result.apkName,
                        versionName = result.versionName,
                        cancel = transfer.stopped,
                        urls = candidates,
                        expectedSize = result.apkSize,
                        expectedSha256 = result.apkSha256,
                        expectedVersionCode = result.versionCode,
                        headers = headers,
                        onAttempt = { number, total ->
                            activity.runOnUiThread {
                                if (dialog.isShowing && !transfer.stopped.get()) {
                                    connecting(if (total > 1) activity.getString(R.string.update_try_source, number, total)
                                        else activity.getString(R.string.update_connecting))
                                }
                            }
                        },
                    ) { percent ->
                        if (percent > 0) activity.runOnUiThread {
                            if (!activity.isDestroyed && dialog.isShowing && !transfer.stopped.get()) {
                                views.progressBar.isIndeterminate = false
                                views.progressBar.progress = percent
                                views.progressLabel.text = activity.getString(R.string.update_downloading_body, percent)
                            }
                        }
                    }
                }
            }

        downloadJob = activity.lifecycleScope.launch {
            try {
                val preference = (activity.application as HongguoWatchApp)
                    .container.settings.updateMirrorPreferenceNow()
                val share = result.lanzou
                // 尊重用户明确选定的线路。自动模式才先尝试发布说明中的蓝奏云。
                val fromShare = if (source == Source.AUTO && preference.mode == UpdateMirrorPolicy.Mode.AUTO &&
                    share != null
                ) {
                    try {
                        connecting(activity.getString(R.string.update_lanzou_resolving))
                        val resolved = withContext(Dispatchers.IO) {
                            transfer.resolve { LanzouResolver.resolve(share, transfer.stopped) }
                        }
                        fetch(listOf(resolved.url), resolved.headers)
                    } catch (e: Exception) {
                        if (transfer.stopped.get() || e is CancellationException || e is InterruptedException ||
                            e is UpdateApkInstaller.InvalidPackage
                        ) throw e
                        Log.w("UpdateApk", "lanzou auto download failed: ${e.javaClass.simpleName}")
                        null
                    }
                } else null
                val completed = fromShare ?: if (source == Source.GITHUB) fetch(listOf(url)) else {
                    val fallback = UpdateMirrorPolicy.downloadCandidateUrls(preference, url)
                    val connection = UpdateTestNetwork.capture(activity)
                    val target = UpdateMirrorSpeedTest.targetFrom(result)
                    val probed = if (preference.mode == UpdateMirrorPolicy.Mode.AUTO &&
                        connection != null && !connection.metered && target != null
                    ) {
                        connecting(activity.getString(R.string.update_mirror_test_progress))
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
                        } else emptyList()
                    } else emptyList()
                    fetch((probed + fallback).distinct().ifEmpty { listOf(url) })
                }
                PlayerDiagLog.i("UpdateApk verified code=${result.versionCode} bytes=${completed.length()}")
                activity.lifecycle.withResumed {
                    if (!activity.isFinishing && dialog.isShowing && !transfer.stopped.get()) {
                        dialog.dismiss()
                        showDownloadDone(completed, result)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!transfer.stopped.get() && error !is InterruptedException) {
                    PlayerDiagLog.w("UpdateApk failed reason=${error.javaClass.simpleName}")
                    activity.lifecycle.withResumed {
                        if (!activity.isFinishing && dialog.isShowing && !transfer.stopped.get()) {
                            dialog.dismiss()
                            if (error is UpdateApkInstaller.InvalidPackage) showInvalid(result, error.message)
                            else showDownloadFailed(result)
                        }
                    }
                }
            } finally {
                if (activeTransfer === transfer) activeTransfer = null
                if (dialog.isShowing) dialog.dismiss()
            }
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
        dialog.option(activity.getText(R.string.update_phone_download)) { showPhone(result) }
        dialog.option(activity.getText(R.string.update_change_source)) { chooseSource(result) }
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

    private fun showDownloadFailed(result: UpdateChecker.Result) {
        val panel = WatchPanel(activity, activity.getText(R.string.update_download_failed_title))
        panel.message(activity.getString(R.string.update_failed_try_source))
        panel.option(activity.getText(R.string.update_phone_download)) { showPhone(result) }
        panel.actions(
            accept = activity.getText(R.string.update_retry),
            decline = activity.getText(R.string.update_change_source),
            onDecline = { chooseSource(result) },
            onAccept = { startDownload(result) },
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
