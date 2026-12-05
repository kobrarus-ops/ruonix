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
 * Каналы v5_6 на слух и для замера: тип предложения (type_ids) и логическое ударение (focus_mask).
 * Главное сравнение — «Это правда?» с правилом «интонация» и без него: слова те же, меняется
 * только канал, поэтому разница в мелодии принадлежит модели, а не тексту.
 * Ударение в разметке RuVoice — одна звёздочка (`*слово*`), не две.
 */
@RunWith(AndroidJUnit4::class)
class IntonationTest {
    private data class Case(val name: String, val text: String, val rulesOff: Set<String> = emptySet(),
                            val focus: Int? = null)

    private val cases = listOf(
        Case("st", "Это правда."),
        Case("general_q", "Это правда?"),
        Case("q_rule_off", "Это правда?", rulesOff = setOf("intonation")),
        Case("exclam", "Это правда!"),
        Case("wh_q", "Кто пришёл домой?"),
        Case("tag_q", "Ты придёшь завтра, правда?"),
        Case("alternative_q", "Пойдём в кино или останемся дома?"),
        Case("flat", "Я очень хочу спать."),
        Case("focus1", "Я *очень* хочу спать.", focus = 1),
        Case("focus3", "Я *очень* хочу спать.", focus = 3),
        Case("focus_rule_off", "Я *очень* хочу спать.", rulesOff = setOf("focus")),
    )

    @Test fun intonationChannels() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = Prefs(ctx)
        val savedOff = prefs.rulesOff
        val savedFocus = prefs.focusLevel
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.ruonix")
        try {
            assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, status)
            assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, tts.setLanguage(Locale("ru", "RU")))
            tts.voice = tts.voices.first { it.name == "xenia-ru" }

            var errors = 0
            for (c in cases) {
                prefs.rulesOff = savedOff + c.rulesOff
                prefs.focusLevel = c.focus ?: savedFocus
                val done = CountDownLatch(1)
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { done.countDown() }
                    @Deprecated("") override fun onError(id: String?) { errors++; done.countDown() }
                    override fun onError(id: String?, code: Int) { errors++; done.countDown() }
                })
                val f = File(ctx.cacheDir, "inton_${c.name}.wav")
                f.delete()
                val t0 = System.currentTimeMillis()
                assertEquals("synthesizeToFile отклонён для ${c.name}",
                    TextToSpeech.SUCCESS, tts.synthesizeToFile(c.text, Bundle(), f, "i_${c.name}"))
                assertTrue("таймаут синтеза для ${c.name}", done.await(180, TimeUnit.SECONDS))
                Log.i("RuOnixTest", "интонация ${c.name}: ${System.currentTimeMillis() - t0} мс, " +
                    "${f.length()} байт, «${c.text}», off=${c.rulesOff}, focus=${c.focus}")
                assertTrue("файл мал для ${c.name}", f.length() > 48000)
            }
            assertEquals(0, errors)
        } finally {
            prefs.rulesOff = savedOff
            prefs.focusLevel = savedFocus
            tts.shutdown()
        }
    }
}
