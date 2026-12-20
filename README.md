<div align="center">

# ⌚ WP2 Sideloader

**Standalone Android sideloader & firmware updater for CMF Watch Pro 2 & Watch 3 Pro over Bluetooth (BLE) — no PC required.**

**Автономное Android-приложение для установки `.wp2app`, прошивок (OTA) и паков эмодзи на CMF Watch Pro 2 и Watch 3 Pro по Bluetooth (BLE) без компьютера.**

[![Release](https://img.shields.io/github/v/release/MrMontic/wp2-sideloader?style=for-the-badge&color=ff6b00)](https://github.com/MrMontic/wp2-sideloader/releases/latest)
[![Android](https://img.shields.io/badge/Android-12%2B%20(API%2031--36)-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://github.com/MrMontic/wp2-sideloader/releases/latest)
[![WP2 Apps](https://img.shields.io/badge/Apps%20%26%20Games-wp2--apps-111111?style=for-the-badge)](https://github.com/MrMontic/wp2-apps)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=for-the-badge)](LICENSE)

<h3>
  <a href="https://github.com/MrMontic/wp2-sideloader/releases/latest/download/WP2-Sideloader.apk">⬇️ Download WP2-Sideloader.apk (Direct)</a>
  &nbsp;·&nbsp;
  <a href="https://github.com/MrMontic/wp2-sideloader/releases">📦 All Releases</a>
  &nbsp;·&nbsp;
  <a href="https://github.com/MrMontic/wp2-apps">🎮 Apps & Games (wp2-apps)</a>
</h3>

</div>

---

## 🇷🇺 Русский

### Что умеет приложение
- **Установка `.wp2app` напрямую с телефона по BLE** — работает поверх уже существующего соединения с часами рядом с официальным **Nothing X** (перепривязывать часы не нужно).
- **Обновление прошивок по BLE (OTA `.bin`)** — поддержка образов `AOTA` для **Watch Pro 2** и **Watch 3 Pro** (`stub-v19`, **Cinder**, **figOS**, сток) с полной проверкой всех контрольных сумм, `ota.xml`, `TEMP.bin`, `AGPS` и модели платы до начала прошивки.
- **Сортировка порядка приложений без переустановки App Loader** — кнопка **«Порядок»** меняет порядок приложений перестановкой слотов (используя локальный кэш `.wp2app`), вообще не трогая слот App Loader (`0xFF`) и сохраняя твой кастомный лоадер.
- **Поддержка всех свежих фич SDK (декабрь 2026)** — **CMF Watch Pro 2 + Watch 3 Pro** (`0x90A9` DATA), **8 / 16 / 24 слота**, **App Loader до 128 КБ (`stub 11+`)**, автоматическое снятие `WP2W`-трейлера на старых stub, **figOS WASM** (`0xFB`) и установка/удаление **паков эмодзи (`.font`, `stub 15+`)** с перезагрузкой часов (`AT REBOOT`).
- **4 темы оформления на выбор** — переключаются мгновенно в настройках (`⚙`): **CMF / Nothing**, **Liquid Glass**, **Nothing Light** и **AMOLED Stealth**.
- **Автоподключение при запуске** — запоминает часы и автоматически подключается при входе в приложение.
- **Проверка целостности до отправки** — валидирует `WP2A`, `AOTA` и `.font` (заголовки, CRC-32, модель часов, лимит 128 КБ) перед отправкой по BLE.
- **Русский и английский интерфейс** + встроенная проверка обновлений с GitHub Releases.

### Требования
- **Телефон:** Android **12, 13, 14, 15 или 16+** (`minSdk 31`, `targetSdk 36`).
- **Часы:** **CMF Watch Pro 2** или **CMF Watch 3 Pro** (для установки `.wp2app` нужен патч + App Loader с [fmc.tools](https://fmc.tools); OTA-прошивки `.bin` можно шить и поверх стока).

### Как установить и пользоваться
1. Скачай **[WP2-Sideloader.apk](https://github.com/MrMontic/wp2-sideloader/releases/latest/download/WP2-Sideloader.apk)** и установи на Android (при запросе разреши установку из неизвестных источников).
2. Открой приложение и выдай разрешение на доступ к Bluetooth-устройствам поблизости.
3. Нажми **Подключить** — приложение найдёт твои CMF Watch Pro 2 (после этого будет подключаться автоматически при запуске).
4. Скачай любые игры и приложения (например из **[wp2-apps](https://github.com/MrMontic/wp2-apps)**), выбери `.wp2app` и нажми **Установить на часы**.

---

## 🇬🇧 English

### Features
- **Direct BLE `.wp2app` sideloading from Android** — works alongside the official **Nothing X** app without re-pairing your watch.
- **BLE Firmware OTA Updater (`.bin`)** — flash verified `AOTA` images (`stub-v19`, **Cinder**, **figOS**, Stock) to **Watch Pro 2** and **Watch 3 Pro**, with full pre-flight header/data/partition CRC-32, `ota.xml`, `TEMP.bin`, `AGPS`, and target board checks.
- **Loader-Free App Sorting** — reorder installed apps directly by swapping slots using the local `.wp2app` cache (**never reinstalls or overwrites your App Loader** in slot `0xFF`).
- **Full Dec 2026 SDK Support** — **Watch Pro 2 & Watch 3 Pro** (`0x90A9` DATA opcode), **8 / 16 / 24 slots**, **128 KB App Loader budget (`stub 11+`)**, `WP2W` trailer compatibility, **figOS WASM** (`0xFB`), and **Custom Emoji Packs (`.font`, `stub 15+`)** with one-tap `AT REBOOT`.
- **4 built-in themes** — switch live in Settings (`⚙`): **CMF / Nothing**, **Liquid Glass**, **Nothing Light**, and **AMOLED Stealth**.
- **Auto-connect on launch** — remembers your watch and connects automatically on startup.
- **Pre-flight integrity verification** — validates `WP2A`, `AOTA`, and `.font` files (CRCs, target model, stub requirements) before sending a single byte.
- **English & Russian UI** + built-in GitHub Releases update checker.

### Requirements
- **Phone:** Android **12 – 16+** (`minSdk 31`, `targetSdk 36`).
- **Watch:** **CMF Watch Pro 2** or **CMF Watch 3 Pro** (`.wp2app` sideloading requires patched firmware & App Loader from [fmc.tools](https://fmc.tools); `.bin` OTA firmware can be flashed directly).

### Quick Start
1. Download **[WP2-Sideloader.apk](https://github.com/MrMontic/wp2-sideloader/releases/latest/download/WP2-Sideloader.apk)** and install it on your Android device.
2. Open the app and grant **Nearby Devices (Bluetooth)** permission.
3. Tap **Connect** to attach to your paired CMF Watch Pro 2 (future launches auto-connect automatically).
4. Pick any `.wp2app` package (e.g. from **[wp2-apps](https://github.com/MrMontic/wp2-apps)**) and tap **Install to Watch**.

---

## 🛠️ Build from Source

Requires **JDK 17** and **Android SDK (API 36)**:

```bash
./gradlew testDebugUnitTest assembleRelease
```

The built APK will be located at `app/build/outputs/apk/release/app-release.apk`.

To sign with your own release keystore, set these environment variables before building:
`WP2_STORE_FILE`, `WP2_STORE_PASS`, `WP2_KEY_ALIAS`, `WP2_KEY_PASS`.

---

## ⚠️ Disclaimer
This is an unofficial community tool for the CMF Watch Pro 2 modding ecosystem ([fmc.tools](https://fmc.tools)). Not affiliated with Nothing Technology or CMF. Use at your own risk.
