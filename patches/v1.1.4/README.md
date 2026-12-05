# Перенос RuVoice 1.1.4 → RuOnix

Что в 1.1.4 нового и что из этого берём. Проверено `git apply --check` на рабочем
дереве ruonix (база — v1.1.3, локальные правки форка не тронуты).

## Шаги

1. **Код и строки** (применяется чисто, проверено):

   ```
   git apply --whitespace=nowarn patches/v1.1.4/code-and-strings.patch
   ```

   Внутри: `Dicts.kt`, `Prefs.kt`, `SileroTtsService.kt`, `text/HardE.kt`,
   `text/Layers.kt`, `text/Normalizer.kt`, `text/Rules.kt`, `text/Stress.kt`,
   `res/layout/fragment_voice.xml`, `values*/strings.xml`, тесты, `ru_snapshot.txt`.

2. **Одна строка вручную** — `SettingsPages.kt` (единственный файл, где патч
   конфликтует с правками форка). Найти:

   ```
   v.rateSlider(R.id.rate, R.id.rateValue, prefs.rate, getString(R.string.quote_rate))
   ```

   Заменить на:

   ```
   v.rateSlider(R.id.rate, R.id.rateValue, prefs.rate, getString(R.string.quote_rate), to = SileroTtsService.SR_MAX_RATE)
   ```

3. **Словари** (данные, локальных правок в них нет — берём файлы версии целиком):

   ```
   git checkout v1.1.4 -- \
     app/src/main/assets/dicts/stress/Системный.txt \
     app/src/main/assets/dicts/replace/Системный.txt \
     app/src/main/assets/eyo_safe.txt \
     app/src/main/assets/hard_e.txt
   ```

4. **silero_ru.json — только словарные части** (файл форка свой: 5 штатных голосов,
   свой `bases`; целиком копировать нельзя):

   ```
   python patches/v1.1.4/merge_silero_ru.py           # посмотреть
   python patches/v1.1.4/merge_silero_ru.py --apply   # записать
   ```

5. Версия: `versionCode`/`versionName` в `app/build.gradle.kts` — свои, апстримные
   (10104 / 1.1.4) не брать.

## Что берём и почему

| Что | Файлы | Зачем |
|---|---|---|
| Растяжка гласной через дефис (`stretch`) | `text/Normalizer.kt`, `text/Rules.kt`, strings | «Бра-а-а-а-т» → «браааат»: с дефисами модель читает по слогам. Работает и на укр./бел. слоях |
| Двойное «кк» → «к» (`double_k`) | `text/Stress.kt` (forModel), `text/Rules.kt`, `text/Layers.kt` (Be unsupported), strings | «Пиноккио» читалось «піноккіо»/«пк» |
| Темп до ×6 | `Prefs.kt`, `SileroTtsService.kt`, `SettingsPages.kt`, `fragment_voice.xml`, strings | книгам потолок ×3 → ×6 (Sonic, без искажения высоты) |
| Битый байт в UTF-8 словаре | `Dicts.kt` | один испорченный байт больше не превращает весь список в кракозябры |
| Ударение в каждой части дефисного слова | `text/Stress.kt` (cased) | «адд+ис-аб+еба» — вторая часть больше не теряет «+» |
| `_кеша = кэша` только строчными | `text/HardE.kt` (+ данные) | «Кеша» с заглавной — имя, мягко |
| Аудит словарей 12.2026 | `dicts/stress`, `dicts/replace`, `eyo_safe`, `hard_e`, `silero_ru.json` | +3444/-3886 строк ударений, +2375/-249 замен, +324/-620 «ё», 4 слова с «_» |

## Что проверить на своём рантайме

- **`double_k`** — правка сделана под `v5_5` (PyTorch). У нас ONNX `v5_6_ru` и паки
  `v5_5`/`v5_cis_*`: послушать «Пиноккио», «Никки» на aidar (штатный, v5_6) и на
  голосе из `ru_voices` — если v5_6 уже читает «кк» нормально, правило всё равно
  безвредно, но убедиться, что не «пінокіо».
- **Темп ×6** — Sonic тот же, но проверить на телефоне: на ×6 качество предсказуемо
  хуже, чем на ×3; для книг это осознанный компромисс апстрима.
- **`ru_snapshot.txt`** — золотой снимок нормализации: после переноса прогнать
  `gradlew test`, у нас изменён `text/Marks.kt`, снимок может потребовать правки.
- **`stretch` и профили** — правило включено по умолчанию (в `DEFAULT_OFF` его нет),
  в UI появляется само из `Rules.KEYS`; секция — «Разбиение» (после `punct`).

## Что не берём

- `app/build.gradle.kts` — версия апстрима.
- `tools/*` (в т.ч. новый `gram_homo_fix.py`) — генераторы словарей апстрима; полезны
  как референс для нашей словарной работы, в сборку не входят.
- APK-сборки и «Паки голосов» 1.1.4 — у нас свой ONNX-рантайм и свой сервер раздачи.
