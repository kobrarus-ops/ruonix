package ru.kost.ruvoice

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Обновления: version.json с сервера, скачивание APK с проверкой sha256 и готовый интент установщика. */
@RunWith(AndroidJUnit4::class)
class UpdateTest {
    @Test fun checkAndDownload() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val st = Updater.check(ctx)
        Log.i("RuOnixTest", "установлено ${st.installedName} (${st.installedCode}), ошибка: ${st.error}")
        assertTrue("сервер не ответил: ${st.error}", st.error == null)
        val r = assertNotNull("нет данных о версии на сервере", st.remote).let { st.remote!! }
        Log.i("RuOnixTest", "на сервере ${r.versionName} (${r.versionCode}), ${r.size} байт, apk ${r.apkUrl}")
        assertTrue("в манифесте нет размера", r.size > 0)
        assertTrue("в манифесте нет sha256", r.sha256.length == 64)

        // Ставим в кэш «заготовку» прошлой версии того же размера: у 0.2.1 и 0.2.2 размер совпадал
        // байт в байт, и раньше такой файл мог сойти за свежий. Теперь решает sha256.
        val stale = java.io.File(Updater.dir(ctx), "update.apk")
        java.io.FileOutputStream(stale).use { out ->
            val chunk = ByteArray(1 shl 20)
            var left = r.size
            while (left > 0) {
                val n = minOf(left, chunk.size.toLong()).toInt()
                out.write(chunk, 0, n)
                left -= n
            }
        }
        Log.i("RuOnixTest", "положил заготовку прошлой версии: ${stale.length()} байт, sha256 ${ModelStore.sha256(stale)}")
        assertTrue("заготовка совпала с серверной — тест бессмыслен", ModelStore.sha256(stale) != r.sha256)

        val apk = Updater.download(ctx, r, onProgress = { done, total ->
            if (done == total || done % (8L shl 20) < (1L shl 16)) Log.i("RuOnixTest", "  скачано $done из $total")
        }, isCancelled = { false })
        Log.i("RuOnixTest", "файл ${apk.name}: ${apk.length()} байт, sha256 ${ModelStore.sha256(apk)}")
        assertEquals("размер не совпал", r.size, apk.length())
        assertEquals("sha256 не совпал", r.sha256, ModelStore.sha256(apk))

        val intent = Updater.installIntent(ctx, apk)
        val resolved = ctx.packageManager.resolveActivity(intent, 0)
        Log.i("RuOnixTest", "установщик: ${resolved?.activityInfo?.packageName ?: "не найден"}")
        assertNotNull("система не нашла установщик APK", resolved)
        // Пакет "android" — это ResolverActivity, то есть диалог «Открыть с помощью»: в нём APK
        // может уехать в стороннее приложение (на Note 8 был вариант Narra), и ставится не наш файл.
        val installerPkg = resolved!!.activityInfo.packageName
        Log.i("RuOnixTest", "пакет установщика: $installerPkg")
        assertTrue("вместо установщика открывается диалог выбора: $installerPkg",
            installerPkg.contains("packageinstaller", ignoreCase = true))
        Log.i("RuOnixTest", "разрешена установка из этого источника: ${Updater.canInstall(ctx)}")
    }
}
