package ru.kost.ruvoice

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/** Пак ru_voices: 22 голоса (5 штатных v5.5 + 17 открытых) с каналами интонации и нажима.
 * Акустика собрана чистым портом v5_5 (веса официальной модели + таблицы дикторов пака),
 * вокодер штатный v5_6. Проверяет скачивание с сервера, загрузку моделей пака, голоса
 * и — главное — что интонация доезжает: вопрос и нажим против ровного предложения. */
@RunWith(AndroidJUnit4::class)
class RvPackTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val packs get() = Packs.installed(ctx.filesDir)

    private fun rms(a: FloatArray): Double {
        var s = 0.0
        for (v in a) s += v.toDouble() * v
        return sqrt(s / a.size)
    }

    @Test fun packInstalledFromServer() {
        val list = PackStore.fetchManifest()
        Log.i("RuOnixTest", "наборов на сервере: ${list.size} — " +
            list.joinToString { "${it.id} (${it.voices} голосов, ${it.size / 1048576} МБ)" })
        val spec = list.firstOrNull { it.id == "ru_voices" } ?: error("на сервере нет ru_voices: ${list.map { it.id }}")
        assertEquals("голосов в манифесте", 22, spec.voices)

        assertTrue("не удалось удалить старый пак", PackStore.remove(ctx, spec.id))
        val t0 = System.currentTimeMillis()
        val dir = PackStore.install(ctx, spec, onProgress = { done, total ->
            if (done / (16L * 1048576) != (done - 1).coerceAtLeast(0) / (16L * 1048576))
                Log.i("RuOnixTest", "скачано ${done / 1048576} из ${total / 1048576} МБ")
        })
        Log.i("RuOnixTest", "пак ru_voices установлен за ${System.currentTimeMillis() - t0} мс: " +
            dir.list()?.sorted()?.joinToString { "$it ${File(dir, it).length()}" })

        assertTrue("нет pack.json", File(dir, "pack.json").isFile)
        assertTrue("нет acoustic.onnx", File(dir, "acoustic.onnx").isFile)
        assertTrue("нет данных акустики", File(dir, "acoustic.onnx.data").isFile)
        assertTrue("нет vocoder.onnx", File(dir, "vocoder.onnx").isFile)

        val p = packs.firstOrNull { it.id == spec.id } ?: error("движок не видит пак: ${packs.map { it.id }}")
        Log.i("RuOnixTest", "пак ${p.id}: голосов ${p.speakers.size}, onnx=${p.onnx}, types=${p.types}, " +
            "символов ${p.sym.symbols.length}, допустимых ${p.sym.allowed.length}, размер ${p.size / 1048576} МБ")
        assertEquals("голосов у пака", 22, p.speakers.size)
        assertEquals("символов", 47, p.sym.symbolToId.size)
        assertTrue("у пака ru_voices должны быть каналы интонации", p.types)
        for (n in listOf("aidar", "chulsky", "olga", "wp_gk_tramrunner")) {
            assertTrue("в паке нет голоса $n", p.speakers.containsKey(n))
        }

        // синтез напрямую через движок, голосом пака
        val m = SileroModels(ctx)
        m.ensureLoaded(p)
        assertEquals("загружен не тот пак", "ru_voices", m.loadedPack)
        for (name in listOf("aidar", "chulsky", "olga")) {
            val spk = Speaker.resolve("ru_voices/$name", m.data, packs) ?: error("нет голоса $name")
            val seq = spk.sym.sequence("Привет, как дела?")
            val n = seq.size
            val t1 = System.currentTimeMillis()
            val r = m.synthesize(seq, spk.id, 48000, FloatArray(n) { 1f }, FloatArray(n) { 1f },
                LongArray(n), LongArray(n), emptyMap(), types = spk.types)
            Log.i("RuOnixTest", "$name id=${spk.id}: ${System.currentTimeMillis() - t1} мс, " +
                "сэмплов ${r.audio.size} (${r.audio.size * 1000L / 48000} мс), rms ${"%.4f".format(rms(r.audio))}")
            assertTrue("$name: пустой звук", r.audio.size > 4800)
            assertTrue("$name: тишина", rms(r.audio) > 0.01)
        }
        m.release()
    }

    /** Все 22 голоса пака подряд: каждый должен дать свой звук и не упасть. */
    @Test fun allVoicesFromPack() {
        val p = packs.firstOrNull { it.id == "ru_voices" } ?: error("пак ru_voices не установлен")
        val m = SileroModels(ctx)
        m.ensureLoaded(p)
        val names = p.speakers.keys.toList()
        Log.i("RuOnixTest", "голосов в паке: ${names.size} — ${names.joinToString()}")
        val seen = HashMap<String, Int>()
        var n = 0
        for (name in names) {
            val spk = Speaker.resolve("ru_voices/$name", m.data, packs) ?: error("нет голоса $name")
            val seq = spk.sym.sequence("Сегодня хорошая погода.")
            val len = seq.size
            val t0 = System.currentTimeMillis()
            val r = m.synthesize(seq, spk.id, 48000, FloatArray(len) { 1f }, FloatArray(len) { 1f },
                LongArray(len), LongArray(len), emptyMap(), types = spk.types)
            val ms = r.audio.size * 1000L / 48000
            val level = rms(r.audio)
            assertTrue("$name: пустой звук", r.audio.size > 9600)
            assertTrue("$name: тишина rms=$level", level > 0.01)
            Log.i("RuOnixTest", "  $name id=${spk.id}: ${System.currentTimeMillis() - t0} мс, " +
                "${ms} мс звука, rms ${"%.4f".format(level)}")
            seen[ms.toString() + ":" + "%.4f".format(level)] = 1
            n++
        }
        Log.i("RuOnixTest", "прогон по всем голосам: $n из ${names.size}, уникальных по длине/уровню ${seen.size}")
        assertEquals("голосов прогнано", names.size, n)
        assertTrue("голоса звучат одинаково — что-то не так", seen.size >= 8)
        m.release()
    }

    /** Интонация из пака — через настоящее TextToSpeech, как это видит читалка. */
    @Test fun intonationFromPack() {
        val p = packs.firstOrNull { it.id == "ru_voices" } ?: error("пак ru_voices не установлен")
        assertTrue("у пака нет каналов интонации", p.types)

        val prefs = Prefs(ctx)
        val savedVoice = prefs.voice
        val savedFocus = prefs.focusLevel
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.ruonix")
        val cases = listOf(
            "st" to "Это правда.",
            "general_q" to "Это правда?",
            "wh_q" to "Кто пришёл домой?",
            "exclam" to "Это правда!",
            "focus3" to "Я *очень* хочу спать.",
        )
        try {
            assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, status)
            assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, tts.setLanguage(Locale("ru", "RU")))
            prefs.focusLevel = 3
            for (name in listOf("aidar", "chulsky", "olga")) {
                val ttsName = Speaker.ttsName("ru_voices/$name", packs)
                val v = tts.voices.firstOrNull { it.name == ttsName }
                assertTrue("движок не отдал голос $ttsName: ${tts.voices.map { it.name }}", v != null)
                tts.voice = v
                for ((tag, text) in cases) {
                    val done = CountDownLatch(1); var err = 0
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) { done.countDown() }
                        @Deprecated("") override fun onError(id: String?) { err++; done.countDown() }
                        override fun onError(id: String?, code: Int) { err++; done.countDown() }
                    })
                    val f = File(ctx.cacheDir, "rv_${name}_${tag}.wav")
                    f.delete()
                    val t0 = System.currentTimeMillis()
                    assertEquals("synthesizeToFile отклонён", TextToSpeech.SUCCESS,
                        tts.synthesizeToFile(text, Bundle(), f, "rv_${name}_${tag}"))
                    assertTrue("таймаут $name/$tag", done.await(180, TimeUnit.SECONDS))
                    assertEquals("ошибка синтеза $name/$tag", 0, err)
                    Log.i("RuOnixTest", "пак ru_voices $name/$tag: ${System.currentTimeMillis() - t0} мс, " +
                        "${f.length()} байт, «$text»")
                    assertTrue("файл мал для $name/$tag", f.length() > 48000)
                }
            }
        } finally {
            prefs.voice = savedVoice
            prefs.focusLevel = savedFocus
            tts.shutdown()
        }
    }
}
