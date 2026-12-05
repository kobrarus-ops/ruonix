package ru.kost.ruvoice

import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Паки голосов по сети: `packs.json` на сервере раздачи, скачивание zip с докачкой и
 * проверкой sha256, распаковка в `filesDir/packs/<id>`. Пак — это `pack.json` и модели
 * (`acoustic.onnx`, `vocoder.onnx` + `.data`), которые движок подхватывает сам через
 * [Packs.installed]. Основные модели качает [ModelStore], это отдельный канал.
 */
object PackStore {
    private const val TAG = "RuOnix"

    /** Каталог манифеста паков рядом с манифестом основных моделей. */
    const val BASE = ModelStore.BASE + "packs/"

    data class Spec(
        val id: String,
        val title: String,
        val voices: Int,
        val file: String,
        val size: Long,
        val sha256: String,
    )

    /** Куда распаковываются паки: тот же каталог, который читает [Packs.installed]. */
    fun dir(context: android.content.Context): File = File(context.filesDir, "packs")

    fun fetchManifest(): List<Spec> {
        val text = httpGet(BASE + "packs.json")
        val arr = JSONObject(text).getJSONArray("packs")
        val out = ArrayList<Spec>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out += Spec(
                id = o.getString("id"),
                title = o.optString("title", o.getString("id")),
                voices = o.optInt("voices", 0),
                file = o.getString("file"),
                size = o.getLong("size"),
                sha256 = o.getString("sha256").lowercase(),
            )
        }
        return out
    }

    /** Установлен ли пак: каталог с моделями на месте. */
    fun installed(context: android.content.Context, id: String): Boolean =
        Packs.installed(context.filesDir).any { it.id == id }

    /**
     * Скачивает пак и распаковывает его. Архив проверяется по размеру и sha256, распаковка
     * идёт во временный каталог рядом, затем старый каталог пака заменяется новым —
     * прерванная установка не оставляет полупустой пак.
     */
    fun install(
        context: android.content.Context,
        spec: Spec,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File {
        val root = dir(context).apply { mkdirs() }
        val part = File(root, spec.file + ".part")
        var have = if (part.isFile) part.length() else 0L
        if (have > spec.size) { part.delete(); have = 0L }

        // Прошлая попытка могла успеть скачать файл целиком: тогда качать нечего, только сверяем.
        if (have == spec.size && ModelStore.sha256(part) != spec.sha256) {
            part.delete()
            have = 0L
        }
        if (have < spec.size) {
            try {
                downloadPart(spec, part, have, onProgress, isCancelled)
            } catch (e: Http416) {
                // Сервер отверг докачку с этого места (файл короче, чем мы думали) — начинаем заново.
                Log.w(TAG, "докачка ${spec.file} отвергнута (HTTP 416), качаю с нуля")
                part.delete()
                downloadPart(spec, part, 0L, onProgress, isCancelled)
            }
        }
        if (part.length() != spec.size) throw IOException("получено ${part.length()} из ${spec.size} байт")
        val h = ModelStore.sha256(part)
        if (h != spec.sha256) {
            part.delete()
            throw IOException("sha256 не совпал: ${h.take(16)}… вместо ${spec.sha256.take(16)}…")
        }

        val staging = File(root, "${spec.id}.new")
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            unpack(part, staging)
            require(File(staging, "pack.json").isFile) { "в архиве нет pack.json" }
            val target = File(root, spec.id)
            if (target.exists() && !target.deleteRecursively()) throw IOException("старый пак ${spec.id} не удаляется")
            if (!staging.renameTo(target)) throw IOException("пак ${spec.id}: переименование не удалось")
            Log.i(TAG, "пак ${spec.id} установлен: ${target.list()?.joinToString()}")
            return target
        } finally {
            // Архив после распаковки не нужен: 90 МБ в памяти телефона ни к чему.
            part.delete()
            staging.deleteRecursively()
        }
    }

    /** HTTP 416: сервер не может отдать остаток с запрошенного места. */
    private class Http416(message: String) : IOException(message)

    private fun downloadPart(
        spec: Spec,
        part: File,
        from: Long,
        onProgress: (Long, Long) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        var have = from
        val conn = (URL(BASE + spec.file).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 30000
            instanceFollowRedirects = true
            if (have > 0L) setRequestProperty("Range", "bytes=$have-")
        }
        try {
            val code = conn.responseCode
            if (code == 416) throw Http416("HTTP 416 на ${spec.file}")
            if (code != HttpURLConnection.HTTP_OK && code != 206) {
                throw IOException("HTTP $code на ${spec.file}")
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
                        onProgress(have, spec.size)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Распаковка без выхода за пределы каталога (защита от путей вида `../`). */
    private fun unpack(zip: File, into: File) {
        val root = into.canonicalFile
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                val out = File(root, e.name).canonicalFile
                if (!out.path.startsWith(root.path + File.separator)) throw IOException("недопустимый путь в архиве: ${e.name}")
                if (e.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { os -> zis.copyTo(os, 1 shl 16) }
                }
                zis.closeEntry()
            }
        }
    }

    /** Удаление пака: каталог целиком. */
    fun remove(context: android.content.Context, id: String): Boolean =
        File(dir(context), id).deleteRecursively()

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
