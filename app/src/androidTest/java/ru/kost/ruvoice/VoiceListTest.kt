package ru.kost.ruvoice

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Список голосов на вкладке «Голос» и список, который отдаёт движок, должны совпадать.
 * Раньше настройки брали голоса из silero_ru.json (22 голоса старого RuVoice), а в ONNX-модели
 * v5_6_ru их пять — 17 голосов выбирались в настройках и молча не работали.
 */
@RunWith(AndroidJUnit4::class)
class VoiceListTest {
    @Test fun uiVoiceListMatchesEngine() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val packs = Packs.installed(ctx.filesDir)
        val ui = Speaker.names(SileroModels.data(ctx), packs)
        val engine = Speaker.names(SileroModels.speakers(ctx), packs)
        println("настройки: $ui")
        println("движок:    $engine")
        assertEquals("список настроек и движка разошлись", engine, ui)
        assertFalse("голос старого RuVoice в списке", ui.any { it == "dmitri" })
        assertTrue("пять штатных голосов v5_6", ui.containsAll(listOf("aidar", "baya", "eugene", "kseniya", "xenia")))
    }
}
