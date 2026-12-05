package ru.kost.ruvoice

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Установка пака голосов по сети: манифест, скачивание архива, проверка sha256,
 * распаковка в filesDir/packs и появление голосов у движка. Пак перед проверкой удаляется. */
@RunWith(AndroidJUnit4::class)
class PackStoreTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun installPackFromServer() {
        val list = PackStore.fetchManifest()
        android.util.Log.i("RuOnixTest", "наборов на сервере: ${list.size} — " +
            list.joinToString { "${it.id} (${it.voices} голосов, ${it.size / 1048576} МБ)" })
        assertTrue("манифест паков пуст", list.isNotEmpty())
        val spec = list.first { it.id == "cis_ru" }
        assertEquals("голосов в манифесте", 29, spec.voices)

        // начинаем с чистого листа: пак мог быть залит через adb
        assertTrue("не удалось удалить старый пак", PackStore.remove(ctx, spec.id))
        assertTrue("пак остался на месте", !PackStore.installed(ctx, spec.id))

        var lastMb = -1L
        val t0 = System.currentTimeMillis()
        val dir = PackStore.install(
            ctx, spec,
            onProgress = { done, total ->
                val mb = done / (8L * 1048576)
                if (mb != lastMb) {
                    lastMb = mb
                    android.util.Log.i("RuOnixTest", "скачано ${done / 1048576} из ${total / 1048576} МБ")
                }
            },
        )
        val ms = System.currentTimeMillis() - t0
        android.util.Log.i("RuOnixTest", "пак установлен за $ms мс в ${dir.absolutePath}: " +
            dir.list()?.sorted()?.joinToString { "$it ${java.io.File(dir, it).length()}" })

        assertTrue("каталог пака пуст", dir.isDirectory)
        assertTrue("нет pack.json", java.io.File(dir, "pack.json").isFile)
        assertTrue("нет acoustic.onnx", java.io.File(dir, "acoustic.onnx").isFile)
        assertTrue("нет vocoder.onnx", java.io.File(dir, "vocoder.onnx").isFile)
        assertTrue("нет данных вокодера", java.io.File(dir, "vocoder.onnx.data").isFile)

        val packs = Packs.installed(ctx.filesDir)
        val p = packs.firstOrNull { it.id == spec.id } ?: error("движок не видит пак: ${packs.map { it.id }}")
        android.util.Log.i("RuOnixTest", "движок видит пак ${p.id}: голосов ${p.speakers.size}, onnx=${p.onnx}")
        assertEquals("голосов у пака", 29, p.speakers.size)
        assertTrue("пак без ONNX-моделей", p.onnx)

        // после установки не должно остаться ни архива, ни .part: иначе следующая установка
        // просит у сервера Range за концом файла и получает HTTP 416
        val leftovers = PackStore.dir(ctx).list()?.filter { it.endsWith(".part") || it.endsWith(".zip") } ?: emptyList()
        android.util.Log.i("RuOnixTest", "в каталоге паков после установки: " +
            PackStore.dir(ctx).list()?.sorted()?.joinToString())
        assertTrue("остался архив или .part: $leftovers", leftovers.isEmpty())

        // и повторная установка после удаления — тот самый круг, который в интерфейсе дал 416
        assertTrue("не удалось удалить пак", PackStore.remove(ctx, spec.id))
        val again = PackStore.install(ctx, spec)
        android.util.Log.i("RuOnixTest", "повторная установка после удаления: ${again.absolutePath}, " +
            "файлов ${again.list()?.size}")
        assertTrue("повторная установка не удалась", PackStore.installed(ctx, spec.id))

        // и синтез голосом из скачанного пака
        val m = SileroModels(ctx)
        m.ensureLoaded(p)
        val spk = Speaker.resolve("cis_ru/ru_aigul", m.data, packs) ?: error("нет голоса ru_aigul")
        val seq = spk.sym.sequence("Проверка установленного набора.")
        val n = seq.size
        val r = m.synthesize(seq, spk.id, 48000, FloatArray(n) { 1f }, FloatArray(n) { 1f },
            LongArray(n), LongArray(n), emptyMap(), types = spk.types)
        android.util.Log.i("RuOnixTest", "синтез из скачанного пака: сэмплов ${r.audio.size}, кадров ${r.durs.sum()}")
        assertTrue("пустой звук из скачанного пака", r.audio.size > 4800)
        m.release()
    }
}
