# YT Dub Voxtral (Android APK via GitHub Actions)

Готовий Android-проєкт (Kotlin + WebView) для перекладу субтитрів YouTube через OpenRouter та озвучки **Voxtral Mini TTS 3.1** (`mp3`, `voice_3150`, без невалідного `speed`).

## Як зібрати `.apk` без Android Studio

1. Створи новий репозиторій на GitHub (можна приватний).
2. Завантаж усі файли з цього архіву в корінь репозиторію (обов'язково включно з прихованою папкою `.github/workflows/build.yml`).
3. Відкрий вкладку **Actions** → вибери **Build Android APK** (запуститься автоматично або натисни **Run workflow**).
4. Після завершення (2–3 хв) скачай артефакт **`ytdub-voxtral-debug-apk`** (`app-debug.apk`) і встанови на телефон.

## Налаштування на телефоні

- Натисни **⚙** у верхній панелі.
- Введи свій **OpenRouter API Key** (`sk-or-v1-...`).
- Перевір модель перекладу (`google/gemini-3.5-flash-lite`), TTS (`mistralai/voxtral-mini-tts-3-1`), голос (`voice_3150`) і мову (`uk`).
- Відкрий відео на YouTube (або поділися посиланням із додатку YouTube прямо в **YT Dub Voxtral**) та натисни **DUB OFF → DUB ON**.
