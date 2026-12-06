package ru.kost.ruvoice

/**
 * Откуда приложение берёт обновления, модели и паки. Два источника, выбирается сборкой:
 *
 * 1. **GitHub Releases** — публичная сборка. `UPDATE_REPO` = `владелец/репозиторий`, ассеты
 *    лежат плоско в последнем релизе (`releases/latest/download/<имя>`): `version.json`,
 *    `models.json`, шесть файлов ONNX, `packs.json`, zip-архивы паков и APK.
 *    Никакого своего сервера в коде нет, GitHub отдаёт файлы без токена и умеет Range (206).
 * 2. **Свой сервер раздачи** — личная сборка (`personal`). Адрес приходит из `gradle.properties`
 *    и в git не попадает; раскладка каталогами: `version.json`, `models/models.json`,
 *    `models/<файл>`, `models/packs/packs.json`, `models/packs/<архив>`.
 *
 * Оба пустых — обновления и паки выключены: приложение работает на том, что уже стоит.
 */
object UpdateSource {
    /** `владелец/репозиторий` для GitHub Releases (публичная информация, лежит в git). */
    const val REPO = BuildConfig.UPDATE_REPO

    /** Свой сервер раздачи из сборки (в git не лежит, у публичных сборок пусто). */
    const val SERVER = BuildConfig.UPDATE_BASE

    /** Есть куда ходить за обновлениями. */
    val enabled: Boolean get() = SERVER.isNotEmpty() || REPO.isNotEmpty()

    /** Источник — GitHub Releases (плоские имена ассетов), а не каталоги своего сервера. */
    val github: Boolean get() = SERVER.isEmpty() && REPO.isNotEmpty()

    /** Каталог, в котором лежат version.json и манифесты. Со слэшем на конце. */
    val base: String
        get() = when {
            SERVER.isNotEmpty() -> SERVER
            REPO.isNotEmpty() -> "https://github.com/$REPO/releases/latest/download/"
            else -> ""
        }

    fun versionUrl(): String = base + "version.json"

    fun historyUrl(): String = base + "history.html"

    fun modelsManifestUrl(): String = base + if (github) "models.json" else "models/models.json"

    fun modelFileUrl(name: String): String = base + if (github) name else "models/$name"

    fun packsManifestUrl(): String = base + if (github) "packs.json" else "models/packs/packs.json"

    fun packFileUrl(name: String): String = base + if (github) name else "models/packs/$name"

    /** Что показать человеку: откуда берутся обновления (без длинных адресов). */
    fun describe(): String = when {
        github -> "GitHub Releases ($REPO)"
        SERVER.isNotEmpty() -> "свой сервер раздачи"
        else -> "выключены"
    }
}
