package ru.kost.ruvoice

import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Модели движка по сети: манифест с размерами и sha256, докачка с места обрыва (Range),
 * проверка хеша и атомарная замена файла. Один адрес в [BASE] — чтобы переехать на
 * GitHub Releases без правок кода.
 */
object ModelStore {
    private const val TAG = "RuOnix"

    /** Откуда берутся модели: каталог, где лежат models.json и шесть файлов ONNX. */
    // Адрес раздачи приходит из BuildConfig (gradle.properties, в git не лежит):
    // в публичной сборке — GitHub Releases, в личной — свой сервер.
    const val BASE = BuildConfig.UPDATE_BASE + "models/"

    data class FileSpec(val name: String, val size: Long, val sha256: String)

    data class Manifest(val totalBytes: Long, val files: List<FileSpec>)

    /** Состояние одного файла: есть и совпал по sha256, есть но битый, качается, отсутствует. */
    enum class State { OK, BAD, MISSING }

    class Progress(
        val index: Int,
        val count: Int,
        val name: String,
        val fileDone: Long,
        val fileSize: Long,
        val totalDone: Long,
        val totalSize: Long,
    ) {
        val percent: Int get() = if (totalSize <= 0L) 0 else ((totalDone * 100) / totalSize).toInt()
        val megabytesDone: Long get() = totalDone / 1048576
        val megabytesTotal: Long get() = totalSize / 1048576
    }

    /** Итог синхронизации: что уже на месте, что докачано, что не вышло. */
    class Result(
        val present: MutableList<String> = ArrayList(),
        val downloaded: MutableList<String> = ArrayList(),
        val failed: MutableList<String> = ArrayList(),
    ) {
        val ok: Boolean get() = failed.isEmpty()
        fun summary(): String = buildString {
            if (present.isNotEmpty()) append("на месте: ${present.size}")
            if (downloaded.isNotEmpty()) append(if (isNotEmpty()) ", " else "").append("докачано: ${downloaded.size}")
            if (failed.isNotEmpty()) append(if (isNotEmpty()) ", " else "").append("ошибок: ${failed.size}")
        }
    }

    fun fetchManifest(): Manifest {
        val text = httpGet(BASE + "models.json")
        val root = JSONObject(text)
        val arr = root.getJSONArray("files")
        val files = ArrayList<FileSpec>(arr.length())
        var sum = 0L
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val spec = FileSpec(o.getString("name"), o.getLong("size"), o.getString("sha256").lowercase())
            files += spec
            sum += spec.size
        }
        val declared = root.optLong("total_bytes", sum)
        check(files.isNotEmpty()) { "в манифесте нет файлов" }
        check(declared == sum) { "манифест противоречив: total_bytes=$declared, сумма размеров=$sum" }
        return Manifest(sum, files)
    }

    /** Состояние файла в каталоге: сверяем размер и, если он совпал, sha256. */
    fun state(dir: File, spec: FileSpec): State {
        val f = File(dir, spec.name)
        if (!f.isFile) return State.MISSING
        if (f.length() != spec.size) return State.BAD
        return if (sha256(f) == spec.sha256) State.OK else State.BAD
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Приводит каталог к состоянию манифеста. Уже верные файлы не трогает, недокачанные
     * продолжает с места обрыва, битые перекачивает целиком.
     */
    fun sync(
        dir: File,
        onProgress: (Progress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        only: Set<String>? = null,
    ): Result {
        dir.mkdirs()
        val man = fetchManifest()
        val files = man.files.filter { only == null || it.name in only }
        val totalSize = files.sumOf { it.size }
        val res = Result()
        var base = 0L
        for ((i, spec) in files.withIndex()) {
            if (isCancelled()) { res.failed += "отменено пользователем"; break }
            when (state(dir, spec)) {
                State.OK -> {
                    res.present += spec.name
                    base += spec.size
                    onProgress(Progress(i, files.size, spec.name, spec.size, spec.size, base, totalSize))
                    continue
                }
                State.BAD -> {
                    Log.w(TAG, "файл ${spec.name} битый — перекачиваю")
                    File(dir, spec.name + ".part").delete()
                }
                State.MISSING -> {}
            }
            try {
                download(spec, dir, i, files.size, base, totalSize, onProgress, isCancelled)
                res.downloaded += spec.name
                base += spec.size
                Log.i(TAG, "скачан ${spec.name} (${spec.size} байт)")
            } catch (e: Exception) {
                val why = e.message ?: e.javaClass.simpleName
                res.failed += "${spec.name}: $why"
                Log.w(TAG, "не удалось получить ${spec.name}", e)
                if (e is InterruptedException) break
            }
        }
        return res
    }

    /** Один файл: докачка с места обрыва, проверка размера и sha256, атомарная замена. */
    fun download(
        spec: FileSpec,
        dir: File,
        index: Int = 0,
        count: Int = 1,
        base: Long = 0L,
        totalSize: Long = spec.size,
        onProgress: (Progress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ) {
        dir.mkdirs()
        val target = File(dir, spec.name)
        val part = File(dir, spec.name + ".part")
        var have = if (part.isFile) part.length() else 0L
        if (have > spec.size) { part.delete(); have = 0L }

        val conn = (URL(BASE + spec.name).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 30000
            instanceFollowRedirects = true
            if (have > 0L) setRequestProperty("Range", "bytes=$have-")
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK && code != 206) {
                throw IOException("HTTP $code на ${spec.name}")
            }
            // 200 вместо 206 — сервер не умеет Range, значит начинаем сначала
            if (code == HttpURLConnection.HTTP_OK) have = 0L
            conn.inputStream.use { ins ->
                RandomAccessFile(part, "rw").use { raf ->
                    raf.seek(have)
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        if (isCancelled()) throw InterruptedException("отменено")
                        val n = ins.read(buf)
                        if (n < 0) break
                        raf.write(buf, 0, n)
                        have += n
                        onProgress(Progress(index, count, spec.name, have, spec.size, base + have, totalSize))
                    }
                }
            }
            if (part.length() != spec.size) {
                throw IOException("получено ${part.length()} из ${spec.size} байт")
            }
            val h = sha256(part)
            if (h != spec.sha256) {
                part.delete()
                throw IOException("sha256 не совпал: ${h.take(16)}… вместо ${spec.sha256.take(16)}…")
            }
            if (target.exists() && !target.delete()) throw IOException("старый ${spec.name} не удаляется")
            if (!part.renameTo(target)) throw IOException("${spec.name}: переименование не удалось")
            onProgress(Progress(index, count, spec.name, spec.size, spec.size, base + spec.size, totalSize))
        } finally {
            conn.disconnect()
        }
    }

    /** Место, куда движок кладёт модели: внешний каталог приложения (удобно и для adb). */
    fun dir(context: android.content.Context): File = SileroModels.modelsDir(context)

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 20000
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code на $url")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
