package ru.kost.ruvoice

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile

/** Загрузка моделей по сети: манифест, докачка с обрыва, sha256, состояние каталога. */
@RunWith(AndroidJUnit4::class)
class ModelStoreTest {

    @Test fun manifestIsReadableAndConsistent() {
        val m = ModelStore.fetchManifest()
        Log.i("RuOnixTest", "манифест: ${m.files.size} файлов, ${m.totalBytes} байт")
        assertTrue("в манифесте меньше шести файлов", m.files.size >= 6)
        assertEquals(m.totalBytes, m.files.sumOf { it.size })
        assertTrue("нет acoustic", m.files.any { it.name == "acoustic_v5_6_ru.onnx" })
    }

    @Test fun downloadsAndResumesWithCorrectHash() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.cacheDir, "onnx_dl_test")
        dir.deleteRecursively()
        dir.mkdirs()
        val man = ModelStore.fetchManifest()
        // самый маленький файл — чтобы проверять механику, а не гонять 200 МБ
        val spec = man.files.minByOrNull { it.size }!!
        Log.i("RuOnixTest", "качаю ${spec.name}, ${spec.size} байт")

        // 1) с нуля
        val t0 = System.currentTimeMillis()
        ModelStore.download(spec, dir)
        val f = File(dir, spec.name)
        assertTrue("файл не появился", f.isFile)
        assertEquals("размер не совпал", spec.size, f.length())
        assertEquals("sha256 не совпал", spec.sha256, ModelStore.sha256(f))
        assertEquals(ModelStore.State.OK, ModelStore.state(dir, spec))
        Log.i("RuOnixTest", "скачан за ${System.currentTimeMillis() - t0} мс, sha256 верный")

        // 2) докачка: обрезаем до 1 МБ и проверяем, что Range подхватил остаток
        RandomAccessFile(f, "rw").use { it.setLength(1024L * 1024) }
        val part = File(dir, spec.name + ".part")
        f.renameTo(part)
        assertEquals("подготовка обрыва не удалась", 1024L * 1024, part.length())
        var sawResume = false
        val t1 = System.currentTimeMillis()
        ModelStore.download(spec, dir, onProgress = { p -> if (p.fileDone > 1024L * 1024) sawResume = true })
        assertTrue("докачка не началась с места обрыва", sawResume)
        assertEquals("после докачки размер не тот", spec.size, f.length())
        assertEquals("после докачки хеш не тот", spec.sha256, ModelStore.sha256(f))
        Log.i("RuOnixTest", "докачано с 1 МБ за ${System.currentTimeMillis() - t1} мс, хеш верный")

        // 3) битый файл — состояние BAD, sync его перекачает
        RandomAccessFile(f, "rw").use { it.seek(100); it.write(byteArrayOf(0, 0, 0, 0)) }
        assertEquals(ModelStore.State.BAD, ModelStore.state(dir, spec))
        val res = ModelStore.sync(dir, only = setOf(spec.name))
        assertTrue("sync не починил битый файл: ${res.failed}", res.ok)
        assertEquals("после sync хеш не тот", spec.sha256, ModelStore.sha256(f))
        Log.i("RuOnixTest", "битый файл перекачан, ${res.summary()}")
        dir.deleteRecursively()
    }

    @Test fun realModelDirIsComplete() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = ModelStore.dir(ctx)
        val man = ModelStore.fetchManifest()
        val bad = ArrayList<String>()
        for (spec in man.files) {
            val st = ModelStore.state(dir, spec)
            if (st != ModelStore.State.OK) bad += "${spec.name}: $st"
        }
        Log.i("RuOnixTest", "каталог моделей ${dir.absolutePath}: ${man.files.size - bad.size} из ${man.files.size} верны")
        assertTrue("неполные модели: $bad", bad.isEmpty())
    }
}
