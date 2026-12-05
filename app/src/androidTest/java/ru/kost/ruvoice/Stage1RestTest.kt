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

/**
 * Остаток пункта 8 этапа 1: темп, высота, отмена и синтез при погашенном экране.
 * Темп и высота проверяются замерами на ПК по длине и основному тону файлов;
 * здесь важно, что движок принял настройку и выдал файл без ошибок.
 */
@RunWith(AndroidJUnit4::class)
class Stage1RestTest {
    private val short = "Поздним вечером старый смотритель запер тяжёлые ворота и зажёг лампу."
    private val long = (1..10).joinToString(" ") {
        "На холме стоял замок, а на двери висел замок, и никто не знал, кто запер его прошлой ночью."
    }

    private fun engine(): TextToSpeech {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.ruonix")
        assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
        assertEquals(TextToSpeech.SUCCESS, status)
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, tts.setLanguage(Locale("ru", "RU")))
        tts.voice = tts.voices.first { it.name == "xenia-ru" }
        return tts
    }

    private fun speakToFile(tts: TextToSpeech, text: String, name: String): Pair<Long, Long> {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val done = CountDownLatch(1); var err = false
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { done.countDown() }
            @Deprecated("") override fun onError(id: String?) { err = true; done.countDown() }
            override fun onError(id: String?, code: Int) { err = true; done.countDown() }
        })
        val f = File(ctx.cacheDir, "$name.wav")
        f.delete()
        val t0 = System.currentTimeMillis()
        assertEquals("synthesizeToFile отклонён для $name",
            TextToSpeech.SUCCESS, tts.synthesizeToFile(text, Bundle(), f, name))
        assertTrue("таймаут синтеза для $name", done.await(300, TimeUnit.SECONDS))
        val ms = System.currentTimeMillis() - t0
        assertTrue("ошибка синтеза для $name", !err)
        Log.i("RuOnixTest", "$name: $ms мс, ${f.length()} байт")
        return ms to f.length()
    }

    @Test fun rateAndPitch() {
        val tts = engine()
        try {
            for ((tag, rate) in listOf("rate07" to 0.7f, "rate10" to 1.0f, "rate15" to 1.5f)) {
                tts.setSpeechRate(rate)
                tts.setPitch(1.0f)
                speakToFile(tts, short, tag)
            }
            for ((tag, pitch) in listOf("pitch07" to 0.7f, "pitch10" to 1.0f, "pitch15" to 1.5f)) {
                tts.setSpeechRate(1.0f)
                tts.setPitch(pitch)
                speakToFile(tts, short, tag)
            }
        } finally {
            tts.setSpeechRate(1.0f); tts.setPitch(1.0f); tts.shutdown()
        }
    }

    @Test fun cancelStopsSynthesis() {
        val tts = engine()
        try {
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            val stopped = CountDownLatch(1)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { Log.i("RuOnixTest", "отмена: onDone вместо onStop") }
                @Deprecated("") override fun onError(id: String?) {}
                override fun onError(id: String?, code: Int) { Log.i("RuOnixTest", "отмена: onError $code") }
                override fun onStop(id: String?, interrupted: Boolean) {
                    Log.i("RuOnixTest", "отмена: onStop interrupted=$interrupted")
                    stopped.countDown()
                }
            })
            val f = File(ctx.cacheDir, "cancel.wav")
            f.delete()
            val t0 = System.currentTimeMillis()
            assertEquals(TextToSpeech.SUCCESS, tts.synthesizeToFile(long, Bundle(), f, "cancel"))
            Thread.sleep(400)
            val stopAt = System.currentTimeMillis() - t0
            val r = tts.stop()
            Log.i("RuOnixTest", "отмена: stop() через $stopAt мс вернул $r")
            val got = stopped.await(20, TimeUnit.SECONDS)
            Log.i("RuOnixTest", "отмена: колбэк за ${System.currentTimeMillis() - t0} мс, файл ${f.length()} байт")
            assertTrue("движок не сообщил об остановке", got)
            // полный синтез того же текста — для сравнения размера
            tts.setSpeechRate(2.0f)
            val full = speakToFile(tts, long, "cancel_full")
            assertTrue("после отмены файл не короче полного: ${f.length()} против ${full.second}",
                f.length() < full.second)
        } finally {
            tts.setSpeechRate(1.0f); tts.shutdown()
        }
    }

    /** Запускается при погашенном экране: проверяем, что синтез не засыпает вместе с телефоном. */
    @Test fun longTextWithScreenOff() {
        val tts = engine()
        try {
            val (ms, bytes) = speakToFile(tts, long, "screenoff")
            Log.i("RuOnixTest", "экран погашен: $ms мс, $bytes байт")
            assertTrue("файл подозрительно мал: $bytes", bytes > 1_000_000)
        } finally {
            tts.shutdown()
        }
    }
}
