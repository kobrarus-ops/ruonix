import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Ключ релизной подписи — в local.properties (не в git): release.storeFile/storePassword/keyAlias/keyPassword.
val localProps = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }

android {
    namespace = "ru.kost.ruvoice"
    compileSdk = 35
    defaultConfig {
        applicationId = "ru.ruonix"
        // 24 — требование onnxruntime-android 1.32 (у RuVoice было 23 под PyTorch Lite)
        minSdk = 24
        targetSdk = 35
        // Схема версий (вариант А): имя = база апстрима + номер нашей сборки на этой базе,
        // код = код апстрима × 100 + номер сборки. 1.1.7 → 10107 → 1010701.
        // Обновление сравнивает ТОЛЬКО versionCode, поэтому он обязан строго расти.
        versionCode = 1010701
        versionName = "1.1.7-ruonix.1"
        buildConfigField("String", "UPSTREAM", "\"1.1.7\"")
        // Адрес раздачи обновлений и паков. Значение НЕ в git: personal — из gradle.properties
        // (ruonix.updateBase), public — из переменной окружения RUONIX_UPDATE_BASE.
        // Пусто — приложение считает, что проверка обновлений недоступна.
        buildConfigField("String", "UPDATE_BASE", "\"\"")
        // Источник обновлений публичных сборок — GitHub Releases этого репозитория.
        // Публичная информация, не секрет: version.json, models.json, packs.json, файлы
        // моделей, архивы паков и APK берутся из releases/latest/download/<имя>.
        // У личной сборки (personal) пусто — она ходит на свой сервер из gradle.properties.
        buildConfigField("String", "UPDATE_REPO", "\"kobrarus-ops/ruonix\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Сборка только под 32 бита — для 32-битных устройств (ТВ-приставка RockTek GT1).
        // ONNX Runtime 1.32.0 содержит готовую armeabi-v7a-сборку, паки голосов от ABI не зависят.
        ndk { abiFilters += listOf("armeabi-v7a") }
    }
    // full — модель v5_5_ru в APK (app/src/full/assets/silero), lite — без неё: штатные голоса ставятся
    // паком ruvoice-pack-ru.zip, обновление приложения не тянет 85 МБ модели. applicationId и versionCode
    // одни — ставятся друг поверх друга, паки и настройки сохраняются.
    flavorDimensions += "model"
    productFlavors {
        create("full") { dimension = "model"; buildConfigField("boolean", "BUILTIN_MODEL", "true") }
        create("lite") { dimension = "model"; buildConfigField("boolean", "BUILTIN_MODEL", "false"); versionNameSuffix = "-lite" }
        // personal — личная сборка: адрес из gradle.properties (в git не лежит).
        create("personal") {
            dimension = "model"
            buildConfigField("boolean", "BUILTIN_MODEL", "true")
            versionNameSuffix = "-personal"
            buildConfigField("String", "UPDATE_REPO", "\"\"")
            buildConfigField("String", "UPDATE_BASE", "\"" + (localProps.getProperty("ruonix.updateBase")
                ?: rootProject.findProperty("ruonix.updateBase")?.toString()
                ?: "").let { if (it.isEmpty() || it.endsWith("/")) it else "$it/" } + "\"")
        }
    }
    // Публичная сборка: адрес раздачи берётся из переменной окружения при сборке
    // (RUONIX_UPDATE_BASE=... ./gradlew assembleFullRelease). Не задана — обновления и паки выключены.
    val envBase = System.getenv("RUONIX_UPDATE_BASE").orEmpty().let { if (it.isEmpty() || it.endsWith("/")) it else "$it/" }
    androidComponents.onVariants { v ->
        if (v.flavorName != "personal" && envBase.isNotEmpty())
            v.buildConfigFields.put("UPDATE_BASE", com.android.build.api.variant.BuildConfigField(
                "String", "\"$envBase\"", null))
    }
    buildFeatures { buildConfig = true }
    signingConfigs {
        localProps.getProperty("release.storeFile")?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = localProps.getProperty("release.storePassword")
                keyAlias = localProps.getProperty("release.keyAlias")
                keyPassword = localProps.getProperty("release.keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
        // debug тем же ключом: ставится поверх релиза с телефона без удаления настроек и словарей
        debug { signingConfigs.findByName("release")?.let { signingConfig = it } }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    androidResources {
        noCompress += listOf("ptl", "pte", "json", "bin")
        // silero_ru.json и eyo_safe.txt в APK не нужны: приложение читает собранный из них stress.bin (задача stressBin)
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:<dir>_*:!CVS:!thumbs.db:!picasa.ini:!*~:!silero_ru.json:!eyo_safe.txt"
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        // перезапись эталона RuPathSnapshotTest: ./gradlew … -Druvoice.snapshot.write=true
        unitTests.all { t -> System.getProperty("ruvoice.snapshot.write")?.let { t.systemProperty("ruvoice.snapshot.write", it) } }
    }
    // libfbjni/libc++_shared есть и в pytorch_android_lite, и в executorch; из lite годятся обоим
    packaging { jniLibs.useLegacyPackaging = false; jniLibs.pickFirsts += listOf("lib/*/libfbjni.so", "lib/*/libc++_shared.so") }
}

// Словари ударений и «ё» одним бинарным файлом: mmap вместо разбора json при запуске процесса (StressBin)
val stressBin = tasks.register<StressBinTask>("stressBin") {
    json.set(file("src/main/assets/silero/silero_ru.json"))
    eyo.set(file("src/main/assets/eyo_safe.txt"))
    outDir.set(layout.buildDirectory.dir("generated/stressBin"))
}
androidComponents { onVariants { it.sources.assets?.addGeneratedSourceDirectory(stressBin, StressBinTask::outDir) } }

dependencies {
    // Рантайм RuOnix — только ONNX: модели Silero v5_6_ru через onnxruntime. PyTorch Lite, ExecuTorch
    // и soloader убраны вместе с их .ptl/.pte; нативных библиотек в APK больше нет, кроме самой ORT.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    // Espresso с проверками доступности (AccessibilityChecksTest)
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-accessibility:3.6.1")
}
