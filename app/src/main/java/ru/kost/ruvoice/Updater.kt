package ru.kost.ruvoice

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Обновления без магазина: `version.json` на своём сервере раздачи, скачивание APK с докачкой
 * и проверкой sha256, запуск системного установщика через FileProvider. Play Маркет не участвует,
 * поэтому установку из этого источника пользователь разрешает сам (Android 8+).
 */
object Updater {
    // Адрес раздачи — в [UpdateSource]: публичная сборка идёт в GitHub Releases,
    // личная — на свой сервер (адрес из gradle.properties, в git не лежит).

    /** Что написано в version.json на сервере. */
    data class Remote(
        val versionName: String,
        val versionCode: Long,
        val apkUrl: String,
        val size: Long,
        val sha256: String,
        val changelog: String,
    )

    /** Итог проверки: установлено / на сервере / чем кончилось. */
    data class State(
        val installedName: String,
        val installedCode: Long,
        val remote: Remote?,
        val error: String?,
    ) {
        val hasUpdate get() = remote != null && remote.versionCode > installedCode
    }

    @Suppress("DEPRECATION")
    fun installed(ctx: Context): Pair<String, Long> {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        return (info.versionName ?: "?") to code
    }

    /** Проверка обновления: сеть в вызывающем потоке, исключения не летят — они в [State.error]. */
    fun check(ctx: Context): State {
        val (name, code) = installed(ctx)
        if (!UpdateSource.enabled) return State(name, code, null, "обновления выключены в этой сборке")
        return try {
            val o = JSONObject(httpGet(UpdateSource.versionUrl()))
            val apk = o.getString("apk")
            State(
                name, code,
                Remote(
                    versionName = o.optString("versionName", "?"),
                    versionCode = o.optLong("versionCode", 0L),
                    apkUrl = if (apk.startsWith("http")) apk else UpdateSource.base + apk,
                    size = o.optLong("size", 0L),
                    sha256 = o.optString("sha256", "").lowercase(),
                    changelog = o.optString("changelog", ""),
                ),
                null,
            )
        } catch (e: Exception) {
            State(name, code, null, e.message ?: e.javaClass.simpleName)
        }
    }

    fun dir(ctx: Context): File = File(ctx.cacheDir, "updates").apply { mkdirs() }

    /**
     * Качает APK обновления в `cacheDir/updates`, докачивая с места обрыва, сверяет размер и
     * sha256 и только после этого переименовывает `.part` в `update.apk`.
     */
    fun download(ctx: Context, remote: Remote, onProgress: (Long, Long) -> Unit, isCancelled: () -> Boolean): File {
        val part = File(dir(ctx), "update.apk.part")
        val apk = File(dir(ctx), "update.apk")
        // Уже скачали этот же файл (например, до того как пользователь выдал разрешение на установку) —
        // не тянем 68 МБ второй раз, а сразу отдаём готовый.
        if (apk.exists() && remote.sha256.isNotEmpty() && ModelStore.sha256(apk) == remote.sha256 &&
            (remote.versionCode <= 0 || apkVersionCode(ctx, apk) == remote.versionCode)
        ) return apk
        var have = if (part.exists()) part.length() else 0L
        if (remote.size > 0 && have > remote.size) { part.delete(); have = 0L }
        // Хвост прошлой версии: размеры у сборок могут совпасть байт в байт (0.2.1 и 0.2.2 —
        // ровно 68 763 606), поэтому «файл уже нужного размера» ничего не значит — сверяем sha256.
        if (have > 0L && remote.sha256.isNotEmpty() && ModelStore.sha256(part) != remote.sha256) {
            part.delete(); have = 0L
        }
        if (remote.size <= 0 || have < remote.size) {
            fetch(remote.apkUrl, part, have, remote.size, onProgress, isCancelled)
        }
        val got = part.length()
        if (remote.size > 0 && got != remote.size) throw IOException("скачалось $got из ${remote.size} байт")
        val hash = ModelStore.sha256(part)
        if (remote.sha256.isNotEmpty() && hash != remote.sha256) {
            part.delete()
            throw IOException("sha256 не совпал: $hash")
        }
        // Последний рубеж: в файле должен быть APK именно той версии, что на сервере.
        val code = apkVersionCode(ctx, part)
        if (code != null && remote.versionCode > 0 && code != remote.versionCode) {
            part.delete()
            throw IOException("в файле версия $code, а на сервере ${remote.versionCode}")
        }
        if (apk.exists() && !apk.delete()) throw IOException("не удалось заменить ${apk.name}")
        if (!part.renameTo(apk)) throw IOException("не удалось переименовать ${part.name}")
        return apk
    }

    /** versionCode внутри скачанного APK (null — файл не читается как пакет). */
    private fun apkVersionCode(ctx: Context, file: File): Long? {
        val info = ctx.packageManager.getPackageArchiveInfo(file.absolutePath, 0) ?: return null
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    /** Можно ли ставить APK из этого источника (Android 8+ спрашивает разрешение). */
    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    /** Экран разрешения «Установка неизвестных приложений» для нашего пакета. */
    fun installPermissionIntent(ctx: Context): Intent =
        Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:${ctx.packageName}"))

    fun installIntent(ctx: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", apk)
        val base = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        // Только системный установщик. Без явного пакета Android показывает «Открыть с помощью»,
        // и APK может уйти в стороннее приложение (на Note 8 в списке был, например, Narra) —
        // тогда ставится не наш свежий файл, а то, что лежит у него. Проверено 30.11.2026.
        val installer = ctx.packageManager.queryIntentActivities(base, 0)
            .map { it.activityInfo.packageName }
            .firstOrNull { it.contains("packageinstaller", ignoreCase = true) }
        return if (installer != null) base.setPackage(installer) else base
    }

    private fun fetch(
        url: String,
        part: File,
        from: Long,
        total: Long,
        onProgress: (Long, Long) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        var have = from
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 30000
            instanceFollowRedirects = true
            if (have > 0L) setRequestProperty("Range", "bytes=$have-")
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK && code != 206) throw IOException("HTTP $code на $url")
            // 200 вместо 206 — сервер не умеет Range, начинаем сначала
            if (code == HttpURLConnection.HTTP_OK) have = 0L
            conn.inputStream.use { ins ->
                RandomAccessFile(part, "rw").use { raf ->
                    raf.seek(have)
                    raf.setLength(have) // старт с нуля — отрезаем хвост прошлой версии
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        if (isCancelled()) throw InterruptedException("отменено")
                        val n = ins.read(buf)
                        if (n < 0) break
                        raf.write(buf, 0, n)
                        have += n
                        onProgress(have, if (total > 0) total else have)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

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
