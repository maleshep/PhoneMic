# Using PhoneMic on a managed PC

Goal: use PhoneMic on a PC where you can't install drivers. Researched 30 November 2026.
Nothing here has been tested on a managed PC yet.

None of these routes overrides workplace policy. Check what IT allows first, including for
routes that install nothing.

## The limit

PhoneMic.exe can't create a microphone by itself. Apps only list audio devices that Windows has
a driver for. Today that driver is VB-CABLE.

## Routes

| Route | New driver | Reaches | Catches |
|---|---|---|---|
| IT installs VB-CABLE | Yes, by IT | Every app | Needs approval. Check VB-Audio's licence terms for work use. |
| Browser extension (not built) | No | Meet and Teams in the browser only | Not desktop Teams or desktop Granola. Extensions may be blocked. Needs a new way to connect the phone. |
| Raspberry Pi Zero 2 W as a USB mic (not built) | No, Windows' own USB audio driver | Every app, in principle | Extra hardware and a Linux version of the receiver. USB device rules may block it. |
| A headset or USB mic | No | Every app | Doesn't use the phone. |

Ruled out or unconfirmed:

- **Phone Link connected camera:** Microsoft's pages describe the camera only and don't mention
  the microphone. Microsoft also says Phone Link doesn't support work or school accounts.
- **Android as a plain USB mic:** no way found without a driver or an app on the PC.
- **Stereo Mix:** your voice would have to play through the PC's own sound output, and it would
  pick up everyone else's audio too.

## What the VB-CABLE route also needs

- Permission to run `PhoneMic.exe`, which isn't code-signed.
- A firewall rule allowing incoming connections on port 8443 (usually needs admin rights).
- A network where the phone can reach the PC. Guest and office Wi-Fi often block this, and a
  VPN can too.

## Check on the work PC

1. Which meeting and speech-to-text apps are needed, and do they work in the browser?
2. Is a virtual cable already installed? Look under **Settings > System > Sound > Input**.
3. Can browser extensions be installed?
4. Are new USB audio devices allowed?
5. Can the phone and PC reach each other on the network you'd use?
6. What does IT's software request process need?

## Sources

- [Raspberry Pi Zero 2 W as a USB sound card](https://hackster.io/masonrf/rpi-zero-2-w-audio-gadget-448a6a) (it needed a newer kernel than the default at the time)
- [Use your mobile device's camera](https://support.microsoft.com/en-us/windows/use-your-mobile-device-s-camera-7d3f9cc3-ccdc-44be-9b49-015d2cb3be05)
- [Phone Link requirements and setup](https://support.microsoft.com/en-us/windows/apps/phonelink/phone-link-requirements-and-setup)
