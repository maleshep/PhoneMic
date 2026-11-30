# PhoneMic

Use an Android phone as a microphone for a Windows PC over your own Wi-Fi. The audio goes
straight from the phone to the PC and shows up as a normal mic in Meet, Teams, Granola and others.

- **Android app:** keeps the mic running with the screen off, and updates itself from GitHub releases.
- **PC server:** a small Python program that plays the phone's audio into a virtual cable.
- **Browser fallback:** the same server also serves a web page, if you'd rather not install the app.

## PC setup (once)

1. Run inside this folder:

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
2. Start `start.bat` on the PC. If Windows Firewall asks, allow **Private networks**.
3. In the app, tap **Scan QR code**.

## Every day

Run `start.bat`, open the app, tap the mic. For speech-to-text apps such as Granola,
make CABLE Output the default input in Windows.

## Updates

The app checks the latest GitHub release when you open it and downloads a newer version by itself.
Tap **Install** and confirm. The first time, Android asks you to let PhoneMic install apps.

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
- List PC audio devices: `.\.venv\Scripts\python.exe server.py --list-devices`

The interface uses the [Inter](https://rsms.me/inter/) font (SIL Open Font License).
