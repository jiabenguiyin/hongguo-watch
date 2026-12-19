package com.hongguo.watch.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.view.View
import android.widget.Toast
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
import com.hongguo.watch.data.UpdateApkInstaller
import com.hongguo.watch.data.UpdateChecker
import com.hongguo.watch.data.UpdateMirrorPolicy
import com.hongguo.watch.data.UpdateMirrorSpeedTest
import com.hongguo.watch.databinding.DialogUpdateAvailableBinding
import com.hongguo.watch.databinding.DialogUpdateProgressBinding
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

    init {
        activity.lifecycle.addObserver(this)
    }

    override fun onDestroy(owner: LifecycleOwner) {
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
            val existing = UpdateApkInstaller.resolveLocalFile(activity, result.apkName, result.versionName)
            val downloaded = UpdateApkInstaller.isAcceptableApk(
                existing,
                expectedSize = result.apkSize,
                expectedSha256 = result.apkSha256,
            )
            val action = if (downloaded) R.string.update_install_apk else R.string.update_download_apk
            dialog.actions(activity.getText(action), later) {
                dialog.dismiss()
                if (downloaded) installApk(existing) else startDownload(result)
            }
            views.updateMirrorButton.visibility = if (downloaded) View.GONE else View.VISIBLE
            views.updateMirrorButton.setOnClickListener { UpdateMirrorActivity.open(activity, result) }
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
                activity.lifecycle.withResumed {
                    if (!activity.isFinishing) {
                        dialog.dismiss()
                        showDownloadDone(completed)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!cancel.get() && error !is InterruptedException) {
                    val lanzou = result.lanzou
                    if (lanzou != null) {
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
        } catch (error: Exception) {
            if (cancel.get()) throw InterruptedException("cancelled")
            Log.w("UpdateApk", "lanzou auto download failed: ${error.message}")
            null
        }
    }

    private fun showDownloadDone(file: File) {
        val message = file.name + "\n\n" + activity.getString(R.string.update_signing_note)
        val dialog = WatchPanel(activity, activity.getText(R.string.update_download_done))
        dialog.message(message)
        dialog.actions(activity.getText(R.string.update_install_apk), activity.getText(R.string.update_later)) {
            dialog.dismiss()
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

    private fun installApk(file: File) {
        runCatching { UpdateApkInstaller.install(activity, file) }.onFailure { error ->
            val message = if (error is SecurityException) activity.getString(R.string.update_install_permission)
            else activity.getString(R.string.update_install_failed, error.message ?: activity.getString(R.string.error_generic))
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
