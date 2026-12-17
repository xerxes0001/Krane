# Krane

**Your phone and PC, sharing one clipboard — and now files.**

Krane is a small monochrome app for Android and Windows. Pair a phone with a
PC using a short code, then send text and large files directly between them
through a relay you run yourself. No cloud drive, no third-party upload in
between.

Early build (0.2): text sync and chunked file transfer work end to end through
the self-hosted relay.

---

## Repository layout

```
krane/
├── README.md
├── .gitignore
├── docs/
│   ├── ARCHITECTURE.md        # components, data flow, design decisions
│   ├── PROTOCOL.md            # WebSocket message + binary frame spec
│   └── ROADMAP.md             # phases from 0.1 to 1.0
├── server/                    # Node.js relay (pairs devices, forwards text + file chunks)
│   ├── package.json
│   └── server.js
├── desktop/                   # Krane for Windows (WPF, .NET 11)
│   ├── Krane.Desktop.csproj
│   ├── app.manifest
│   ├── App.xaml
│   ├── App.xaml.cs
│   ├── MainWindow.xaml        # sidebar + pages
│   ├── MainWindow.xaml.cs     # page nav + clipboard + transfer UI wiring
│   ├── PairingWindow.xaml     # server address + pair code dialog
│   ├── PairingWindow.xaml.cs
│   └── Services/
│       ├── RelayClient.cs     # ClientWebSocket relay client (JSON + binary)
│       └── FileTransferService.cs
└── android/                   # Krane for Android (Jetpack Compose)
    ├── settings.gradle.kts
    ├── build.gradle.kts
    ├── gradle.properties
    ├── gradle/
    │   ├── libs.versions.toml
    │   └── wrapper/
    ├── gradlew, gradlew.bat
    └── app/
        ├── build.gradle.kts
        └── src/main/
            ├── AndroidManifest.xml
            ├── java/com/krane/app/
            │   ├── MainActivity.kt        # all screens + connect dialogs
            │   ├── RelayClient.kt         # OkHttp WebSocket client (JSON + binary)
            │   └── FileTransferManager.kt # stream send, MediaStore receive, progress
            └── res/                       # icons, theme, strings
```

## Quick start

### 1. Start the relay server

```powershell
cd server
npm install
npm start          # listens on 0.0.0.0:5210
```

Check it: open `http://localhost:5210/` in a browser.

### 2. Run the Windows app

```powershell
dotnet run --project desktop/Krane.Desktop.csproj
```

(Or run `desktop/bin/Debug/net11.0-windows/Krane.exe`.)

### 3. Build the Android app

Open `android/` in Android Studio, or from a terminal:

```powershell
cd android
.\gradlew.bat :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

### 4. Pair and send

1. Windows app → **Connect your phone** → a 6-character pair code is shown.
2. Android app → **Home** → **Connect your PC** → enter:
   - **Server:** `ws://<PC-LAN-IP>:5210` (emulator: `ws://10.0.2.2:5210`)
   - **Pair code:** the code shown on the PC
3. **Text:** type on either device and press **Send to phone** / **Send to PC**.
   The text arrives in the other device's editor **and** its system clipboard.
4. **Files:**
   - Windows → phone: open **Files**, drag files onto the drop zone or use
     **Choose files**. Files stream to the phone's `Downloads/Krane`.
   - Phone → PC: **Files** → **Choose files** → **Send N**. Files stream to
     `%USERPROFILE%\Downloads\Krane`.
   - Both sides show live progress under **Transfers**.

> The PC firewall must allow inbound TCP 5210 for a phone to reach the relay.

## How files move

- Files are streamed in **64 KiB chunks** over the same WebSocket connection
  as clipboard messages. Nothing is held in memory: each chunk is read, sent
  and written to disk before the next one.
- The receiver writes to a `.krane-part` temp file and renames it when the
  sender's `file-complete` arrives, so partial files never look finished.
- Advertised cap: 16 GiB per file (64-bit sizes everywhere).
- Android 10+: saves through MediaStore into `Downloads/Krane` (no permissions).
  Android 8–9: saves to the app's external Downloads folder
  (`Android/data/com.krane.app/files/Download/Krane`).
- Nothing is uploaded to Google Drive or any third party — bytes only pass
  through the relay you run.

## Current status

| Area | Windows | Android |
| --- | --- | --- |
| Local clipboard copy / paste / clear | works | works |
| Pair + connect via relay | works | works |
| Send text to paired device | works | works |
| Auto-receive into clipboard | works | works |
| Send files (picker / drag-and-drop) | works | works |
| Receive files into `Downloads/Krane` | works | works |
| Transfer progress list | works | works |
| Pause / resume interrupted transfers | planned | planned |
| Auto clipboard watching (no button) | planned | planned |
| Google sign-in / accounts | placeholder | placeholder |
| Friends / linked accounts | placeholder | placeholder |
| Screenshots page | placeholder | placeholder |

## Security note

Build 0.2 is a pairing prototype, not a security product yet. The relay sees
clipboard text and file bytes in transit (plaintext `ws://`), and the pair
code is the only secret. Use it on a trusted network. TLS (`wss://`), account
auth and end-to-end encryption are scheduled in
[docs/ROADMAP.md](docs/ROADMAP.md) Phase 3.

## Toolchain verified with

- .NET SDK 11.0.101 (WPF, `net11.0-windows`)
- Node.js 26 (relay: `ws` 8.x)
- Gradle 9.6.0, AGP 9.5.3, Kotlin 2.2.10, Compose BOM 2026.02.01, compileSdk 37
- Android SDK with platforms `android-35` and `android-37.0`
