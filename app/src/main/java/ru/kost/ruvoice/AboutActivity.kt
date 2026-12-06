package ru.kost.ruvoice

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.util.concurrent.Executors

/**
 * «О программе»: версия, проверка обновлений на своём сервере, скачивание APK прямо в приложении
 * и история версий в браузере. Проверка и скачивание — в одном фоновом потоке, интерфейс через
 * runOnUiThread. Разрешение «Установка неизвестных приложений» спрашивается один раз.
 */
class AboutActivity : AppCompatActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private var busy = false
    private var pending: Updater.Remote? = null
    private lateinit var status: TextView
    private lateinit var progress: LinearProgressIndicator
    private lateinit var check: MaterialButton
    private lateinit var install: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_about)
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        val (name, code) = Updater.installed(this)
        findViewById<TextView>(R.id.version).text = getString(R.string.about_version, name, code)
        findViewById<TextView>(R.id.base).text = getString(R.string.about_base, BuildConfig.UPSTREAM)
        findViewById<TextView>(R.id.body).text = getString(R.string.about_body, name)
        status = findViewById(R.id.updateStatus)
        progress = findViewById(R.id.updateProgress)
        check = findViewById(R.id.checkUpdate)
        install = findViewById(R.id.installUpdate)
        check.setOnClickListener { checkUpdates() }
        install.setOnClickListener { downloadAndInstall() }
        findViewById<MaterialButton>(R.id.history).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateSource.historyUrl())))
            } catch (e: ActivityNotFoundException) {
                status.text = getString(R.string.about_update_failed, e.message ?: "нет браузера")
            }
        }
        findViewById<View>(R.id.models).setOnClickListener {
            startActivity(Intent(this, ModelsActivity::class.java))
        }
        checkUpdates()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    /** Спрашивает version.json и показывает: обновление есть / версия последняя / сервер молчит. */
    private fun checkUpdates() {
        if (busy) return
        busy = true
        check.isEnabled = false
        install.visibility = View.GONE
        progress.visibility = View.GONE
        status.setText(R.string.about_update_checking)
        worker.execute {
            val st = Updater.check(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                check.isEnabled = true
                val r = st.remote
                when {
                    st.error != null -> status.text = getString(R.string.about_update_failed, st.error)
                    r != null && st.hasUpdate -> {
                        pending = r
                        status.text = getString(R.string.about_update_found, r.versionName, r.versionCode, r.size / 1048576)
                        if (r.changelog.isNotBlank()) status.append("\n\n" + r.changelog)
                        install.visibility = View.VISIBLE
                    }
                    r != null -> status.text = getString(R.string.about_update_none, r.versionName)
                    else -> status.setText(R.string.about_update_none_no_data)
                }
            }
        }
    }

    /** Качает APK с докачкой, проверяет sha256 и отдаёт системному установщику. */
    private fun downloadAndInstall() {
        val remote = pending ?: return
        if (busy) return
        busy = true
        check.isEnabled = false
        install.isEnabled = false
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = false
        progress.setProgressCompat(0, false)
        status.text = getString(R.string.about_update_downloading, 0, 0L, remote.size / 1048576)
        worker.execute {
            var error: String? = null
            var apk: java.io.File? = null
            try {
                apk = Updater.download(
                    this, remote,
                    onProgress = { done, total ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            val percent = if (total <= 0L) 0 else ((done * 100) / total).toInt()
                            progress.setProgressCompat(percent, true)
                            status.text = getString(R.string.about_update_downloading, percent, done / 1048576, total / 1048576)
                        }
                    },
                    isCancelled = { isFinishing || isDestroyed },
                )
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            val file = apk
            val err = error
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                check.isEnabled = true
                install.isEnabled = true
                progress.visibility = View.GONE
                if (file == null || err != null) {
                    status.text = getString(R.string.about_update_failed, err ?: "?")
                    return@runOnUiThread
                }
                status.setText(R.string.about_update_ready)
                if (!Updater.canInstall(this)) {
                    // Android 8+: сначала разрешение «Установка неизвестных приложений»
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.about_update_allow_title)
                        .setMessage(R.string.about_update_allow)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            try {
                                startActivity(Updater.installPermissionIntent(this))
                            } catch (e: ActivityNotFoundException) {
                                status.text = getString(R.string.about_update_failed, e.message ?: "?")
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                    return@runOnUiThread
                }
                try {
                    startActivity(Updater.installIntent(this, file))
                } catch (e: ActivityNotFoundException) {
                    status.text = getString(R.string.about_update_failed, e.message ?: "?")
                }
            }
        }
    }
}
