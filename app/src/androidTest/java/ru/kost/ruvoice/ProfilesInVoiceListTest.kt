package ru.kost.ruvoice

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Этап 1.5: профиль виден читалке как отдельный голос и включается по своему имени.
 * Проверяем всю цепочку — список голосов, выбор голоса, переключение профиля и его настройки.
 */
@RunWith(AndroidJUnit4::class)
class ProfilesInVoiceListTest {
    private val text = "Проверка профиля в списке голосов."
    private val shownName = "Ксения — медленно"

    @Test fun profileAppearsAsVoiceAndSwitches() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = Prefs(ctx)
        val profiles = Profiles(ctx)
        val mainRate = prefs.rate
        var made: Profiles.Profile? = null
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.ruonix")
        try {
            assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, status)
            assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, tts.setLanguage(Locale("ru", "RU")))

            // профиль с явно другим темпом
            val p = profiles.add("Медленно")
            made = p
            prefs.rate = 0.7f
            profiles.switchTo(Profiles.MAIN)
            profiles.setShownName(p.id, shownName)
            Log.i("RuOnixTest", "профиль «${p.name}»: темп в снимке ${profiles.list().first { it.id == p.id }.data["rate"]}")

            // 1) профиль попал в список голосов
            val names = tts.voices.map { it.name }
            Log.i("RuOnixTest", "голоса читалки: ${names.joinToString()}")
            assertTrue("в списке голосов нет «$shownName»", shownName in names)

            // 2) выбор этого голоса включает профиль
            val v = tts.voices.first { it.name == shownName }
            assertEquals(TextToSpeech.SUCCESS, tts.setVoice(v))
            val done = CountDownLatch(1)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { done.countDown() }
                @Deprecated("") override fun onError(id: String?) { done.countDown() }
                override fun onError(id: String?, code: Int) { done.countDown() }
            })
            val f = File(ctx.cacheDir, "profile_voice.wav")
            assertEquals(TextToSpeech.SUCCESS, tts.synthesizeToFile(text, Bundle(), f, "pv"))
            assertTrue("синтез не завершился", done.await(120, TimeUnit.SECONDS))
            Thread.sleep(300)

            val active = profiles.active()
            Log.i("RuOnixTest", "после запроса активен профиль «${active.name}», темп ${prefs.rate}")
            assertEquals("профиль не переключился", "Медленно", active.name)
            assertEquals(0.7f, prefs.rate, 0.001f)
            assertTrue("файл пуст", f.length() > 48000)
        } finally {
            profiles.switchTo(Profiles.MAIN)
            made?.let { profiles.delete(it.id) }
            prefs.rate = mainRate
            tts.shutdown()
        }
    }
}
