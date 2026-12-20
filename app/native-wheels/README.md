# Нативные зависимости Android

Gradle выбирает список файлов по ABI. Обычная сборка использует `arm64-v8a.txt` и Python 3.12. Пути в списках отсчитываются от каталога `app/`. Общие зависимости устанавливаются из `app/build.gradle.kts`.

Для экспериментальной сборки используется `-PaiLampAbi=armeabi-v7a`, Python 3.11 и отдельный каталог `app/build-armv7`. Идентификатор приложения `com.ailamp.app.armv7test` позволяет установить его рядом с обычным AI‑Lamp. Порты по умолчанию для тестового приложения — 8767 (WebUI) и 18792 (health).

```bash
./gradlew :app:checkAndroidNativeInputs -PaiLampAbi=armeabi-v7a
CHAQUOPY_BUILD_PYTHON=/path/to/python3.11 ./gradlew :app:assembleDebug -PaiLampAbi=armeabi-v7a
```

Первую команду можно выполнить до установки Python 3.11. Она перечисляет недостающие файлы. Список ARMv7 фиксирует ожидаемые имена колёс. Если готовое совместимое колесо использует другой корректный тег, укажите его фактическое имя в списке. Версии пакетов общие с ARM64.

Для полной сборки нужны также `src/main/assets/sqlite-vec/armeabi-v7a/vec0.so` и `libsqlite_rsync.so` с `libsoftether.so` в `src/main/jniLibs/armeabi-v7a/`. Скрипт `scripts/build_android_sqlite_rsync.sh` принимает ABI первым аргументом. Скрипт `scripts/build_softether_native.sh` принимает ABI четвёртым аргументом и использует библиотеки из APK Chaquopy для выбранной архитектуры. Подойдёт минимальный APK Chaquopy с Python 3.11 и ARMv7.
