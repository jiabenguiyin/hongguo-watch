package com.hongguo.watch.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.text.InputFilter
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.redfruit.RedfruitCredentialTransfer
import com.hongguo.watch.data.writeDownload
import com.hongguo.watch.databinding.ActivitySpecialLoginBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class SpecialLoginActivity : WatchDisplayActivity() {
    companion object {
        const val EXTRA_EXPORT = "export"
        private const val MIME = "application/json"
    }

    private lateinit var binding: ActivitySpecialLoginBinding
    private val account get() = (application as HongguoWatchApp).container.redfruitAccount
    private val exporting by lazy { intent.getBooleanExtra(EXTRA_EXPORT, false) }
    private var exported: String? = null
    private var awaitingSave = false
    private var busy = false

    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) message(R.string.transfer_no_file)
        if (uri != null && !exporting) runTask(R.string.transfer_file_error) {
            val json = withContext(Dispatchers.IO) { readFile(uri) }
            binding.jsonText.setText(json)
            verify(json)
        }
    }

    private val saveFile = registerForActivityResult(ActivityResultContracts.CreateDocument(MIME)) { uri ->
        // 系统可在选择器打开时回收进程。只用当前实例发起保存时的密文，不从 Bundle 恢复。
        val json = exported.takeIf { awaitingSave }
        awaitingSave = false
        when {
            uri == null -> message(R.string.transfer_cancelled)
            json == null -> {
                binding.instructions.setText(R.string.transfer_recreated)
                binding.scroll.scrollTo(0, 0)
                message(R.string.transfer_recreated)
            }
            else -> runTask(R.string.transfer_file_error) {
                withContext(Dispatchers.IO) {
                    require(uri.scheme == "content")
                    checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(json.toByteArray()) }
                }
                message(R.string.transfer_saved)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivitySpecialLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(binding.root, topChrome = binding.toolbar, scrollBodies = listOf(binding.scroll))
        WatchToolbarClock(this, binding.toolbarClock)
        binding.scroll.useWatchScroll(binding.root)
        binding.backButton.setOnClickListener { finish() }
        binding.jsonText.filters = arrayOf(InputFilter.LengthFilter(RedfruitCredentialTransfer.MAX_SIZE))
        binding.fileButton.setOnClickListener {
            try {
                if (exporting) {
                    if (exported == null) return@setOnClickListener
                    awaitingSave = true
                    saveFile.launch(fileName())
                } else openFile.launch(arrayOf(MIME, "text/plain", "application/octet-stream"))
            } catch (_: RuntimeException) {
                awaitingSave = false
                message(if (binding.downloadButton.isVisible) R.string.transfer_not_saved else R.string.transfer_no_picker)
            }
        }

        if (exporting) {
            binding.pageTitle.setText(R.string.export_login)
            binding.paste.isVisible = false
            binding.password.setHint(R.string.transfer_password)
            binding.jsonText.isVisible = false
            binding.primary.setOnClickListener {
                if (exported != null) copyExport() else checkedPassword()?.let(::generateExport)
            }
            binding.fileButton.setText(R.string.transfer_save)
            binding.downloadButton.setOnClickListener { confirmDownload() }
            binding.clearButton.setOnClickListener { clearExport() }
            renderExport()
        } else {
            binding.primary.setOnClickListener { submit(binding.jsonText.text.toString()) }
            binding.paste.setOnClickListener {
                try {
                    val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
                    val text = clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text
                    if (text.isNullOrBlank() || text.length > RedfruitCredentialTransfer.MAX_SIZE) {
                        message(R.string.transfer_empty)
                    } else {
                        binding.jsonText.setText(text.toString())
                        submit(text.toString())
                    }
                } catch (_: RuntimeException) {
                    message(R.string.transfer_clip_error)
                }
            }
        }
    }

    private fun generateExport(password: String) {
        runTask(R.string.transfer_failed) {
            exported = account.exportLogin(password)
            renderExport()
        }
    }

    private fun renderExport() {
        val ready = exported != null
        binding.password.text.clear()
        binding.password.isVisible = !ready
        binding.instructions.setText(if (ready) R.string.transfer_encrypted else R.string.transfer_export_hint)
        binding.fileButton.isVisible = ready
        binding.downloadButton.isVisible = ready && Build.VERSION.SDK_INT >= 29
        binding.clearButton.isVisible = ready
        binding.scroll.scrollTo(0, 0)
        setBusy(busy)
    }

    private fun clearExport() {
        val json = exported ?: return
        exported = null
        awaitingSave = false
        renderExport()
        try {
            val clipboard = getSystemService(ClipboardManager::class.java)
            val clip = clipboard?.primaryClip
            if (clip != null && clip.itemCount == 1 && clip.getItemAt(0).text?.toString() == json) {
                if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        } catch (_: RuntimeException) {
            message(R.string.transfer_clear_clip_error)
            return
        }
        message(R.string.transfer_cleared)
    }

    private fun fileName() = "Hongguo-Login-${System.currentTimeMillis()}.json"

    private fun confirmDownload() {
        if (Build.VERSION.SDK_INT < 29) return
        val json = exported ?: return
        confirmWatchAction(R.string.export_login, getString(R.string.transfer_fallback), R.string.transfer_download) {
            runTask(R.string.transfer_file_error) {
                withContext(Dispatchers.IO) {
                    writeDownload(contentResolver, fileName(), MIME) { uri ->
                        checkNotNull(contentResolver.openOutputStream(uri)).use { it.write(json.toByteArray()) }
                    }
                }
                message(R.string.transfer_saved)
            }
        }
    }

    private fun copyExport() {
        val json = exported ?: return
        try {
            val clip = ClipData.newPlainText(getString(R.string.export_login), json)
            if (Build.VERSION.SDK_INT >= 24) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
            }
            checkNotNull(getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
            message(R.string.transfer_copied)
        } catch (_: RuntimeException) {
            message(R.string.transfer_clip_error)
        }
    }

    private fun readFile(uri: Uri): String {
        require(uri.scheme == "content")
        return checkNotNull(contentResolver.openInputStream(uri)).use { input ->
            val bytes = ByteArray(RedfruitCredentialTransfer.MAX_SIZE + 1)
            var count = 0
            while (count < bytes.size) {
                val size = input.read(bytes, count, bytes.size - count)
                if (size < 0) break
                require(size > 0)
                count += size
            }
            require(count in 1 until bytes.size)
            String(bytes, 0, count, Charsets.UTF_8)
        }
    }

    private fun submit(json: String) {
        if (json.isBlank()) return message(R.string.transfer_empty)
        runTask(R.string.transfer_invalid) { verify(json) }
    }

    private fun checkedPassword(): String? {
        val password = binding.password.text.toString()
        if (RedfruitCredentialTransfer.validPassword(password)) return password
        binding.password.isVisible = true
        binding.password.post {
            binding.password.requestFocus()
            binding.scroll.smoothScrollTo(0, binding.password.top)
            getSystemService(InputMethodManager::class.java)?.showSoftInput(binding.password, InputMethodManager.SHOW_IMPLICIT)
        }
        message(if (password.isEmpty()) R.string.transfer_password_required else R.string.transfer_password_invalid)
        return null
    }

    private suspend fun verify(json: String) {
        if (!RedfruitCredentialTransfer.isEncrypted(json)) return message(R.string.transfer_encrypted_only)
        val password = checkedPassword() ?: return
        val verified = try {
            account.verifyLogin(json, password)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return message(R.string.transfer_verify_failed)
        } catch (_: Exception) {
            return message(R.string.transfer_invalid)
        }
        if (isFinishing || isDestroyed) return
        confirmWatchAction(
            R.string.special_login, getString(R.string.transfer_confirm, verified.name), R.string.transfer_login,
        ) {
            if (!verified.confirm()) message(R.string.transfer_state_changed)
            finish()
        }
    }

    private fun runTask(error: Int, action: suspend () -> Unit) {
        if (busy) return
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(binding.root.windowToken, 0)
        setBusy(true)
        lifecycleScope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message(error)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        binding.primary.setText(when {
            value -> R.string.transfer_wait
            exporting && exported == null -> R.string.transfer_generate
            exporting -> R.string.transfer_copy
            else -> R.string.transfer_login
        })
        for (view in listOf(binding.primary, binding.fileButton, binding.paste, binding.password,
            binding.clearButton, binding.downloadButton, binding.jsonText)) {
            view.isEnabled = !value
        }
    }

    private fun message(id: Int) = Toast.makeText(this, id, Toast.LENGTH_SHORT).show()
}
