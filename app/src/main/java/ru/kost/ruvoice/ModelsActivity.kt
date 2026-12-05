package ru.kost.ruvoice

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * «Модели движка»: показывает состояние шести файлов ONNX (размер и sha256 по манифесту),
 * качает недостающие с докачкой и проверкой хеша. Тяжёлая работа — в одном фоновом потоке,
 * интерфейс обновляется через runOnUiThread.
 */
class ModelsActivity : AppCompatActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val cancelled = AtomicBoolean(false)
    private val prefs by lazy { Prefs(this) }
    private var busy = false
    private lateinit var dir: File
    private lateinit var filesBox: LinearLayout
    private lateinit var packsBox: LinearLayout
    private lateinit var progress: LinearProgressIndicator
    private lateinit var status: TextView
    private lateinit var action: MaterialButton
    private lateinit var cancel: MaterialButton
    private val rows = HashMap<String, TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_models)
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        filesBox = findViewById(R.id.files)
        packsBox = findViewById(R.id.packs)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        action = findViewById(R.id.action)
        cancel = findViewById(R.id.cancel)
        dir = ModelStore.dir(this)

        action.setOnClickListener { startSync() }
        cancel.setOnClickListener {
            cancelled.set(true)
            status.setText(R.string.models_cancelling)
        }
        refreshStates()
        refreshPacks()
    }

    override fun onDestroy() {
        cancelled.set(true)
        worker.shutdownNow()
        super.onDestroy()
    }

    /** Показывает текущее состояние файлов, ничего не скачивая (хеши считаются в фоне). */
    private fun refreshStates() {
        busy = true
        action.isEnabled = false
        progress.visibility = View.GONE
        status.setText(R.string.models_checking)
        worker.execute {
            val lines = ArrayList<Triple<String, Long, ModelStore.State>>()
            val problem = try {
                val man = ModelStore.fetchManifest()
                for (spec in man.files) lines += Triple(spec.name, spec.size, ModelStore.state(dir, spec))
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                filesBox.removeAllViews()
                rows.clear()
                for ((name, size, st) in lines) {
                    val tv = TextView(this)
                    tv.textSize = 14f
                    tv.setPadding(0, 6, 0, 6)
                    filesBox.addView(tv)
                    rows[name] = tv
                    tv.text = "$name · ${size / 1048576} МБ · ${stateText(st)}"
                }
                busy = false
                action.isEnabled = true
                if (problem != null) {
                    status.text = getString(R.string.models_manifest_failed, problem)
                    action.setText(R.string.models_retry)
                } else if (lines.isNotEmpty() && lines.all { it.third == ModelStore.State.OK }) {
                    status.setText(R.string.models_all_ok)
                    action.setText(R.string.models_recheck)
                } else {
                    status.setText(R.string.models_some_missing)
                    action.setText(R.string.models_download)
                }
            }
        }
    }

    private fun startSync() {
        if (busy) return
        busy = true
        cancelled.set(false)
        action.isEnabled = false
        cancel.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        status.setText(R.string.models_starting)
        worker.execute {
            val res = try {
                ModelStore.sync(
                    dir,
                    onProgress = { p ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            progress.isIndeterminate = false
                            progress.setProgressCompat(p.percent, true)
                            status.text = getString(R.string.models_progress, p.percent, p.megabytesDone, p.megabytesTotal, p.name)
                            rows[p.name]?.text = "${p.name} · ${p.fileSize / 1048576} МБ · ${stateText(ModelStore.State.MISSING)}"
                        }
                    },
                    isCancelled = { cancelled.get() },
                )
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                cancel.visibility = View.GONE
                progress.visibility = View.GONE
                action.isEnabled = true
                if (res == null) {
                    status.setText(R.string.models_sync_failed)
                    action.setText(R.string.models_retry)
                } else if (res.ok) {
                    status.text = getString(R.string.models_done, res.summary())
                    action.setText(R.string.models_recheck)
                } else {
                    status.text = getString(R.string.models_failed, res.failed.joinToString("; "))
                    action.setText(R.string.models_retry)
                }
                refreshStates()
            }
        }
    }

    private fun stateText(st: ModelStore.State): String = when (st) {
        ModelStore.State.OK -> getString(R.string.models_state_ok)
        ModelStore.State.BAD -> getString(R.string.models_state_bad)
        ModelStore.State.MISSING -> getString(R.string.models_state_missing)
    }

    // ---- паки голосов: тот же экран, свой манифест и свой каталог ----

    /** Список наборов с сервера: строка «название · голосов · размер · состояние» и кнопка. */
    private fun refreshPacks() {
        packsBox.removeAllViews()
        val wait = TextView(this).apply {
            textSize = 14f
            setPadding(0, 6, 0, 6)
            setText(R.string.packnet_checking)
        }
        packsBox.addView(wait)
        worker.execute {
            val list = try {
                PackStore.fetchManifest()
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    wait.text = getString(R.string.packnet_manifest_failed, e.message ?: e.javaClass.simpleName)
                }
                return@execute
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                packsBox.removeAllViews()
                for (spec in list) packsBox.addView(packRow(spec))
            }
        }
    }

    private fun packRow(spec: PackStore.Spec): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 4, 0, 4)
        }
        val label = TextView(this).apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val button = MaterialButton(this)
        val installed = PackStore.installed(this, spec.id)
        // Голоса набора в терминах движка: "<id пака>/<диктор>", как их отдаёт Speaker.names.
        val names = if (installed) Packs.installed(filesDir).firstOrNull { it.id == spec.id }
            ?.speakers?.keys?.map { "${spec.id}/$it" } ?: emptyList() else emptyList()
        val hidden = prefs.hiddenVoices
        val shownCount = names.count { it !in hidden }
        label.text = getString(
            R.string.packnet_row, spec.title, spec.voices, spec.size / 1048576,
            getString(if (installed) R.string.packnet_state_ok else R.string.packnet_state_missing),
        ) + if (installed && names.isNotEmpty()) " · " + getString(R.string.packnet_shown, shownCount, names.size) else ""
        button.setText(if (installed) R.string.packnet_remove else R.string.packnet_install)
        button.setOnClickListener {
            if (PackStore.installed(this, spec.id)) removePack(spec) else installPack(spec)
        }
        row.addView(label)
        // Отключить/включить набор целиком: голоса уходят из списка читалок, файлы (85 МБ) остаются
        // на месте — включить обратно можно без повторной загрузки.
        if (installed && names.isNotEmpty()) {
            val toggle = MaterialButton(this)
            val allHidden = shownCount == 0
            toggle.setText(if (allHidden) R.string.packnet_enable else R.string.packnet_disable)
            toggle.setOnClickListener {
                val h = prefs.hiddenVoices
                prefs.hiddenVoices = if (allHidden) h - names.toSet() else h + names.toSet()
                status.text = getString(if (allHidden) R.string.packnet_enabled else R.string.packnet_disabled, spec.title)
                refreshPacks()
            }
            row.addView(toggle)
        }
        row.addView(button)
        return row
    }

    private fun installPack(spec: PackStore.Spec) {
        if (busy) return
        busy = true
        cancelled.set(false)
        setPacksEnabled(false)
        action.isEnabled = false
        cancel.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = false
        progress.setProgressCompat(0, false)
        status.text = getString(R.string.packnet_progress, spec.title, 0L, spec.size / 1048576)
        worker.execute {
            val error = try {
                PackStore.install(
                    this, spec,
                    onProgress = { done, total ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            progress.setProgressCompat(if (total <= 0L) 0 else ((done * 100) / total).toInt(), true)
                            status.text = getString(R.string.packnet_progress, spec.title, done / 1048576, total / 1048576)
                        }
                    },
                    isCancelled = { cancelled.get() },
                )
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    status.text = getString(R.string.packnet_unpacking, spec.title)
                }
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                cancel.visibility = View.GONE
                progress.visibility = View.GONE
                action.isEnabled = true
                setPacksEnabled(true)
                status.text = if (error == null) getString(R.string.packnet_done, spec.title)
                else getString(R.string.packnet_failed, spec.title, error)
                refreshPacks()
            }
        }
    }

    private fun removePack(spec: PackStore.Spec) {
        if (busy) return
        val ok = PackStore.remove(this, spec.id)
        status.text = if (ok) getString(R.string.packnet_removed, spec.title)
        else getString(R.string.packnet_remove_failed, spec.title)
        refreshPacks()
    }

    /** Во время установки кнопки паков не дёргаются: работа идёт в одном фоновом потоке. */
    private fun setPacksEnabled(enabled: Boolean) {
        for (i in 0 until packsBox.childCount) {
            val child = packsBox.getChildAt(i)
            if (child is LinearLayout) {
                for (j in 0 until child.childCount) {
                    (child.getChildAt(j) as? MaterialButton)?.isEnabled = enabled
                }
            }
        }
    }
}
