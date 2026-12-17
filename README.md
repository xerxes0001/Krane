# Krane

**Your phone and PC, sharing one clipboard.**

Krane is a small monochrome app for Android and Windows. Pair a phone with a
PC using a short code, then send text between them. Files, screenshots and
linked friends are on the roadmap.

Early build (0.1): text sync works end to end through a self-hosted relay
server.

---

## Repository layout

```
krane/
├── README.md
├── .gitignore
├── docs/
│   ├── ARCHITECTURE.md        # components, data flow, design decisions
│   ├── PROTOCOL.md            # WebSocket message spec
│   └── ROADMAP.md             # phases from 0.1 to 1.0
├── server/                    # Node.js relay (pairs devices, forwards text)
│   ├── package.json
│   └── server.js
├── desktop/                   # Krane for Windows (WPF, .NET 11)
│   ├── Krane.Desktop.csproj
│   ├── app.manifest
│   ├── App.xaml
│   ├── App.xaml.cs
│   ├── MainWindow.xaml        # sidebar + pages
│   ├── MainWindow.xaml.cs     # page nav + clipboard + relay wiring
│   ├── PairingWindow.xaml     # server address + pair code dialog
│   ├── PairingWindow.xaml.cs
│   └── Services/
│       └── RelayClient.cs     # ClientWebSocket relay client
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
            │   ├── MainActivity.kt   # all screens + connect dialogs
            │   └── RelayClient.kt    # OkHttp WebSocket client
            └── res/                  # icons, theme, strings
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

### 4. Pair and send text

1. Windows app → **Connect your phone** → a 6-character pair code is shown.
2. Android app → **Home** → **Connect your PC** → enter:
   - **Server:** `ws://<PC-LAN-IP>:5210` (emulator: `ws://10.0.2.2:5210`)
   - **Pair code:** the code shown on the PC
3. Type text on either device and press **Send to phone** / **Send to PC**.
   The text arrives in the other device's editor **and** its system clipboard.

> The PC firewall must allow inbound TCP 5210 for a phone to reach the relay.

## Current status

| Area | Windows | Android |
| --- | --- | --- |
| Local clipboard copy / paste / clear | works | works |
| Pair + connect via relay | works | works |
| Send text to paired device | works | works |
| Auto-receive into clipboard | works | works |
| Auto clipboard watching (no button) | planned | planned |
| Google sign-in / accounts | placeholder | placeholder |
| Friends / linked accounts | placeholder | placeholder |
| File transfer / screenshots | placeholder | placeholder |

## Security note

Build 0.1 is a pairing prototype, not a security product yet. The relay sees
clipboard text in plaintext and the pair code is the only secret. Use it on
a trusted network. TLS (`wss`), account auth and end-to-end encryption are
scheduled in [docs/ROADMAP.md](docs/ROADMAP.md) Phase 3.

## Toolchain verified with

- .NET SDK 11.0.101 (WPF, `net11.0-windows`)
- Node.js 26 (relay: `ws` 8.x)
- Gradle 9.6.0, AGP 9.5.3, Kotlin 2.2.10, Compose BOM 2026.02.01, compileSdk 37
- Android SDK with platforms `android-35` and `android-37.0`
