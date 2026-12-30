# SoF — прямая (serverless) связь между Android и Windows

[![build](https://github.com/zigorminsk-debug/SoF/actions/workflows/build.yml/badge.svg)](https://github.com/zigorminsk-debug/SoF/actions/workflows/build.yml)
[![latest build](https://img.shields.io/github/v/release/zigorminsk-debug/SoF?label=build&sort=semver)](https://github.com/zigorminsk-debug/SoF/releases)
[![protocol](https://img.shields.io/badge/protocol-SoF%2F1-2E9E7E)](docs/PROTOCOL.md)

**SoF** — мессенджер и телефон для Android + Windows, который работает **без собственных серверов**:
переписка, файлы и голосовые звонки идут напрямую между устройствами, а для «поднятия канала»
используется только Google Push (FCM) как побудка — плюс LAN-обнаружение и релей через уже
подключённых абонентов.

```
   ┌──────────────┐   LAN / прямой TCP+UDP / релей через пира   ┌──────────────┐
   │ SoF Android  │◀────────────────────────────────────────────▶│ SoF Windows  │
   └──────┬───────┘        E2E-шифр (P-256 ECDH + AES-256-GCM)   └──────┬───────┘
          │                                                            │
          └──────────── FCM push («стук») только для побудки ──────────┘
                        (содержимое переписки — не в пуше)
```

## Как это проверить на двух устройствах за 2 минуты

1. Установите APK на Android и распакуйте zip на Windows (или два Android-устройства).
2. На обоих: «Мой номер» → «Копировать карточку» → передайте карточку друг другу любым
   способом (Telegram, почта, флешка) и вставьте её в «＋ Контакт».
3. Соедините устройства в одну Wi-Fi сеть. В течение 5–10 секунд в списке контактов
   появится «на связи (LAN, RTT …)».
4. Напишите сообщение, отправьте файл, нажмите «Звонок».
5. Сверьте «Код безопасности» (12 цифр) — они должны совпасть на обоих устройствах.

Если устройства в разных сетях: настройте Google Push ([docs/SETUP_PUSH.md](docs/SETUP_PUSH.md))
или используйте релей — любой третий онлайн-абонент SoF перешлёт зашифрованный конверт
(store-and-forward, читать он его не может).

## Что уже реализовано в этой ветке

| Возможность | Android | Windows |
|---|---|---|
| Внутренний постоянный номер (`SOF-XXXX-XXXX-XXXX`) из публичного ключа | ✅ | ✅ |
| Карточка-приглашение (номер + ключ + точка входа) для передачи контакта | ✅ | ✅ |
| Переписка с E2E-шифрованием (эфемерный ECDH + AES-256-GCM, прямые сессии) | ✅ | ✅ |
| Переписка через «почтовый ящик» (статический ECDH) при отсутствии прямой сессии | ✅ | ✅ |
| Передача файлов (чанки, возобновление, SHA-256 контроль) | ✅ | ✅ |
| Голосовые звонки (UDP, ADPCM 16 кГц, шифрование медиа, jitter-buffer) | ✅ | ✅ |
| Автовыбор оптимального канала (LAN → прямой → релей), замер RTT, failover | ✅ | ✅ |
| Google Push: приём (FCM) / побудка | ✅ приём | только отправка (ограничение платформы) |
| Детерминированный инициатор соединения (без «двойных» сессий) | ✅ | ✅ |
| Релей/пересылка через онлайн-пира (store-and-forward) | ✅ | ✅ |
| Сборка с номером на каждый успешный билд + GitHub Release | ✅ | ✅ |

Ограничения и план развития — в [docs/ROADMAP.md](docs/ROADMAP.md). Честный разбор модели
угроз — в [docs/SECURITY.md](docs/SECURITY.md).

## Документация

* [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — как устроено, почему нет серверов.
* [docs/PROTOCOL.md](docs/PROTOCOL.md) — спецификация протокола SoF/1 (кадры, рукопожатие, крипто).
* [docs/BUILD.md](docs/BUILD.md) — сборка локально и через GitHub Actions, нумерация сборок.
* [docs/SETUP_PUSH.md](docs/SETUP_PUSH.md) — как включить Google Push (свой Firebase-проект, 5 минут).
* [docs/SECURITY.md](docs/SECURITY.md) — модель угроз и честные ограничения.
* [docs/ROADMAP.md](docs/ROADMAP.md) — что дальше.
* [docs/BUILDS.md](docs/BUILDS.md) — журнал сборок (обновляется CI).

## Быстрый старт (Android)

1. Скачайте APK из раздела **Releases** (`SoF-android-debug-build-N.apk`).
2. Разрешите установку из неизвестных источников, установите.
3. Откройте «Мой номер» → «Поделиться карточкой» и передайте карточку собеседнику
   (любым способом: мессенджер, QR-сканер, файл).
4. Собеседник вставляет карточку в «Добавить контакт».
5. Оба устройства в одной Wi-Fi сети — связь установится сама. Вне LAN нужен хотя бы
   один «проброс» (FCM-побудка + прямой адрес, см. [docs/SETUP_PUSH.md](docs/SETUP_PUSH.md))
   либо релей через онлайн-пира.

## Быстрый старт (Windows)

1. Скачайте `SoF-windows-build-N.zip` из **Releases**, распакуйте, запустите `SoF.Windows.exe`.
2. «Мой номер» → скопируйте карточку и передайте её на Android/Windows.
3. Дальше — как на Android.

## Сборка

```bash
# Android (нужен JDK 17 + Android SDK 34)
cd android && gradle :app:assembleDebug

# Windows (Windows 10/11 + .NET 8 SDK)
dotnet build windows/SoF.Windows/SoF.Windows.csproj -c Release
```

CI собирает оба приложения на каждый push, прогоняет одни и те же golden-векторы протокола
на Kotlin и C#, присваивает успешной сборке номер (`1.0.<run_number>`) и публикует Release
`build-<номер>` с APK, Windows-сборкой и `build-info.json` — см. [docs/BUILD.md](docs/BUILD.md)
и журнал [docs/BUILDS.md](docs/BUILDS.md).

Текущее состояние CI: обе платформы собираются, тесты протокола проходят,
последний успешный релиз — [build-9](https://github.com/zigorminsk-debug/SoF/releases/tag/build-9).

## Лицензия

Код — MIT (см. `LICENSE`). Проект экспериментальный: не используйте его для
критичной связи, пока не прочитаете [docs/SECURITY.md](docs/SECURITY.md).
