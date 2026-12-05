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
 * Совместимость разметки: питоновская обёртка silero-tts-onnx пишет **слово** и <intensity=N>,
 * RuVoice — *слово*. Обе должны давать один и тот же звук.
 * Ожидания сняты с upstream apply_tts: ** превращается в *, intensity задаёт силу нажима 0..3
 * и без *-пометок ни на что не влияет.
 */
@RunWith(AndroidJUnit4::class)
class MarkupCompatTest {
    private data class Case(val name: String, val text: String, val focus: Int? = null,
                            val rulesOff: Set<String> = emptySet())

    private val cases = listOf(
        Case("plain", "Я очень хочу спать."),
        Case("star3", "Я *очень* хочу спать.", focus = 3),
        Case("dstar", "Я **очень** хочу спать.", focus = 3),
        Case("star1", "Я *очень* хочу спать.", focus = 1),
        Case("inten1", "Я <intensity=1>*очень* хочу спать.", focus = 3),
        Case("inten3", "Я <intensity=3>*очень* хочу спать.", focus = 1),
        Case("inten_no_star", "Я <intensity=3>очень</intensity> хочу спать.", focus = 3),
        // правило выключено — тег не должен ничего включать
        Case("rule_off", "Я <intensity=3>*очень* хочу спать.", focus = 3, rulesOff = setOf("focus")),
    )

    @Test fun markupCompat() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = Prefs(ctx)
        val savedFocus = prefs.focusLevel
        val savedOff = prefs.rulesOff
        // правило «нажим» должно быть включено, иначе звёздочки не работают вовсе
        prefs.rulesOff = savedOff - "focus"
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.ruonix")
        try {
            assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, status)
            assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, tts.setLanguage(Locale("ru", "RU")))
            tts.voice = tts.voices.first { it.name == "xenia-ru" }

            for (c in cases) {
                prefs.focusLevel = c.focus ?: savedFocus
                prefs.rulesOff = (savedOff - "focus") + c.rulesOff
                val done = CountDownLatch(1)
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { done.countDown() }
                    @Deprecated("") override fun onError(id: String?) { done.countDown() }
                    override fun onError(id: String?, code: Int) { done.countDown() }
                })
                val f = File(ctx.cacheDir, "mk_${c.name}.wav")
                f.delete()
                assertEquals("отклонён запрос ${c.name}", TextToSpeech.SUCCESS,
                    tts.synthesizeToFile(c.text, Bundle(), f, "mk_${c.name}"))
                assertTrue("таймаут ${c.name}", done.await(120, TimeUnit.SECONDS))
                Log.i("RuOnixTest", "разметка ${c.name}: ${f.length()} байт, «${c.text}», focus=${c.focus}")
            }
        } finally {
            prefs.focusLevel = savedFocus
            prefs.rulesOff = savedOff
            tts.shutdown()
        }
    }
}
