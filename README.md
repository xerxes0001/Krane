# Krane

**Your phone and PC, sharing one clipboard — and files with people you link.**

Krane is a small monochrome app for Android and Windows. Pair a phone with a
PC using a short code, or link a friend with a friend code, then send text and
large files directly between them through a relay you run yourself. No cloud
drive, no third-party upload in between.

Early build (0.2): text sync, chunked file transfer and linked friends work
end to end through the self-hosted relay.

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
├── server/                    # Node.js relay (rooms, accounts, friends, file chunks)
│   ├── package.json
│   ├── server.js
│   └── data/                  # accounts.json (created at runtime, git-ignored)
├── desktop/                   # Krane for Windows (WPF, .NET 11)
│   ├── Krane.Desktop.csproj
│   ├── app.manifest
│   ├── App.xaml
│   ├── App.xaml.cs
│   ├── MainWindow.xaml        # sidebar + pages
│   ├── MainWindow.xaml.cs     # page nav + clipboard + friends + transfer UI
│   ├── PairingWindow.xaml     # server address + pair code dialog
│   ├── PairingWindow.xaml.cs
│   └── Services/
│       ├── RelayClient.cs     # ClientWebSocket relay client (JSON + binary)
│       ├── FileTransferService.cs
│       └── AccountStore.cs    # local Krane account (%APPDATA%\Krane\account.json)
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
            │   ├── FileTransferManager.kt # stream send, MediaStore receive, progress
            │   └── AccountStore.kt        # local Krane account (SharedPreferences)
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

### 4. Pair a phone with your PC

1. Windows app → **Connect your phone** → a 6-character pair code is shown.
2. Android app → **Home** → **Connect your PC** → enter:
   - **Server:** `ws://<PC-LAN-IP>:5210` (emulator: `ws://10.0.2.2:5210`)
   - **Pair code:** the code shown on the PC
3. **Text:** type on either device and press **Send to phone** / **Send to PC**.
   The text arrives in the other device's editor **and** its system clipboard.
4. **Files:**
   - Windows → phone: open **Files**, drag files onto the drop zone or use
     **Choose files**. Files stream to the phone's `Downloads/Krane`.
   - Phone → PC: **Files** → choose files → **Send N**. Files stream to
     `%USERPROFILE%\Downloads\Krane`.
   - Both sides show live progress under **Transfers**.

> The PC firewall must allow inbound TCP 5210 for a phone to reach the relay.

### 5. Link a friend

Friends are linked through **Krane accounts** — no email or cloud account is
needed. Every install generates its own 12-character **friend code**
(`XXXX-XXXX-XXXX`) on first launch; the relay stores the account and the link
in `server/data/accounts.json`.

1. Both people connect their app to a relay (pairing with a device or entering
   any pair code gets you online) and open **Friends**.
2. One person shares their friend code (Windows: **Copy code**; Android:
   **Copy**). The other enters it and presses **Send request**.
3. The receiver sees the request under **Requests** → **Accept** (or
   **Decline**). Both now show each other under **Linked friends** with
   online/offline status.
4. Send to a linked friend:
   - **Text:** Android **Clipboard** → pick the friend chip under the editor;
     Windows **Friends** → **Send text** (sends what's in the Clipboard editor).
   - **Files:** Android **Files** → choose **Send to** the friend, then
     **Choose files** → **Send N**; Windows **Friends** → **Send files**.
   - **Remove** unlinks on both sides.

You only ever receive text and files from devices in your pair room or from
friends you've linked.

## How files move

- Files are streamed in **64 KiB chunks** over the same WebSocket connection
  as clipboard messages. Nothing is held in memory: each chunk is read, sent
  and written to disk before the next one.
- The receiver writes to a `.krane-part` temp file and renames it when the
  sender's `file-complete` arrives, so partial files never look finished.
- **Room transfers** (no recipient) are relayed to all other devices in the
  pair room. **Friend transfers** name a target account; the relay verifies
  the link, routes each chunk to that friend only, and cancels the transfer if
  either side disconnects.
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
| Auto-receive into clipboard (room or linked friend) | works | works |
| Krane account with friend code | works | works |
| Link friends (request / accept / decline / remove) | works | works |
| Friends online/offline presence | works | works |
| Send text to linked friends | works | works |
| Send files to paired device (picker / drag-and-drop) | works | works |
| Send files to linked friends | works | works |
| Receive files into `Downloads/Krane` | works | works |
| Transfer progress list | works | works |
| Pause / resume interrupted transfers | planned | planned |
| Notification badges / sound for friends | planned | planned |
| Auto clipboard watching (no button) | planned | planned |
| Google sign-in / real account auth | planned | planned |
| Screenshots page | placeholder | placeholder |

## Security note

Build 0.2 is a prototype, not a security product yet. The relay sees clipboard
text and file bytes in transit (plaintext `ws://`) and stores account names and
friend links in plaintext. Accounts are self-asserted: whoever first connects
with an id registers it with their device-generated secret; there is no Google
sign-in or email verification. Use it on a trusted network. TLS (`wss://`),
real account authentication and end-to-end encryption are scheduled in
[docs/ROADMAP.md](docs/ROADMAP.md) Phase 3.

## Toolchain verified with

- .NET SDK 11.0.101 (WPF, `net11.0-windows`)
- Node.js 26 (relay: `ws` 8.x)
- Gradle 9.6.0, AGP 9.5.3, Kotlin 2.2.10, Compose BOM 2026.02.01, compileSdk 37
- Android SDK with platforms `android-35` and `android-37.0`
