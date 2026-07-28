# Bluetooth Low Energy Digital Credential Verification PoC

Android proof of concept for offline digital document verification over Bluetooth Low Energy (BLE).

This repository contains two standalone Android apps:

- `VerifierApp`: used by the verifier, for example a traffic police officer.
- `HolderApp`: used by the citizen or credential holder.

The demo models a DigiLocker-style driving licence sharing flow. The verifier requests selected fields, the holder reviews the request, and only approved data is shared over a local BLE connection.

## Features

- QR-based session bootstrap.
- Dynamic BLE GATT service per verification session.
- Field-level holder consent.
- AES-256-GCM encrypted request and response payloads.
- CBOR-like binary credential response encoding.
- Chunked BLE notifications for larger responses, including photo data.
- Keep-alive, timeout, cancel, and acknowledgement handling.
- Jetpack Compose UI for both apps.
- Android 12+ Bluetooth permission support.

## How It Works

1. The verifier selects licence fields to request.
2. `VerifierApp` creates a one-time session with a session UUID, token, key, and requested fields.
3. `VerifierApp` displays the session payload as a QR code.
4. `HolderApp` scans the QR code.
5. `HolderApp` starts advertising a BLE GATT service using the session UUID.
6. `VerifierApp` discovers the service and connects.
7. The verifier writes an auth token and encrypted field request.
8. The holder decrypts the request and shows a consent screen.
9. If allowed, selected credential data is encoded, encrypted, chunked, and sent by BLE notifications.
10. The verifier reassembles, decrypts, decodes, and displays the verified data.

## Tech Stack

- Kotlin
- Jetpack Compose
- Android BLE APIs
- ZXing QR generation/scanning
- AES-GCM crypto APIs
- Gradle Kotlin DSL
- Minimum SDK 24
- Compile SDK 35

## Project Structure

```text
.
+-- HolderApp/
|   +-- app/src/main/java/com/example/holderapp/
|       +-- ble/
|       +-- crypto/
|       +-- session/
|       +-- MainActivity.kt
+-- VerifierApp/
|   +-- app/src/main/java/com/example/verifierapp/
|       +-- ble/
|       +-- crypto/
|       +-- session/
|       +-- MainActivity.kt
+-- README.md
```

## Installation Guide
Follow these steps to install and run the project on two Android phones.

### 1. Clone The Repository

```powershell
git clone https://github.com/tussaarpriyadarshi/bluetooth_low_energy_project.git
cd bluetooth_low_energy_project
```

### 2. Open The Apps In Android Studio

This repository contains two separate Android projects. Open them one at a time:

- Open `HolderApp` in Android Studio to build the citizen app.
- Open `VerifierApp` in Android Studio to build the verifier app.

Allow Android Studio to sync Gradle after opening each project.

### 3. Build Debug APKs

Each app is an independent Gradle project.

Build `HolderApp`:

```powershell
cd HolderApp
.\gradlew.bat :app:assembleDebug
```

Build `VerifierApp`:

```powershell
cd VerifierApp
.\gradlew.bat :app:assembleDebug
```

Debug APKs are generated at:

```text
HolderApp/app/build/outputs/apk/debug/app-debug.apk
VerifierApp/app/build/outputs/apk/debug/app-debug.apk
```

### 4. Install APKs On Devices

Install `VerifierApp` on the verifier/officer phone:

```powershell
adb install -r VerifierApp/app/build/outputs/apk/debug/app-debug.apk
```

Install `HolderApp` on the citizen/holder phone:

```powershell
adb install -r HolderApp/app/build/outputs/apk/debug/app-debug.apk
```

You can also install directly from Android Studio by selecting the `app` run configuration inside each project and pressing Run.

### 5. Grant Required Permissions

On first launch, grant the requested Bluetooth permissions on both devices.

For `HolderApp`, also grant camera permission so it can scan the verifier QR code.

Make sure Bluetooth is turned on for both phones before starting a verification session.

### 6. Device Setup

- Use two physical Android devices with BLE support.
- Keep both phones close to each other during testing.
- Disable battery saver if BLE scanning or advertising stops unexpectedly.
- Use Android 8.0 or newer because the apps use minimum SDK 24.

## Running The Demo

1. Install `VerifierApp` on the verifier device.
2. Install `HolderApp` on the holder device.
3. Enable Bluetooth on both devices.
4. Open `VerifierApp` and select fields to request.
5. Tap `Generate QR Code`.
6. Open `HolderApp` and tap `Scan Verifier's QR Code`.
7. Scan the QR shown on the verifier device.
8. Review the requested fields on the holder device.
9. Tap `Allow` or `Deny`.
10. View the verification result in `VerifierApp`.

Physical Android devices are recommended because BLE central/peripheral behavior is not reliable in emulators.

## Permissions

`HolderApp` uses camera permission for QR scanning and Bluetooth permissions for BLE advertising, scanning, and connection handling.

`VerifierApp` uses Bluetooth scan/connect permissions to discover and connect to the holder device.

On Android 11 and below, legacy Bluetooth and location permissions are included for BLE compatibility.

## Security Notes

This is a prototype, not a production identity wallet implementation.

Current demo behavior:

- The verifier generates the session key.
- The session key is embedded in the QR payload.
- Request and response messages are encrypted with AES-256-GCM.
- Holder consent is required before data is sent.

Production improvements should include ISO 18013-5 style device engagement, ephemeral ECDH key agreement, authenticated verifier identity, signed credential data, hardware-backed keys, replay protection, and stronger architectural separation.

## Disclaimer

The apps currently use demo driving licence data for proof-of-concept verification. Do not use this project as-is for real identity verification or production credential exchange.


