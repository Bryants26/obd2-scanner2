# OBD2 Scanner (Android)

A Bluetooth OBD2 scanner app for Android phones (built and sized for the Samsung Galaxy A17).
It reads check-engine trouble codes, explains them in plain English, rates how serious they are,
and looks across all codes for a likely common root cause.

## Features

- **Works with both adapter types**
  - Classic Bluetooth ELM327 adapters (the common $10–20 blue/black "OBDII" / "V-LINK" ones), paired in phone Settings
  - Bluetooth LE adapters (Vgate iCar Pro BLE, Veepeak BLE, OBDLink CX, and others), found with an in-app scan
- **Read codes:** stored, pending, and permanent (2010+) trouble codes
- **Analyze codes**
  - Plain-English description from an offline database of the most common generic codes
  - Severity rating: Low / Moderate / High / Critical (stop driving)
  - Likely causes and what to do next for each code
  - Pattern analysis across codes. Examples: both banks lean → a vacuum leak or MAF, not O2 sensors;
    misfire + coil code on the same cylinder → that coil; misfire + P0420 → fix the misfire first;
    several U-codes + low voltage → check the battery
- **Clear codes**, with a warning about emissions readiness
- **Freeze frame:** engine conditions at the moment the code was set
- **Emissions readiness monitors:** is the car ready for an OBD inspection?
- **Live data:** RPM, speed, coolant/oil temp, fuel trims, MAF, throttle, load, voltage, and more (°F/mph or °C/km/h)
- **VIN, protocol, and battery voltage**
- **Share report:** send a full text report by SMS, email, WhatsApp, and so on
- **Demo car mode:** try the app without a car or adapter
- **Log tab:** raw adapter traffic and a manual command box for advanced users

## Web version (no install)

Open **https://bryants26.github.io/obd2-scanner2/** in **Google Chrome** on your Android phone.

- Works with **Bluetooth LE** adapters (Vgate iCar Pro BLE, Veepeak OBDCheck BLE, OBDLink CX and similar).
  Don't pair a BLE adapter in phone Settings; tap **Connect Bluetooth LE adapter** and pick it from Chrome's list.
- Classic Bluetooth adapters (the paired, PIN 1234 kind) usually can't be reached from a web page. Use the Android app for those.
- Samsung Internet and iPhone browsers can't use Bluetooth adapters; the demo car still works there.
- In Chrome's ⋮ menu choose **Add to Home screen** to open it like an app.

The web version's files are in `docs/` and are published with GitHub Pages.

## Install the Android app

1. On your phone, open https://github.com/Bryants26/obd2-scanner2/releases/latest and download `OBD2-Scanner.apk`
   (the GitHub Action builds it automatically on every push to `main`).
2. Tap the downloaded file. Android will ask you to allow **Install unknown apps** for your browser or
   My Files. Allow it, then tap **Install**.
3. Open **OBD2 Scanner** and allow the **Nearby devices** (Bluetooth) permission.

## Using it in the car

1. Plug the adapter into the OBD2 port (under the dashboard, driver side) and turn the key to **ON**
   (or start the engine).
2. **Classic adapter:** pair it once in *Settings › Connections › Bluetooth* (PIN `1234` or `0000`).
   In the app choose **Bluetooth (paired)** and tap the adapter.
   **BLE adapter:** don't pair in Settings. Choose **Bluetooth LE**, tap **Scan**, and tap the adapter.
3. The app connects, detects the car's protocol, and reads and analyzes codes automatically.

## Project layout

```
core/   Pure Kotlin diagnostics engine (no Android): ELM327 protocol, multi-frame parsing,
        DTC decoding, code database, analysis, PIDs, readiness, simulator, report. Unit-tested.
app/    Android app (Jetpack Compose UI, Bluetooth Classic + BLE transports).
```

## Building it yourself

- Android Studio: open the folder and press Run.
- Command line (needs the Android SDK): `./gradlew :app:assembleRelease`
- Core tests only (no Android SDK needed): `SKIP_ANDROID=1 ./gradlew :core:test`

## Disclaimer

The diagnostic information is general guidance. Always have a qualified mechanic confirm before
making repairs. Clearing codes does not fix the underlying problem.
