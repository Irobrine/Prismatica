# Prismatica Bridge (Windows)

Prismatica Bridge lets the PC play what Prismatica plays on your phone, losslessly. The phone keeps doing everything
(queue, Mix, Sing, EQ, every setting); it sends its finished audio as FLAC over Bluetooth, and the PC decodes it and plays
it on the default output device. The protocol and the design are in [`docs/pc-bridge.md`](../docs/pc-bridge.md).

- Lossless up to the PC's output: FLAC over Bluetooth RFCOMM, decoded sample-exact; each stream opens in WASAPI shared
  mode as 32-bit float at the stream's own sample rate and channel layout. Windows converts only what differs from the
  device's format.
- The PC's volume is its own: the slider in the window, which is the app's entry in the Windows Volume Mixer. The phone's
  volume keys don't change it.
- When the default output device changes (headphones plugged in, Bluetooth earbuds connected), every stream moves to it
  without losing audio.
- It runs in the tray. Closing the window keeps it running; **Exit** in the tray menu quits it.

## Download

Each Prismatica release carries the matching bridge: **[PrismaticaBridge.exe](../../../releases/latest/download/PrismaticaBridge.exe)**,
one file, no install. It's built and attached to every release by `.github/workflows/pc-bridge-release.yml` (see
"Releasing" in [CONTRIBUTING.md](../CONTRIBUTING.md)). It isn't code-signed, so Windows may show "Windows protected your
PC" the first time: **More info → Run anyway**.

## Requirements

- Windows 10 version 1903 or later, or Windows 11 (x64).
- A Bluetooth adapter (built in or a USB dongle) that supports Bluetooth Classic, with Bluetooth turned on.
- Prismatica on the phone with the PC bridge feature.

## First-time setup: pair once

RFCOMM to Prismatica's service needs the phone and the PC to be paired (bonded):

1. On the PC, open **Settings → Bluetooth & devices** (the app's **Open Bluetooth settings** button goes there) and
   choose **Add device → Bluetooth**. Make the phone visible in its Bluetooth settings; pick it and confirm the code on
   both devices. (Pairing from the phone's side works too.)
2. Start Prismatica Bridge. The window should say **Bluetooth: listening on RFCOMM channel N**.
3. In Prismatica on the phone, turn on the PC bridge and pick this PC from the paired devices.

The window then shows **Connected to <phone>** and, while music plays, each stream's format (for example
`FLAC 16-bit 44.1 kHz stereo`), how much audio is buffered, the underrun count, the output device and the link rate.

Other controls:

- **Disconnect** ends the connection (the phone won't retry until you connect again from the phone); the app keeps
  listening for the next connection.
- **Accept connections** turns the Bluetooth service on or off (it removes the service record while off).
- **Start with Windows** adds the app to `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` (it starts in the tray).

Settings live in `%LOCALAPPDATA%\PrismaticaBridge\settings.json`; the log is `%LOCALAPPDATA%\PrismaticaBridge\bridge.log`
(rolled to `bridge.log.1` at 1 MB).

## Build

Needs the .NET 8 SDK.

```powershell
cd pc-bridge
dotnet build
dotnet test
```

`dotnet test` runs the FLAC decoder against files encoded by `ffmpeg` when `ffmpeg` is on `PATH` (otherwise those tests
are skipped with a message), plus protocol, stream state machine and session tests that need no audio hardware.

### A single exe

```powershell
cd pc-bridge
.\build.ps1            # runs the tests, then publishes
.\build.ps1 -SkipTests
```

This publishes `out\PrismaticaBridge.exe`: one self-contained win-x64 file that needs no .NET installation.

## Layout

| Path | What |
| --- | --- |
| `src/PrismaticaBridge.Core` | Protocol, FLAC frame decoder, stream buffer/state machine, session logic, TCP transport. No WinForms or audio API, so it is fully unit-tested. |
| `src/PrismaticaBridge` | The tray app: RFCOMM server (Winsock `AF_BTH` + `WSASetService` SDP record), WASAPI output (NAudio), UI. |
| `tests/PrismaticaBridge.Tests` | xUnit tests, including the ffmpeg-based decoder tests and `CaptureReplayTest`. |
| `tools/FakePhone` | A console "phone" that speaks the protocol over TCP, for testing without a phone. |

## Testing without a phone: `--tcp`

```powershell
PrismaticaBridge.exe --tcp              # also listens on 127.0.0.1:47820
PrismaticaBridge.exe --tcp 0.0.0.0      # any address (then the Windows firewall applies)
```

The TCP listener runs the same session code as Bluetooth. `tools/FakePhone` connects to it, streams a short quiet
test tone (-30 dBFS by default) and checks that the PC plays it to the end:

```powershell
dotnet run --project tools\FakePhone -- --seconds 4
dotnet run --project tools\FakePhone -- --wav some.wav --capture C:\temp\capture
```

`--capture DIR` also writes `session.bin` (every byte sent) and `expected-1.pcm`; pointing `PRISM_BRIDGE_CAPTURE` at
that directory makes `CaptureReplayTest` replay and verify it. The Android side produces the same files from real
sessions.

Other options: `--minimized` (start in the tray; used by **Start with Windows**).

## Troubleshooting

- **"No Bluetooth adapter, or Bluetooth is off"**: turn Bluetooth on (Action Center or Settings). The app retries every
  few seconds by itself. Some very old adapters or drivers don't support RFCOMM servers.
- **The phone can't connect**: pair the phone and the PC first (see above); make sure **Accept connections** is on and
  that only one copy of the app runs (a second start just opens the first one's window). If it still fails, remove the
  pairing on both sides and pair again.
- **Firewall**: not involved for Bluetooth. Only `--tcp` with an address other than 127.0.0.1 goes through the firewall.
- **Dropouts**: Bluetooth Classic RFCOMM gives about 0.7–2 Mbit/s and shares the radio with Wi-Fi on 2.4 GHz and with
  Bluetooth earbuds connected to the PC. CD-quality FLAC needs roughly 0.6–1 Mbit/s; 96 kHz may not fit. Move the phone
  closer, use 5 GHz Wi-Fi, or play through wired speakers. The window shows the link rate and the underrun count.
  The PC buffers up to 8 s; if the link goes silent for 5 s while playing, it holds playback (reports the stream as
  waiting) until data comes back, and after 15 s without anything from the phone it ends the connection. The phone
  then resumes from the last position the PC confirmed playing.
- **Resampling**: each stream opens at its own sample rate. If the output device runs at another rate, Windows'
  resampler converts it (`AUTOCONVERTPCM | SRC_DEFAULT_QUALITY`). To avoid that, set the device's default format to the
  rate you listen to most (Sound settings → the device → Properties → Advanced / Output settings → Format).
- **Bluetooth earbuds on the PC**: Windows re-encodes for them (SBC/AAC/aptX), which is lossy; the bridge is lossless up
  to the PC's output.
- **Logs**: `%LOCALAPPDATA%\PrismaticaBridge\bridge.log`.
