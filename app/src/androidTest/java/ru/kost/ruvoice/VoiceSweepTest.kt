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

/** Один и тот же текст всеми штатными голосами v5_6 — файлы для прослушивания и сравнения тембров. */
@RunWith(AndroidJUnit4::class)
class VoiceSweepTest {
    private val text = "Поздним вечером старый смотритель запер тяжёлые ворота. На двери висел замок, " +
        "а на холме стоял замок! В 1917 году было 3 события. Ты придёшь завтра, правда? " +
        "Пойдём в кино или останемся дома?"

    @Test fun sameTextAllVoices() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.ruonix")
        assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
        assertEquals(TextToSpeech.SUCCESS, status)
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, tts.setLanguage(Locale("ru", "RU")))

        val ruVoices = tts.voices.filter { it.locale.language == "ru" }.sortedBy { it.name }
        Log.i("RuOnixTest", "голосов ru: ${ruVoices.size} -> ${ruVoices.joinToString { it.name }}")
        assertTrue("движок не отдал ни одного русского голоса", ruVoices.isNotEmpty())

        var errors = 0
        for (v in ruVoices) {
            val done = CountDownLatch(1)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { done.countDown() }
                @Deprecated("") override fun onError(id: String?) { errors++; done.countDown() }
                override fun onError(id: String?, code: Int) { errors++; done.countDown() }
            })
            tts.voice = v
            val safe = v.name.replace(Regex("[^A-Za-z0-9_.-]"), "_")
            val f = File(ctx.cacheDir, "voice_$safe.wav")
            val t0 = System.currentTimeMillis()
            assertEquals("synthesizeToFile отклонён для ${v.name}",
                TextToSpeech.SUCCESS, tts.synthesizeToFile(text, Bundle(), f, "v_$safe"))
            assertTrue("таймаут синтеза для ${v.name}", done.await(180, TimeUnit.SECONDS))
            Log.i("RuOnixTest", "голос ${v.name}: ${System.currentTimeMillis() - t0} мс, ${f.length()} байт, ${f.path}")
            assertTrue("файл мал для ${v.name}", f.length() > 48000)
        }
        tts.shutdown()
        assertEquals(0, errors)
    }
}
