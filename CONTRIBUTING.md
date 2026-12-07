# Руководство по участию (Contributing)

Спасибо за интерес к **Cowball 27**! Ниже описаны основные правила работы с кодом этого репозитория.

## 🔄 Синхронизация парных файлов

Проект поддерживает одновременную сборку через Android Gradle и Capacitor CI-пайплайн, поэтому при правках важно держать в синхронизации следующие пары файлов:

1. **Web-интерфейс и ассеты**:
   - `app/src/main/assets/www/index.html` ↔ `www/index.html`
   - `app/src/main/assets/www/assets/*` ↔ `www/assets/*`
2. **Нативный Android-хост**:
   - `app/src/main/java/com/example/MainActivity.kt` ↔ `android_src/MainActivity.kt`

## ✅ Перед отправкой Pull Request

- Убедитесь, что проект собирается без ошибок (`./gradlew assembleDebug`).
- Проверьте, что в коде, конфигах и скриншотах **нет** ваших API-ключей (`.env` и `local.properties` не должны попадать в коммиты).
- Проверьте корректность работы как **Простого режима** (`body:not(.dev-mode)`), так и **Режима разработчика** (`body.dev-mode`).
- Опишите внесённые изменения по шаблону Pull Request.
