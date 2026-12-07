<div align="center">
  <img src="app/src/main/assets/www/assets/hero_cowball.jpg" alt="Cowball 27 — 3D Football Arena" width="100%" style="border-radius: 18px;" />

  <br />
  <br />

  <h1>⚽ COWBALL 27 — Android Game Hub</h1>

  <p>
    <strong>Нативный Android-лончер, движок оптимизации 60–120 FPS (WebGL2) и встроенная мультифайловая IDE с AI-отладчиком для Cowball 3D.</strong>
  </p>

  <p>
    <a href="https://github.com/toniov2/cowball"><img src="https://img.shields.io/badge/Game-Cowball%203D-3DDC84?style=for-the-badge&logo=android&logoColor=032613" alt="Cowball 3D" /></a>
    <img src="https://img.shields.io/badge/Android-7.0%2B%20(API%2024--36)-1B202B?style=for-the-badge&logo=android&logoColor=3DDC84" alt="Android API 24-36" />
    <img src="https://img.shields.io/badge/Design-Android%2017%20Expressive-6AB7FF?style=for-the-badge&logo=materialdesign&logoColor=03233E" alt="Material 3 Expressive" />
    <img src="https://img.shields.io/badge/Engine-Kotlin%20%2B%20WebGL2-C49BFF?style=for-the-badge&logo=kotlin&logoColor=290E4F" alt="Kotlin + WebGL2" />
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-FFD573?style=for-the-badge" alt="MIT License" /></a>
  </p>

  <p>
    <a href="#-возможности">Возможности</a> •
    <a href="#-режимы-работы">Режимы работы</a> •
    <a href="#-архитектура">Архитектура</a> •
    <a href="#-сборка-и-запуск">Сборка и запуск</a> •
    <a href="CHANGELOG.md">История изменений</a> •
    <a href="CONTRIBUTING.md">Участие</a>
  </p>
</div>

---

## ✨ О проекте

**Cowball 27** превращает веб-игру [Cowball](https://toniov2.github.io/cowball/) в полноценное нативное Android-приложение с интерфейсом в стиле **Android 17 (Material 3 Expressive)**.  
По умолчанию приложение запускается в **простом режиме для игрока** — без лишних технических кнопок, с мгновенным входом на арену и плавной графикой. Для авторов и моддеров в настройках предусмотрен **Режим разработчика**, открывающий локальные слоты сборок, редактор кода и мультифайловый AI-агент для анализа и исправления ошибок проекта.

---

## 🚀 Возможности

### 🎮 Для игроков (по умолчанию)
* **Android 17 / Material 3 Expressive UI**: матовые полупрозрачные панели, объёмные карточки с тональными поверхностями, пружинные микроанимации и 5 акцентных тем (*Зелёный, Синий, Фиолет, Коралл, Янтарь*).
* **Повышение производительности (60–120 FPS)**: автоподбор максимальной герцовки экрана (`preferredDisplayModeId`), аппаратный рендеринг WebGL2, анизотропная фильтрация текстур (`1x / 4x / 8x AF`) и адаптивное разрешение (**Auto-DPR**).
* **Мгновенная загрузка и офлайн-режим**: встроенный кэш-прокси (**Cache-First**) сохраняет скрипты, `.glb`/`.wasm` модели, шейдеры и текстуры прямо на диск устройства.
* **Цветокоррекция арены на лету**: режимы *Стандарт*, *Яркая*, *Кибер (eSport)*, *HDR+* и *Ночь*, а также опциональная виньетка.
* **Управление и отклик**: поддержка Bluetooth/USB-геймпадов с встроенным тестером стиков и кнопок, настраиваемая тактильная виброотдача и защита от случайного выхода жестом «Назад».
* **Плавающая капсула паузы (Game Booster)**: отображает живой FPS, температуру батареи и время матча, позволяет делать скриншоты с телеметрией и быстро переключать фильтры без перезапуска.

### 🛠️ Для разработчиков (`Режим разработчика`)
* **Слоты локальных сборок (`A / B / C`)**: загрузка собственных `.zip` архивов, переименование, заметки и экспорт обратно в `.zip`.
* **Прямая загрузка репозитория с GitHub**: скачивание исходников `toniov2/cowball` (или любого другого `owner/repo`) напрямую в слот с просмотром структуры файлов.
* **Мультифайловая встроенная IDE**: редактирование `.ts`, `.js`, `.html`, `.css`, `.json`, `.glsl`, поиск по всему проекту, панель быстрых символов, Undo/Redo и автоматические резервные копии в `_backups/`.
* **AI-Агент и Авторемонт**:
  * Анализ **всех файлов проекта**, а не только `index.html`, с отображением шагов в реальном времени и возможностью задавать вопросы в чате.
  * Перехватчик `window.onerror`, `unhandledrejection`, `console.error` и ошибок компиляции WebGL-шейдеров с мгновенным баннером «Починить через AI».
  * Поддержка провайдеров **Google Gemini API**, **OpenAI**, **OpenRouter** и любых OpenAI-совместимых Custom Endpoint с динамической загрузкой списка моделей.
* **Live Console & GPU Диагностика**: инъекция JS прямо в запущенную игру (`live eval`), спарклайн FPS, метрика **1% Low FPS** и проверка WebGL2-контекста.

---

## 🎛️ Режимы работы

| Функция | Простой режим (по умолчанию) | Режим разработчика (`Настройки → 🛠️`) |
| :--- | :---: | :---: |
| Главная карточка **COWBALL 3D** и кнопка **▶ Играть** | ✅ | ✅ |
| Профили графики (*Экономия / Баланс / Максимум*) | ✅ | ✅ |
| Фильтры картинки, виньетка, звук, геймпад, акцентные цвета | ✅ | ✅ |
| Галерея скриншотов матча и пауза поверх игры | ✅ | ✅ |
| Локальные слоты `A / B / C`, импорт и экспорт ZIP | — | ✅ |
| Мультифайловая IDE, поиск по проекту и Live Eval консоль | — | ✅ |
| AI-Агент (Gemini / OpenAI / OpenRouter) и кнопка **🛠️ Фикс** | — | ✅ |
| Профи-настройки: `DPR Override`, `Aniso AF`, `Auto-DPR`, `1% Low` | — | ✅ |

---

## 🧩 Архитектура

Приложение построено по схеме **Dual-WebView** под управлением нативного Kotlin-хоста с `WebViewAssetLoader`:

```mermaid
flowchart LR
    UI["Hub WebView<br/>(Android 17 M3 Expressive UI + IDE)"] <-->|CowballNative JS Bridge| Host["MainActivity.kt<br/>(Native Kotlin Host)"]
    Host -->|WebViewAssetLoader<br/>appassets.androidplatform.net| Storage["Локальные слоты, Кэш Official<br/>и Скриншоты"]
    Host <-->|CowballGameBridge<br/>FPS / Logs / Shaders| Game["Game WebView<br/>(WebGL2 + Touch/Gamepad)"]
    Host --- HUD["Нативная капсула Game Booster<br/>и Crash Banner поверх игры"]
    UI -->|HTTPS| AI["Gemini / OpenAI / OpenRouter<br/>& GitHub API"]
```

### Структура репозитория

```text
├── .github/
│   ├── ISSUE_TEMPLATE/        # Шаблоны баг-репортов и идей
│   └── workflows/
│       └── build-apk.yml      # Автоматическая сборка Debug APK в GitHub Actions
├── app/
│   ├── build.gradle.kts       # Конфигурация Android-модуля (SDK 24–36, Secrets, Kotlin)
│   └── src/main/
│       ├── assets/www/        # Основной UI хаба (index.html, шрифты, hero-арт)
│       ├── java/com/example/  # Нативный хост MainActivity.kt (Dual-WebView, AI, ZIP, HUD)
│       └── res/               # Адаптивные иконки, локальные шрифты (font-util) и ресурсы
├── android_src/               # Зеркало нативных исходников для Capacitor-пайплайна CI
├── www/                       # Web-ассеты, синхронизированные с app/src/main/assets/www
├── CHANGELOG.md               # Журнал релизов и изменений
├── CONTRIBUTING.md            # Руководство по разработке и контрибуции
├── SECURITY.md                # Политика безопасности и работа с API-ключами
└── LICENSE                    # Лицензия MIT
```

---

## 🔧 Сборка и запуск

### Вариант 1: Готовый APK через GitHub Actions
1. Откройте вкладку **Actions** в репозитории GitHub.
2. Запустите или откройте последний успешный workflow **Build Cowball 27 Android APK**.
3. Скачайте готовый артефакт **`Cowball-GameHub.apk`**.

### Вариант 2: Локальная сборка через Gradle
Требуются **JDK 17+** и **Android SDK 36**.

```bash
git clone https://github.com/toniov2/cowball.git
cd cowball
./gradlew assembleDebug
```

Готовый APK появится в `app/build/outputs/apk/debug/app-debug.apk`.

### Вариант 3: Сборка через Capacitor 6 CLI
```bash
npm install
npx cap sync android
```

### 🔑 Настройка AI API-ключа (опционально)
Для работы встроенного AI-отладчика в режиме разработчика можно:
* Указать ключ прямо в приложении на вкладке **`AI API`** (ключ хранится локально на устройстве).
* Либо задать `GEMINI_API_KEY` в локальном `.env` файле (см. [`.env.example`](.env.example)) или через **Secrets** в AI Studio — **никогда не коммитьте реальные ключи в репозиторий**.

---

## 🤝 Участие в разработке

Будем рады идеям, баг-репортам и Pull Request’ам! Перед отправкой изменений ознакомьтесь с [`CONTRIBUTING.md`](CONTRIBUTING.md) и используйте готовые шаблоны в [Issues](../../issues/new/choose).

## 📄 Лицензия

Проект распространяется под лицензией **MIT** — подробности в файле [`LICENSE`](LICENSE).
