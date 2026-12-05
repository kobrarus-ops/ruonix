package ru.kost.ruvoice

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Скрытые голоса: снятая галочка убирает голос из списка, который видят читалки,
 * но сам голос остаётся рабочим — им можно читать (текущий голос, профили, прямая речь).
 */
@RunWith(AndroidJUnit4::class)
class VoiceHideTest {
    private val hidden = "baya"

    private fun bind(ctx: android.content.Context): Pair<TextToSpeech, List<String>> {
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.ruonix")
        assertTrue("движок не подключился", ready.await(60, TimeUnit.SECONDS))
        assertEquals(TextToSpeech.SUCCESS, status)
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, tts.setLanguage(Locale("ru", "RU")))
        return tts to tts.voices.map { it.name }.sorted()
    }

    private fun speak(ctx: android.content.Context, tts: TextToSpeech, name: String): Long {
        val v = tts.voices.firstOrNull { it.name == name }
        if (v != null) assertEquals(TextToSpeech.SUCCESS, tts.setVoice(v))
        val done = CountDownLatch(1)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { done.countDown() }
            @Deprecated("") override fun onError(id: String?) { done.countDown() }
            override fun onError(id: String?, code: Int) { done.countDown() }
        })
        val f = File(ctx.cacheDir, "hide_$name.wav")
        assertEquals(TextToSpeech.SUCCESS, tts.synthesizeToFile("Проверка скрытого голоса.", Bundle(), f, "h_$name"))
        assertTrue("синтез не завершился", done.await(120, TimeUnit.SECONDS))
        Thread.sleep(300)
        return f.length()
    }

    @Test fun hiddenVoiceDisappearsFromListButStillReads() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = Prefs(ctx)
        // Prefs пишет через apply(), а процесс теста умирает сразу после прогона — прошлое скрытие
        // могло остаться. Ставим и снимаем состояние через commit(), чтобы прогон был повторяемым.
        val sp = ctx.getSharedPreferences("ruvoice", android.content.Context.MODE_PRIVATE)
        val keep = sp.getStringSet("hidden_voices", emptySet())!!.toSet()
        // След прошлого прогона (процесс умирает между apply и записью) не должен ломать сценарий:
        // базой считаем состояние без тестового голоса, его и восстанавливаем.
        val baseline = keep - setOf(hidden)
        if (baseline != keep) Log.i("RuOnixTest", "в prefs остался след прошлого прогона: $keep — беру за базу $baseline")
        val keepVoice = prefs.voice
        sp.edit().putStringSet("hidden_voices", baseline).commit()
        val builtin = Speaker.ttsName(hidden, Packs.installed(ctx.filesDir))
        var tts: TextToSpeech? = null
        try {
            // 1) базовый список: голос на месте
            val (t0, before) = bind(ctx)
            tts = t0
            Log.i("RuOnixTest", "до скрытия: ${before.joinToString()}")
            // имя голоса движка — "baya-ru"; у паков есть свои "baya-ru-voices", поэтому сравнение точное
            assertTrue("нет голоса $builtin в списке", builtin in before)
            tts.shutdown(); tts = null

            // 2) скрываем и подключаемся заново — голоса в списке нет
            sp.edit().putStringSet("hidden_voices", setOf(hidden)).commit()
            val (t1, after) = bind(ctx)
            tts = t1
            Log.i("RuOnixTest", "после скрытия: ${after.joinToString()}")
            assertFalse("скрытый голос всё ещё в списке", builtin in after)
            assertTrue("голоса пака с тем же именем пропали зря", "$builtin-voices" in after)
            assertEquals("пропало не ровно один голос", before.size - 1, after.size)

            // 3) скрытый голос продолжает читать: ставим его основным и синтезируем
            prefs.voice = hidden
            val len = speak(ctx, tts, builtin)
            Log.i("RuOnixTest", "скрытый $hidden прочитал $len байт")
            assertTrue("скрытый голос не читает", len > 48000)
        } finally {
            tts?.shutdown()
            if (baseline.isEmpty()) sp.edit().remove("hidden_voices").commit()
            else sp.edit().putStringSet("hidden_voices", baseline).commit()
            prefs.voice = keepVoice
        }

        // 4) вернули галочку — голос снова виден
        val (t2, back) = bind(ctx)
        try {
            Log.i("RuOnixTest", "после возврата: ${back.joinToString()}")
            assertTrue("голос не вернулся в список", builtin in back)
        } finally {
            t2.shutdown()
        }
    }
}
