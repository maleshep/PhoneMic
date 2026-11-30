# PhoneMic

Use an Android phone as a microphone for a Windows PC over your own Wi-Fi. The audio goes
straight from the phone to the PC and shows up as a normal mic in Meet, Teams, Granola and others.

- **Android app:** keeps the mic running with the screen off, and updates itself from GitHub releases.
- **PC app** (`pc/`, Tauri and Rust): plays the phone's audio into a virtual cable and shows its voice.
- **Browser fallback:** `server.py` (Python) serves a web page, if you'd rather not install the phone app.

## PC setup (once)

1. Download `PhoneMic.exe` from the latest release. It needs the Microsoft Edge WebView2 Runtime,
   which Windows 11 includes. It isn't code-signed, so Windows SmartScreen or work security tools
   may warn about it or block it. It keeps its pairing key in `%LOCALAPPDATA%\PhoneMic`, or in a
   `data` folder beside the exe if one already exists.

   To build it yourself (needs Rust with the Microsoft C++ build tools):

   ```powershell
   cd pc; cargo build --release --features custom-protocol
   ```

   Only for the browser fallback:

   ```powershell
   python -m venv .venv; .\.venv\Scripts\python.exe -m pip install -r requirements.txt
   ```

2. Install [VB-CABLE](https://vb-audio.com/Cable/) (donationware): extract the ZIP, run
   `VBCABLE_Setup_x64.exe` as administrator and restart.
3. In **Settings > System > Sound**, keep your speakers as **Output** (Windows may have switched
   to CABLE Input), and turn **Audio enhancements** off on **CABLE Output**.

### What the cable devices are

| Name | Listed under | Purpose |
|---|---|---|
| CABLE Input | Output | PhoneMic sends your voice into it. Don't select it as your speaker. |
| CABLE Output | Input | **Your mic.** Choose it in your apps. |
| CABLE In 16ch | Output | Comes with the driver; not used. |

## Phone setup (once)

1. On the phone, download the `.apk` from this repository's latest release and open it.
   Android asks you to allow installs from your browser.
2. Open `PhoneMic.exe` on the PC. If Windows Firewall asks, allow
   **Private networks**.
3. In the app, tap **Scan QR code**.

To use more than one computer, tap the computer's name at the top of the app, then
**Add a computer**. Tap a name to switch, or rename it (for example Home and Work).

## Every day

Open PhoneMic on the computer, open the app, tap the mic. For speech-to-text apps such as Granola,
make CABLE Output the default input in Windows.

Closing the PC window keeps PhoneMic running in the notification area, next to the clock.
Click its icon, or open PhoneMic again, to bring the window back. To stop it, right-click the
icon and choose **Quit PhoneMic**.

## Updates

The app checks the latest GitHub release when you open it and downloads a newer version by itself.
Tap **Install** and confirm. The first time, Android asks you to let PhoneMic install apps.
In versions before 1.2.0 the Install button closes the app, so install the newer APK from the
releases page instead.

For a PC where you can't install drivers, see [docs/work-pc.md](docs/work-pc.md).

To publish a version, commit your changes and run:

```powershell
.\release.ps1 1.1.0
```

Releases are signed with the key stored in the repository's `KEYSTORE_BASE64` and
`KEYSTORE_PASSWORD` secrets. **Keep a backup of that key:** Android rejects updates signed with
a different one, so losing it means uninstalling and reinstalling the app.

## Security

- The QR code carries a secret token and the PC's key fingerprint. The app talks only to the PC
  holding that key, and only on private network addresses.
- Anyone with the QR link can send audio to your PC, so don't share it. To replace it, delete only
  `data\token.txt`, restart the server and scan again. Don't delete the whole `data` folder:
  `data\signing` may hold your backup of the app signing key.

## Troubleshooting

- App stays on "Connecting": check both are on the same Wi-Fi, PhoneMic is running, and any VPN is
  off. If the PC's address changed, scan the new QR code.
- Mic stops with the screen off: on Samsung phones, set **Apps > PhoneMic > Battery** to
  **Unrestricted**.
- PhoneMic.exe says it is already running: close the `server.py` window.
- List PC audio devices (browser fallback setup): `.\.venv\Scripts\python.exe server.py --list-devices`

The interface uses the [Inter](https://rsms.me/inter/) font (SIL Open Font License).
