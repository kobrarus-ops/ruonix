package ru.kost.ruvoice

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.sqrt

/** Пак cis_ru со своими ONNX-моделями: 29 голосов, 85 символов, без каналов интонации и нажима.
 * Проверяет загрузку моделей пака, синтез его голосами и возврат к встроенному набору. */
@RunWith(AndroidJUnit4::class)
class CisPackTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val packs get() = Packs.installed(ctx.filesDir)

    private fun rms(a: FloatArray): Double {
        var s = 0.0
        for (v in a) s += v.toDouble() * v
        return sqrt(s / a.size)
    }

    @Test fun packIsInstalled() {
        val list = packs
        val p = list.firstOrNull { it.id == "cis_ru" } ?: error("пак cis_ru не установлен: ${list.map { it.id }}")
        android.util.Log.i("RuOnixTest", "пак ${p.id}: голосов ${p.speakers.size}, onnx=${p.onnx}, " +
            "types=${p.types}, символов ${p.sym.symbols.length}, в таблице ${p.sym.symbolToId.size}, " +
            "допустимых ${p.sym.allowed.length}, размер ${p.size / 1048576} МБ")
        assertTrue("в паке нет ONNX-моделей", p.onnx)
        assertEquals("голосов в паке", 29, p.speakers.size)
        assertEquals("записей в symbol_to_id", 85, p.sym.symbolToId.size)
        assertEquals("допустимых символов", 82, p.sym.allowed.length)
        assertTrue("потерян восклицательный знак", '!' in p.sym.allowed)
        assertTrue("потерян апостроф", '\'' in p.sym.allowed)
        assertTrue("у пака cis не должно быть каналов интонации", !p.types)
    }

    @Test fun synthesizeFromPack() {
        val list = packs
        val p = list.first { it.id == "cis_ru" }
        val m = SileroModels(ctx)
        val t0 = System.currentTimeMillis()
        m.ensureLoaded(p)
        android.util.Log.i("RuOnixTest", "модели пака загружены за ${System.currentTimeMillis() - t0} мс, loadedPack=${m.loadedPack}")
        assertEquals("загружен не тот пак", "cis_ru", m.loadedPack)

        val text = "Привет, как дела? Это расширенный набор голосов."
        for (name in listOf("ru_aigul", "ru_alexandr", "ru_oksana")) {
            val spk = Speaker.resolve("cis_ru/$name", m.data, list) ?: error("нет голоса $name")
            val seq = spk.sym.sequence(text)
            val n = seq.size
            val t1 = System.currentTimeMillis()
            val r = m.synthesize(seq, spk.id, 48000, FloatArray(n) { 1f }, FloatArray(n) { 1f },
                LongArray(n), LongArray(n), emptyMap(), types = spk.types)
            val ms = System.currentTimeMillis() - t1
            android.util.Log.i("RuOnixTest", "$name id=${spk.id}: $ms мс, сэмплов ${r.audio.size} " +
                "(${r.audio.size * 1000L / 48000} мс), rms ${"%.4f".format(rms(r.audio))}, кадров ${r.durs.sum()}")
            assertTrue("$name: пустой звук", r.audio.size > 4800)
            assertTrue("$name: тишина", rms(r.audio) > 0.01)
            assertTrue("$name: длительности не заполнены из графа", r.durs.sum() > 0f)
        }

        // возврат к встроенному набору: движок обязан перезагрузить модели
        m.ensureLoaded(null)
        android.util.Log.i("RuOnixTest", "после сброса loadedPack=${m.loadedPack}")
        assertEquals("встроенные модели не вернулись", null, m.loadedPack)
        m.release()
    }
}
