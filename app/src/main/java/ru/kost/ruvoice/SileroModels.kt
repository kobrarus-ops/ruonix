package ru.kost.ruvoice

import android.content.Context
import android.util.Log
import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ru.kost.ruvoice.bin.StressBin
import ru.kost.ruvoice.text.AssetTable
import ru.kost.ruvoice.text.BelNumbers
import ru.kost.ruvoice.text.Emoji
import ru.kost.ruvoice.text.Morph
import ru.kost.ruvoice.text.Normalizer
import ru.kost.ruvoice.text.HardE
import ru.kost.ruvoice.text.YoDict
import ru.kost.ruvoice.text.StressModels
import ru.kost.ruvoice.text.SymbolNames
import ru.kost.ruvoice.text.UkNumbers
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.nio.LongBuffer
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Рантайм RuOnix: модели Silero v5_6_ru в ONNX (onnxruntime), без PyTorch и без ExecuTorch.
 *
 * Конвейер синтеза — четыре сессии вместо одной tts_mel + бэкбон + head:
 *   dur_predictor  (text, speaker_ids, mask, type_ids, focus_mask)              -> dur   [1,T]
 *   pitch_predictor(те же входы)                                               -> pitch [1,1,T]
 *   acoustic       (+ durs_rate, gt_durs, gt_pitch, pitch_coefs)                -> mel [1,192,F], dur [1,T]
 *   vocoder        (mel, istft.sin_b, istft.cos_b)                             -> audio [1,600*F]
 * Таблицы iSTFT в slim-модель не входят — считаем сами (2x2400x2400 float32, ~46 МБ, ~0,7 с).
 *
 * Акцентор — тоже ONNX: признаки (символьные n-граммы 1..4 слова в угловых скобках) считаем здесь,
 * ядро EmbeddingBag и головы в ngram_core.onnx. BERT-омографы — silero_stress.onnx.
 *
 * Имена и id голосов совпадают с v5_6_ru: aidar=0, baya=1, kseniya=2, eugene=3, xenia=4.
 */
class SileroModels(private val context: Context) : StressModels {
    val data: SileroData get() = data(context)

    private var acoustic: OrtSession? = null
    private var durPred: OrtSession? = null
    private var pitchPred: OrtSession? = null
    private var vocoder: OrtSession? = null
    private var acc: OrtSession? = null
    private var homo: OrtSession? = null
    /** Чей акцентор загружен: null — штатный (ngram_core.onnx). Паки в этапе 1 не поддержаны. */
    private var accLoadedDir: String? = null
    /** Язык -> пак, чей morph.bin открыт у слоя этого языка. */
    private val morphDirs = HashMap<String, String>()
    /** id загруженного пака: null — встроенные модели v5_6_ru. */
    @Volatile var loadedPack: String? = null; private set
    /** Каталог пака, чьи ONNX-модели сейчас открыты (null — встроенные). */
    private var packDir: String? = null
    /** Акустика сама считает длительности и высоту (пак cis): отдельных предикторов нет. */
    private val fused get() = durPred == null
    val isLoaded get() = acoustic != null && vocoder != null && acc != null && (durPred != null && pitchPred != null || fused)

    /** Таблицы iSTFT и тензоры под них: строятся один раз на процесс. */
    private var sinT: OnnxTensor? = null
    private var cosT: OnnxTensor? = null
    /** Отображённые в память куски istft_tables.bin: держим ссылки, пока живы тензоры. */
    private var tablesMaps: List<ByteBuffer>? = null
    /** Словарь n-грамм акцентора (ngrams.bin в assets), грузится при первом обращении. */
    private var ngramDict: HashMap<String, Int>? = null

    @Synchronized fun ensureLoaded(pack: Pack? = null) {
        val t = System.currentTimeMillis()
        try {
            val dir = pack?.takeIf { it.onnx }?.dir
            if (acoustic == null || dir?.path != packDir) {
                closeSessions()
                val env = env()
                val n = threads.takeIf { it > 0 } ?: fastCores
                if (dir != null && pack != null) {
                    // пак со своими моделями: акустика считает длительности и высоту сама
                    acoustic = open(env, Packs.ONNX_ACOUSTIC, n, dir)
                    durPred = null
                    pitchPred = null
                    vocoder = open(env, Packs.ONNX_VOCODER, n, dir)
                    packDir = dir.path
                    loadedPack = pack.id
                    SileroTtsService.note("модели пака ${pack.id} загружены за ${System.currentTimeMillis() - t} мс, потоков $n")
                } else {
                    acoustic = open(env, M_ACOUSTIC, n)
                    durPred = open(env, M_DUR, n)
                    pitchPred = open(env, M_PITCH, n)
                    vocoder = open(env, M_VOCODER, n)
                    packDir = null
                    loadedPack = null
                    SileroTtsService.note("модели v5_6_ru загружены за ${System.currentTimeMillis() - t} мс, потоков $n")
                }
            }
            ensureStress(pack)
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    /** Акцентор и BERT-омографы без загрузки четвёрки синтеза: «Книга с ударениями» зовёт заранее. */
    @Synchronized fun ensureStress(pack: Pack? = null) {
        ensureAccentor(null)
        pack?.takeIf { it.lang != "ru" && it.dir.path != morphDirs[it.lang] }?.let { p ->
            val m = File(p.dir, Packs.MORPH).takeIf { it.isFile }
                ?.let { f -> runCatching { Morph.open(f) }.onFailure { e -> Log.e(TAG, "morph.bin пака не открылся", e) }.getOrNull() }
            if (p.lang == "uk") UkNumbers.morph = m else BelNumbers.morph = m
            morphDirs[p.lang] = p.dir.path
        }
        if ((pack?.lang ?: "ru") == "ru") ensureHomo()
    }

    @Synchronized private fun ensureAccentor(dir: File?) {
        if (acc != null && accLoadedDir == dir?.path) return
        acc?.close(); acc = null
        // Свой акцентор пака (.ptl) в ONNX-сборке не поддержан: паки — этап 2. Считаем штатным.
        if (dir != null) SileroTtsService.note("акцентор пака не поддержан в ONNX-сборке, берём штатный")
        acc = open(env(), M_NGRAM, 1)
        accLoadedDir = null
    }

    @Synchronized private fun ensureHomo() {
        if (homo == null) homo = open(env(), M_STRESS, threads.takeIf { it > 0 } ?: fastCores)
    }

    /** Потоки forward. У ORT число потоков задаётся при создании сессии, поэтому смена числа
     * закрывает сессии — следующая фраза загрузит их заново. */
    var threads = 0
        @Synchronized set(n) {
            if (n == field) return
            field = n
            SileroTtsService.note("потоков синтеза: $n")
            if (acoustic != null) {
                closeSessions()
                SileroTtsService.note("сессии закрыты, перезагрузятся с новым числом потоков")
            }
        }

    /** Бэкбон целиком в памяти — у ORT всегда так (mmap нет). Оставлено ради настроек RuVoice. */
    var resident = false
        @Synchronized set(v) {
            if (v == field) return
            field = v
        }

    /** Загружена ли четвёрка синтеза. */
    val loaded: Boolean @Synchronized get() = acoustic != null

    private fun closeSessions() {
        acoustic?.close(); durPred?.close(); pitchPred?.close(); vocoder?.close()
        acoustic = null; durPred = null; pitchPred = null; vocoder = null; loadedPack = null; packDir = null
    }

    @Synchronized fun release() {
        closeSessions()
        acc?.close(); homo?.close(); acc = null; homo = null; accLoadedDir = null
        sinT?.close(); cosT?.close(); sinT = null; cosT = null; tablesMaps = null
    }

    /** Пак поставлен заново или удалён: в этапе 1 паков нет, снимаем только морфологию языка. */
    @Synchronized fun releasePack(id: String) {
        for (lang in morphDirs.filterValues { File(it).name == id }.keys) {
            morphDirs.remove(lang)
            if (lang == "uk") UkNumbers.morph = null else BelNumbers.morph = null
        }
    }

    // ---------------------------------------------------------------- акцентор и омографы

    @Synchronized override fun accentor(words: List<String>): Pair<Array<FloatArray>, Array<FloatArray>> {
        if (acc == null) ensureAccentor(null)
        if (words.isEmpty()) return Pair(emptyArray(), emptyArray())
        val dict = ngramDict()
        val ids = ArrayList<Long>(words.size * 12)
        val offs = LongArray(words.size)
        for ((w, word) in words.withIndex()) {
            val s = "<" + word + ">"
            val start = ids.size
            for (n in 1..4) {
                var i = 0
                while (i + n <= s.length) {
                    dict[s.substring(i, i + n)]?.let { ids.add(it.toLong()) }
                    i++
                }
            }
            if (ids.size == start) ids.add(UNK_ID)          // ни одна n-грамма не нашлась
            offs[w] = start.toLong()
        }
        val indT = OnnxTensor.createTensor(env(), LongBuffer.wrap(ids.toLongArray()), longArrayOf(ids.size.toLong()))
        val offT = OnnxTensor.createTensor(env(), LongBuffer.wrap(offs), longArrayOf(offs.size.toLong()))
        try {
            acc!!.run(mapOf("ind" to indT, "offsets" to offT)).use { r ->
                val stress = softmaxRows(r.get(0) as OnnxTensor)
                val yo = softmaxRows(r.get(1) as OnnxTensor)
                return stress to yo
            }
        } finally {
            indT.close(); offT.close()
        }
    }

    @Synchronized override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray): FloatArray {
        ensureHomo()
        if (ids.isEmpty()) return FloatArray(0)
        val b = ids.size
        val len = ids.maxOf { it.size }
        val flat = LongArray(b * len) { data.bertPad.toLong() }
        for ((i, row) in ids.withIndex()) row.copyInto(flat, i * len)
        val idsT = OnnxTensor.createTensor(env(), LongBuffer.wrap(flat), longArrayOf(b.toLong(), len.toLong()))
        val sT = OnnxTensor.createTensor(env(), LongBuffer.wrap(starts), longArrayOf(b.toLong()))
        val eT = OnnxTensor.createTensor(env(), LongBuffer.wrap(ends), longArrayOf(b.toLong()))
        try {
            homo!!.run(mapOf("input_ids" to idsT, "homo_start_ids" to sT, "homo_end_ids" to eT)).use { r ->
                val logits = (r.get(0) as OnnxTensor).floatBuffer
                val a = FloatArray(logits.remaining()); logits.get(a)
                return FloatArray(b) { (1.0 / (1.0 + exp(-a[it].toDouble()))).toFloat() }
            }
        } finally {
            idsT.close(); sT.close(); eT.close()
        }
    }

    // ---------------------------------------------------------------- синтез

    /** durs[i] — число фреймов, занятых i-м входным символом seq (включая sos/eos). */
    data class Synth(val audio: FloatArray, val durs: FloatArray)

    /**
     * rates/pitches — коэффициенты темпа и высоты по символам (durs_rate, pitch_coefs; высота 0 —
     * «робот»), focus — логическое ударение по символам (focus_mask, 0..3), symbDurs — явная
     * длительность символа в кадрах (symb_durs: индекс в seq -> кадры по 12,5 мс).
     * Частота всегда 48000: модель обучена только на неё.
     */
    fun synthesize(seq: LongArray, speakerId: Int, sampleRate: Int, rates: FloatArray, pitches: FloatArray, typeIds: LongArray,
                   focus: LongArray, symbDurs: Map<Long, Long>, types: Boolean = true, cancelled: () -> Boolean = { false }): Synth {
        check(acoustic != null) { "модели не загружены" }
        val env = env()
        val t = seq.size
        val tn = t.toLong()
        val start = System.nanoTime()

        val seqT = OnnxTensor.createTensor(env, LongBuffer.wrap(seq), longArrayOf(1, tn))
        val spkT = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(speakerId.toLong())), longArrayOf(1))
        val zerosT = OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(t)), longArrayOf(1, tn))
        val typeT = if (types && typeIds.size == t) OnnxTensor.createTensor(env, LongBuffer.wrap(typeIds), longArrayOf(1, tn)) else zerosT
        val focusT = if (types && focus.size == t && focus.any { it != 0L }) OnnxTensor.createTensor(env, LongBuffer.wrap(focus), longArrayOf(1, tn)) else zerosT
        val maskBytes = ByteBuffer.allocateDirect(t).apply {
            for (i in 0 until t) put(if (seq[i] == 0L) 1 else 0)
            rewind()
        }
        val maskT = OnnxTensor.createTensor(env, maskBytes, longArrayOf(1, tn), OnnxJavaType.BOOL)
        try {
            // длительности и высота: отдельными предикторами (v5_6) или внутри акустики (пак cis)
            val gtDur = FloatArray(t)
            val pitch: FloatArray
            if (fused) {
                // у пака акустика сама считает длительности: явные паузы (symbDurs) внутри графа не применить
                pitch = FloatArray(0)
                if (symbDurs.isNotEmpty()) SileroTtsService.note("пак ${loadedPack}: явные паузы не поддержаны")
            } else {
                val durRaw = runF32(durPred!!, mapOf(
                    "text" to seqT, "speaker_ids" to spkT, "mask" to maskT,
                    "type_ids" to typeT, "focus_mask" to focusT))
                for (i in 0 until t) gtDur[i] = (exp(durRaw[i].toDouble()) - 1.0).toFloat()
                for ((idx, frames) in symbDurs) {
                    val i = idx.toInt()
                    if (i in 0 until t) gtDur[i] = frames.toFloat()
                }
                if (cancelled()) throw java.util.concurrent.CancellationException()
                pitch = runF32(pitchPred!!, mapOf(
                    "text" to seqT, "speaker_ids" to spkT, "mask" to maskT,
                    "type_ids" to typeT, "focus_mask" to focusT))
                if (cancelled()) throw java.util.concurrent.CancellationException()
            }

            val ratesT = OnnxTensor.createTensor(env, FloatBuffer.wrap(if (rates.size == t) rates else FloatArray(t) { 1f }), longArrayOf(1, tn))
            val pitchesT = OnnxTensor.createTensor(env, FloatBuffer.wrap(if (pitches.size == t) pitches else FloatArray(t) { 1f }), longArrayOf(1, tn))
            val gtDurT = if (fused) null else OnnxTensor.createTensor(env, FloatBuffer.wrap(gtDur), longArrayOf(1, tn))
            val gtPitchT = if (fused) null else OnnxTensor.createTensor(env, FloatBuffer.wrap(pitch), longArrayOf(1, 1, tn))
            val mel: FloatArray
            val melLen: Int
            try {
                // кормим только те входы, которые граф объявил: у v5_6 их 8, у пака cis — 4
                val wants = acoustic!!.inputNames
                val feed = HashMap<String, OnnxTensor>(8)
                feed["sequence"] = seqT; feed["speaker_ids"] = spkT
                if ("durs_rate" in wants) feed["durs_rate"] = ratesT
                if ("pitch_coefs" in wants) feed["pitch_coefs"] = pitchesT
                if ("gt_durs" in wants && gtDurT != null) feed["gt_durs"] = gtDurT
                if ("gt_pitch" in wants && gtPitchT != null) feed["gt_pitch"] = gtPitchT
                if ("type_ids" in wants) feed["type_ids"] = typeT
                if ("focus_mask" in wants) feed["focus_mask"] = focusT
                acoustic!!.run(feed).use { r ->
                    val mt = r.get(0) as OnnxTensor
                    melLen = mt.info.shape[2].toInt()
                    mel = copyF32(mt)
                    if (fused) {
                        val d = runCatching { r.get(1) as OnnxTensor }.getOrNull()
                        if (d != null) copyF32(d).let { v -> for (i in 0 until minOf(t, v.size)) gtDur[i] = v[i] }
                    }
                }
            } finally {
                ratesT.close(); pitchesT.close(); gtDurT?.close(); gtPitchT?.close()
            }
            if (cancelled()) throw java.util.concurrent.CancellationException()

            // вокодер: mel -> спектр -> iSTFT по таблицам -> звук (всё внутри модели)
            val tb = System.nanoTime()
            val pair = tables(env)
            val melT = OnnxTensor.createTensor(env, FloatBuffer.wrap(mel), longArrayOf(1, 192, melLen.toLong()))
            val audio: FloatArray
            try {
                val vw = vocoder!!.inputNames
                val vfeed = HashMap<String, OnnxTensor>(3)
                vfeed["mel"] = melT
                if ("istft.sin_b" in vw) { vfeed["istft.sin_b"] = pair.first; vfeed["istft.cos_b"] = pair.second }
                vocoder!!.run(vfeed).use { r ->
                    audio = copyF32(r.get(0) as OnnxTensor)
                }
            } finally {
                melT.close()
            }
            backboneMs.addAndGet((System.nanoTime() - tb) / 1_000_000)
            liteMs.addAndGet((System.nanoTime() - start) / 1_000_000)
            Log.i(TAG, "синтез ${(System.nanoTime() - start) / 1_000_000} мс, звук ${audio.size * 1000L / SR} мс, $t симв.")
            return Synth(audio, gtDur)
        } finally {
            seqT.close(); spkT.close(); maskT.close()
            if (typeT !== zerosT) typeT.close()
            if (focusT !== zerosT) focusT.close()
            zerosT.close()
        }
    }

    /** Таблицы sin/cos для iSTFT: sin_b[i][j]=sin(2*pi*i*j/N), cos_b[i][j]=cos(2*pi*i*j/N).
     * Считаются один раз и кладутся в istft_tables.bin рядом с моделями. При следующем старте
     * файл отображается в память, и тензоры читают его без копирования: ~30 мс вместо ~0,7 с.
     * Поворот комплексной единицы с перенормировкой раз в 64 шага — так 5,76 млн значений
     * считаются за ~0,7 с вместо 2 с у Math.sin/cos на каждую пару. */
    @Synchronized private fun tables(env: OrtEnvironment): Pair<OnnxTensor, OnnxTensor> {
        sinT?.let { s -> cosT?.let { c -> return s to c } }
        val n = NFFT
        val shape = longArrayOf(n.toLong(), n.toLong())
        val bytes = n.toLong() * n * 4
        val file = File(modelsDir(context), TABLES)

        if (file.isFile && file.length() == TABLES_HEADER + 2 * bytes) {
            try {
                val t0 = System.currentTimeMillis()
                val ch = RandomAccessFile(file, "r").channel
                val head = ByteBuffer.allocate(TABLES_HEADER.toInt())
                ch.read(head, 0L)
                head.flip()
                val magic = ByteArray(4); head.get(magic)
                val ver = head.int
                if (String(magic, Charsets.US_ASCII) == "RONX" && ver == n) {
                    val sMap = ch.map(FileChannel.MapMode.READ_ONLY, TABLES_HEADER, bytes)
                        .order(ByteOrder.nativeOrder())
                    val cMap = ch.map(FileChannel.MapMode.READ_ONLY, TABLES_HEADER + bytes, bytes)
                        .order(ByteOrder.nativeOrder())
                    val s = OnnxTensor.createTensor(env, sMap.asFloatBuffer(), shape)
                    val c = OnnxTensor.createTensor(env, cMap.asFloatBuffer(), shape)
                    tablesMaps = listOf(sMap, cMap)
                    sinT = s; cosT = c
                    SileroTtsService.note("таблицы iSTFT из кэша за ${System.currentTimeMillis() - t0} мс")
                    return s to c
                }
                Log.w(TAG, "кэш таблиц iSTFT не подходит: N в файле $ver, нужен $n — считаю заново")
            } catch (e: Exception) {
                Log.w(TAG, "кэш таблиц iSTFT не прочитался, считаю заново", e)
            }
        }

        val t0 = System.currentTimeMillis()
        val sBytes = ByteBuffer.allocateDirect(bytes.toInt()).order(ByteOrder.nativeOrder())
        val cBytes = ByteBuffer.allocateDirect(bytes.toInt()).order(ByteOrder.nativeOrder())
        val sBuf = sBytes.asFloatBuffer()
        val cBuf = cBytes.asFloatBuffer()
        val step = 2.0 * Math.PI / n
        for (i in 0 until n) {
            val th = step * i
            val c0 = cos(th); val s0 = sin(th)
            var cr = 1.0; var ci = 0.0
            for (j in 0 until n) {
                cBuf.put(cr.toFloat()); sBuf.put(ci.toFloat())
                val nr = cr * c0 - ci * s0
                ci = cr * s0 + ci * c0
                cr = nr
                if ((j and 63) == 63) { val m = sqrt(cr * cr + ci * ci); cr /= m; ci /= m }
            }
        }
        sBuf.position(0); cBuf.position(0)
        val s = OnnxTensor.createTensor(env, sBuf, shape)
        val c = OnnxTensor.createTensor(env, cBuf, shape)
        sinT = s; cosT = c
        SileroTtsService.note("таблицы iSTFT ${2L * n * n * 4 / 1048576} МБ посчитаны за ${System.currentTimeMillis() - t0} мс")

        // на диск — в фоне, чтобы не задерживать первый синтез
        val sCopy: ByteBuffer = sBytes.duplicate()
        val cCopy: ByteBuffer = cBytes.duplicate()
        Thread {
            val tmp = File(file.parentFile, "$TABLES.tmp")
            try {
                RandomAccessFile(tmp, "rw").use { raf ->
                    raf.setLength(0)
                    val ch = raf.channel
                    // заголовок пишем big-endian: он не зависит от порядка байт устройства
                    val head = ByteBuffer.allocate(TABLES_HEADER.toInt())
                    head.put("RONX".toByteArray(Charsets.US_ASCII)); head.putInt(n); head.flip()
                    while (head.hasRemaining()) ch.write(head)
                    while (sCopy.hasRemaining()) ch.write(sCopy)
                    while (cCopy.hasRemaining()) ch.write(cCopy)
                }
                if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
                Log.i(TAG, "таблицы iSTFT сохранены: ${file.length()} байт")
            } catch (e: Exception) {
                Log.w(TAG, "не удалось сохранить таблицы iSTFT", e)
                tmp.delete()
            }
        }.start()
        return s to c
    }

    /** Словарь n-грамм акцентора: [длина:short][utf8][id:int] подряд, около 126 тысяч записей. */
    @Synchronized private fun ngramDict(): HashMap<String, Int> {
        ngramDict?.let { return it }
        val t = System.currentTimeMillis()
        val raw = context.assets.open(NGRAMS).use { it.readBytes() }
        val m = HashMap<String, Int>(1 shl 18)
        DataInputStream(java.io.ByteArrayInputStream(raw)).use { i ->
            while (i.available() > 0) {
                val len = i.readUnsignedShort()
                val bytes = ByteArray(len)
                i.readFully(bytes)
                m[String(bytes, Charsets.UTF_8)] = i.readInt()
            }
        }
        check(m.size > 100000) { "ngrams.bin: прочитано ${m.size} из ожидаемых 126 523, байт ${raw.size}" }
        Log.i(TAG, "ngrams.bin: ${m.size} записей за ${System.currentTimeMillis() - t} мс")
        ngramDict = m
        return m
    }

    // ---------------------------------------------------------------- служебное

    private fun open(env: OrtEnvironment, name: String, nThreads: Int, dir: File? = null): OrtSession {
        val f = File(dir ?: modelsDir(context), name)
        check(f.isFile) { "нет модели ${f.absolutePath}" }
        val o = OrtSession.SessionOptions()
        o.setIntraOpNumThreads(nThreads.coerceAtLeast(1))
        o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        return env.createSession(f.absolutePath, o)
    }

    private fun runF32(s: OrtSession, inputs: Map<String, OnnxTensor>): FloatArray =
        s.run(inputs).use { r -> copyF32(r.get(0) as OnnxTensor) }

    private fun copyF32(t: OnnxTensor): FloatArray {
        val fb = t.floatBuffer
        val a = FloatArray(fb.remaining()); fb.get(a)
        return a
    }

    private fun softmaxRows(t: OnnxTensor): Array<FloatArray> {
        val shape = t.info.shape
        val rows = shape[0].toInt(); val cols = shape[1].toInt()
        val d = copyF32(t)
        return Array(rows) { r ->
            var max = Float.NEGATIVE_INFINITY
            for (c in 0 until cols) if (d[r * cols + c] > max) max = d[r * cols + c]
            var sum = 0.0
            val e = DoubleArray(cols) { i -> exp((d[r * cols + i] - max).toDouble()).also { sum += it } }
            FloatArray(cols) { i -> (e[i] / sum).toFloat() }
        }
    }

    companion object {
        const val TAG = "RuOnix"
        const val SR = 48000
        /** Длина кадра iSTFT: 2400 отсчётов = 50 мс, шаг 600 = 12,5 мс. */
        const val NFFT = 2400
        const val UNK_ID = 126521L

        const val M_ACOUSTIC = "acoustic_v5_6_ru.onnx"
        const val M_DUR = "dur_predictor_v5_6_ru.onnx"
        const val M_PITCH = "pitch_predictor_v5_6_ru.onnx"
        const val M_VOCODER = "vocoder_v5_6_ru.onnx"
        const val M_NGRAM = "ngram_core.onnx"
        const val M_STRESS = "silero_stress.onnx"
        const val NGRAMS = "ngrams.bin"
        /** Кэш таблиц iSTFT рядом с моделями: 8 байт заголовка (RONX + N) и два блока float32. */
        const val TABLES = "istft_tables.bin"
        const val TABLES_HEADER = 8L

        /** Штатные голоса v5_6_ru: id совпадают с silero_ru.json, поэтому пересчёта нет. */
        val VOICES = listOf("aidar", "baya", "kseniya", "eugene", "xenia")

        private var environment: OrtEnvironment? = null
        fun env(): OrtEnvironment = environment ?: synchronized(this) {
            environment ?: OrtEnvironment.getEnvironment().also { environment = it }
        }

        /** Папка моделей. Внешняя app-specific (Android/data/<пакет>/files/onnx) удобна для adb push
         * при отладке; если её нет — внутренняя filesDir/onnx. Докачка по сети — следующий шаг. */
        fun modelsDir(context: Context): File {
            val ext = context.getExternalFilesDir(null)?.let { File(it, "onnx") }
            if (ext != null && File(ext, M_ACOUSTIC).isFile) return ext
            return File(context.filesDir, "onnx")
        }

        /** Время синтеза с запуска процесса: общее и отдельно вокодер — для Perf. */
        val liteMs = java.util.concurrent.atomic.AtomicLong()
        val backboneMs = java.util.concurrent.atomic.AtomicLong()

        @Volatile private var instance: SileroModels? = null
        fun shared(context: Context): SileroModels =
            instance ?: synchronized(this) { instance ?: SileroModels(context.applicationContext).also { instance = it } }

        /** Ядра быстрее самого медленного кластера (по cpuinfo_max_freq). */
        val fastCores: Int by lazy {
            val freqs = File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }
                ?.mapNotNull { runCatching { File(it, "cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull() }
                ?: emptyList()
            val fast = freqs.minOrNull()?.let { m -> freqs.count { it > m } } ?: 0
            if (fast > 0) fast else Runtime.getRuntime().availableProcessors()
        }

        @Volatile private var sharedData: SileroData? = null
        fun data(context: Context): SileroData = sharedData ?: synchronized(this) {
            sharedData ?: run {
                val ctx = context.applicationContext
                val t = System.nanoTime()
                val d = SileroData(StressBin.File(asset(ctx, "silero/stress.bin")))
                Log.i(TAG, "stress.bin: ${(System.nanoTime() - t) / 1_000_000} мс")
                Normalizer.morph = runCatching { Morph.open(ctx) }.onFailure { e -> Log.e(TAG, "morph.bin не открылся", e) }.getOrNull()
                YoDict.shared = YoDict(d.yo)
                HardE.shared = runCatching { HardE.open(ctx) }.onFailure { e -> Log.e(TAG, "hard_e.txt не открылся", e) }.getOrNull()
                Emoji.shared = runCatching { Emoji.open(ctx) }.onFailure { e -> Log.e(TAG, "emoji_ru.tsv не открылся", e) }.getOrNull()
                SymbolNames.cldr = runCatching { SymbolNames.open(ctx) }.onFailure { e -> Log.e(TAG, "symbols_ru.tsv не открылся", e) }.getOrNull()
                AssetTable.context = ctx
                d.also { sharedData = it }
            }
        }

        private fun asset(ctx: Context, name: String): ByteBuffer = try {
            ctx.assets.openFd(name).use { fd -> fd.createInputStream().channel.use { it.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.length) } }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "$name без mmap, читаем целиком: $e")
            ByteBuffer.wrap(ctx.assets.open(name).use { it.readBytes() })
        }

        /** Только те голоса, что есть в ONNX-модели v5_6_ru (в silero_ru.json их 22 — остальные из паков). */
        fun speakers(context: Context): Set<String> = VOICES.toSet()
    }
}
