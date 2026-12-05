package ru.kost.ruvoice

import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Имя, заданное в настройках полем «Показывать в списке голосов», должно появиться в списке голосов
 * движка — то есть его увидят читалки. Тест проверяет состояние телефона, поэтому если имя не задано,
 * он пропускается: значение ставится руками через вкладку «Профили».
 */
@RunWith(AndroidJUnit4::class)
class ShownFromUiTest {
    @Test fun shownNameReachesReaders() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val profiles = Profiles(ctx)
        val active = profiles.active()
        val shown = profiles.shownName(active.id)
        Log.i("RuOnixTest", "профиль «${active.name}», имя в списке голосов: $shown")
        assumeTrue("имя в списке голосов не задано — проверять нечего", shown != null)

        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.ruonix")
        try {
            assertTrue("движок не подключился", ready.await(60, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, status)
            val names = tts.voices.orEmpty().map { it.name }
            Log.i("RuOnixTest", "читалка видит голоса: $names")
            assertTrue("имени «$shown» нет в списке голосов движка", shown in names)
        } finally {
            tts.shutdown()
        }
    }
}
