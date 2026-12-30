# Сборка и нумерация версий

## GitHub Actions (основной путь)

Workflow: [`.github/workflows/build.yml`](../.github/workflows/build.yml). Запускается на
каждый push и вручную (`workflow_dispatch`).

```
prepare ─┬─ android  (ubuntu-latest, JDK 17, Gradle 8.9, SDK 34) ─┐
         └─ windows  (windows-latest, .NET 8, WPF + xunit)        ├─▶ release (тег build-N)
                                                                  └─▶ stamp (version.json)
```

* **Номер сборки** = `github.run_number`; версия = `1.0.<номер>`.
* Номер проставляется в `versionName`/`versionCode` Android и в `Version`/`FileVersion`
  Windows-сборки, попадает в имена артефактов и в тег релиза `build-<номер>`.
* Релиз создаётся **только если обе платформы собрались и тесты прошли**; в релиз
  прикладываются `SoF-android-debug-build-N.apk` и `SoF-windows-build-N.zip` плюс
  `build-info.json`.
* После успешного релиза job `stamp` обновляет `version.json` и `docs/BUILDS.md`
  (коммит с `[skip ci]`, чтобы не зацикливать сборку).
* Любая ошибка компиляции/тестов валит job → релиз не создаётся, номер «не тратится»
  на сломанную сборку.

Права workflow: `contents: write` (нужно для релиза и коммита версии).

Артефакты текущего запуска доступны и как обычные artifacts (`android-apk`, `windows-zip`),
даже если релиз не создавался.

## Локальная сборка

### Android

```bash
export ANDROID_HOME=$HOME/Android/Sdk     # SDK 34 + build-tools 34
cd android
gradle :app:assembleDebug -PbuildNumber=123     # APK: app/build/outputs/apk/debug/
gradle :app:testDebugUnitTest
```

`gradle` можно заменить на `./gradlew` после `gradle wrapper` (обёртка не хранится в репозитории,
CI ставит Gradle сам через `gradle/actions/setup-gradle`).

### Windows

```powershell
dotnet test windows/SoF.Core.Tests/SoF.Core.Tests.csproj -c Release
dotnet publish windows/SoF.Windows/SoF.Windows.csproj -c Release -r win-x64 `
  --self-contained true -p:PublishSingleFile=true -p:Version=1.0.123 -o publish
```

Готовый `publish/SoF.Windows.exe` — самодостаточный (не требует установленного .NET).

### Тесты протокола

`shared/vectors.json` — golden-векторы для номера, Crockford Base32, HKDF, кода безопасности
и ADPCM. Генерируются `python3 tools/gen_vectors.py`. Оба набора тестов
(`android/.../core/VectorTest.kt` и `windows/SoF.Core.Tests/VectorTests.cs`) обязаны совпасть —
это гарантия совместимости Android ↔ Windows на уровне провода.
