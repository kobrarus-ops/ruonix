package ru.kost.ruvoice

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.sqrt

/** Дымовой тест ONNX-рантайма RuOnix: загрузка моделей, синтез всех пяти голосов, акцентор. */
@RunWith(AndroidJUnit4::class)
class RuonixSmokeTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun rms(a: FloatArray): Double {
        var s = 0.0
        for (v in a) s += v.toDouble() * v
        return sqrt(s / a.size)
    }

    @Test fun synthesizeAllVoices() {
        val m = SileroModels(ctx)
        val t0 = System.currentTimeMillis()
        m.ensureLoaded()
        val loadMs = System.currentTimeMillis() - t0
        android.util.Log.i("RuOnixTest", "загрузка моделей: $loadMs мс, голоса: ${SileroModels.speakers(ctx)}")

        val text = "Привет, мир. Как дела?"
        for (name in SileroModels.VOICES) {
            val spk = Speaker.resolve(name, m.data, emptyList()) ?: error("нет голоса $name")
            val seq = m.data.sequence(text)
            val n = seq.size
            val t1 = System.currentTimeMillis()
            val r = m.synthesize(seq, spk.id, 48000, FloatArray(n) { 1f }, FloatArray(n) { 1f },
                LongArray(n), LongArray(n), emptyMap())
            val ms = System.currentTimeMillis() - t1
            android.util.Log.i("RuOnixTest",
                "$name id=${spk.id}: ${ms} мс, сэмплов ${r.audio.size} (${r.audio.size * 1000L / 48000} мс), " +
                    "rms ${"%.4f".format(rms(r.audio))}, кадров ${r.durs.sum()}")
            assertTrue("$name: пустой звук", r.audio.size > 4800)
            assertTrue("$name: тишина", rms(r.audio) > 0.01)
        }

        // темп и высота: те же символы, но медленнее и выше — звук должен быть длиннее
        val seq = m.data.sequence(text)
        val n = seq.size
        val slow = m.synthesize(seq, 4, 48000, FloatArray(n) { 0.7f }, FloatArray(n) { 1f }, LongArray(n), LongArray(n), emptyMap())
        val fast = m.synthesize(seq, 4, 48000, FloatArray(n) { 1.4f }, FloatArray(n) { 1f }, LongArray(n), LongArray(n), emptyMap())
        android.util.Log.i("RuOnixTest", "темп 0.7: ${slow.audio.size} сэмплов, темп 1.4: ${fast.audio.size}")
        assertTrue("темп не влияет на длину", slow.audio.size > fast.audio.size)
        m.release()
    }

    @Test fun accentorWorks() {
        val m = SileroModels(ctx)
        m.ensureStress()
        val words = listOf("замок", "молоко", "звон+ит", "хорошо")
        val t = System.currentTimeMillis()
        val (stress, yo) = m.accentor(words)
        android.util.Log.i("RuOnixTest", "акцентор: ${words.size} слов за ${System.currentTimeMillis() - t} мс, " +
            "строк ${stress.size}x${stress.firstOrNull()?.size}, ё ${yo.size}x${yo.firstOrNull()?.size}")
        for ((i, w) in words.withIndex()) {
            val row = stress.getOrNull(i) ?: continue
            val best = row.indices.maxByOrNull { row[it] } ?: -1
            android.util.Log.i("RuOnixTest", "  $w -> ударение $best, p=${"%.3f".format(row.getOrElse(best) { 0f })}")
        }
        assertTrue("акцентор пуст", stress.isNotEmpty() && stress[0].isNotEmpty())
    }
}
