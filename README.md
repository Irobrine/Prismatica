<div align="center">

<img src="docs/screenshots/icon.png" width="96" alt="Prismatica app icon">

# Prismatica

**Prismatica (Refracted), a fork of [Prism](https://github.com/Yigder/Prism).**

**Your music, refracted.**<br>
A free, open-source YouTube Music app for Android phones, Android TV, and Windows.<br>
Lyrics that light up word by word, GPU-assisted lyrics alignment & vocal separation, mixes made on your device, and no ads or tracking.

![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84?logo=android&logoColor=white)
![Windows 10/11](https://img.shields.io/badge/Windows-10%2F11-0078d4?logo=windows&logoColor=white)
[![License: GPL-3.0-or-later](https://img.shields.io/badge/license-GPL--3.0--or--later-blue)](LICENSE)

### [⬇ Download Prismatica.apk](../../releases/latest/download/Prismatica.apk)

[What's new](../../releases/latest) · [Guide](docs/GUIDE.md) · [All changes](CHANGELOG.md)

<img src="docs/screenshots/home.jpg" width="24%" alt="Home with the Replay card, shortcuts and Made for you">
<img src="docs/screenshots/player.jpg" width="24%" alt="Now playing, colored by the album art">
<img src="docs/screenshots/lyrics.jpg" width="24%" alt="Lyrics that light up word by word">
<img src="docs/screenshots/sing.jpg" width="24%" alt="Sing: the voice taken out of the song">

</div>

> [!NOTE]
> Prismatica is a fork of Prism. It is an independent, unofficial app. It is not affiliated with, endorsed by, or connected to Google, YouTube or YouTube Music.

## Install

### On a phone

1. Download **[Prismatica.apk](../../releases/latest/download/Prismatica.apk)** on your phone (Android 8.0 or newer).
2. Open it. Android will ask you to allow installs from your browser or file manager.
3. That's it. You can sign in with your YouTube Music account to sync your library, or skip that.

Updates: when there's a new version, tap the banner on Home. Your downloads, history and settings are kept.

Then see the **[guide](docs/GUIDE.md)**: signing in, Spotify, bringing your music over from other apps, moving to a new phone, and what's on every settings page.

### On a TV

On an Android TV or Google TV, type code **8986606** into the Downloader app. Or, on your phone, turn on Settings → Speakers & TVs → Share Prism with a TV, then type the address it shows into the TV.

### On a Windows PC

Download **Prismatica-Setup-&lt;version&gt;.msi** from the [latest release](../../releases/latest) and run it (Windows 10 or 11). Since it isn't code-signed yet, Windows may warn you the first time: choose **More info → Run anyway**.

Pair your phone and PC once in Settings → Speakers & TVs (over Wi-Fi or USB-ADB) to:
- Sync your library, playlists, likes, history, Looks, and settings bidirectionally.
- See what's playing on your other device, control it remotely, and hand playback off seamlessly.
- Offload GPU-accelerated vocal separation (BS-PolarFormer) and word-level lyrics alignment (Qwen3-ForcedAligner) to your PC's NVIDIA or AMD GPU.
- Listen natively on Windows with 32-bit float WASAPI output, Windows Volume Mixer integration, SMTC media controls, and optional Start with Windows / configurable tray actions.

<details>
<summary><b>Android says "App was denied access"</b></summary>
<br>

The optional lock screen player and the optional floating lyrics need a permission called "Display over other apps". From Android 13, Android may refuse it at first, because Prismatica doesn't come from a store. To allow it:

1. Open Prismatica's App info page, and tap ⋮ at the top right.
2. Tap **Allow restricted settings**.
3. Go back and allow the permission.

Prismatica walks you through this on the setting's page. It uses the permission only to bring its player up on your lock screen and, if you turn on floating lyrics, to show their small bubble over other apps. Nothing else is ever drawn over other apps, and turning floating lyrics off takes the bubble away at once.
</details>

<details>
<summary><b>Prismatica isn't in Android Auto's list</b></summary>
<br>

Android Auto hides apps that don't come from the Play Store. Open Android Auto's settings, tap the version number about 10 times, then in the ⋮ menu → Developer settings turn on **Unknown sources**.
</details>

## What Prismatica does

<table>
<tr>
<td width="25%"><img src="docs/screenshots/lyrics.jpg" alt="Word-by-word lyrics"></td>
<td width="25%"><img src="docs/screenshots/immersive.jpg" alt="Immersive mode"></td>
<td width="50%">

### Lyrics, word by word
Lyrics from ten sources, with translations, pronunciation, Japanese furigana, and word mining / Anki export. Enhance plain or line-synced lyrics with AI word-level alignment on-device or offloaded to your PC GPU.

</td>
</tr>
<tr>
<td><img src="docs/screenshots/sing.jpg" alt="Sing"></td>
<td><img src="docs/screenshots/dj.jpg" alt="DJ mode in the queue"></td>
<td>

### Sing and DJ mode
**Sing** takes the singer's voice out of the song so you can sing along to the real track, with key shifting and optional Karaoke scoring. **DJ mode** puts your queue in an order where each song blends into the next.

</td>
</tr>
<tr>
<td><img src="docs/screenshots/home.jpg" alt="Home"></td>
<td><img src="docs/screenshots/mix.jpg" alt="A Daily Mix"></td>
<td>

### Mixes made on your device
Daily Mixes, MusicBrainz-backed Genre playlists, Speed dial pinning, Swipe feed, SoundProof AI music filtering, and a radio that keeps playing when your queue ends. Your listening history stays on your devices.

</td>
</tr>
<tr>
<td><img src="docs/screenshots/replay.jpg" alt="Replay"></td>
<td><img src="docs/screenshots/rewind.jpg" alt="Rewind story"></td>
<td>

### Replay and Rewind
See your top songs, artists and genres for any time you pick. Every December, you get a **Rewind** story of your year to share.

</td>
</tr>
<tr>
<td><img src="docs/screenshots/recognize.jpg" alt="Song recognition"></td>
<td><img src="docs/screenshots/podcasts.jpg" alt="Podcasts"></td>
<td>

### Find songs, and podcasts too
Find out what song is playing around you. Listen to podcasts with speed control, skip buttons, video support, and a memory of where you stopped.

</td>
</tr>
<tr>
<td><img src="docs/screenshots/player.jpg" alt="Now playing"></td>
<td><img src="docs/screenshots/account.jpg" alt="Prismatica Account"></td>
<td>

### No account needed
Make playlists and save albums without signing in. Or sign in to sync your likes, playlists, albums and artists with YouTube Music.

</td>
</tr>
</table>

### On your TV

Big lyrics, music videos and Sing, with screens made for a remote. Your phone can act as the remote too, and sign the TV in for you.

<p align="center">
<img src="docs/screenshots/tv-home.jpg" width="49%" alt="TV Home: Quick picks and mixes">
<img src="docs/screenshots/tv-player.jpg" width="49%" alt="TV full-screen player">
</p>

### And more

| | |
|---|---|
| **Make it yours** | Material You & custom color schemes, fonts, icons, backgrounds, and layouts for the player and lyrics. Save them as a Look, share it, or try one from the community. |
| **Lock screen player** | Turn it on to see the cover, controls and lyrics on your lock screen. |
| **Offline & storage** | Download songs with their lyrics and covers, global Offline mode, offline-first on mobile data, data usage meter/cap, Smart Downloads, resource management, and your own local music files. |
| **Sound** | Equalizer, headphone correction (AutoEq), even volume between songs, crossfades, speed and pitch, and lossless playback of your own files. |
| **Play anywhere** | Send music to Chromecast, Google TV and other speakers and TVs on your Wi-Fi. Control Prismatica from a browser, or hand playback off between your phone and Windows PC. |
| **Listen together** | Phones and computers on the same Wi-Fi play in step, and friends can add songs — even from a browser without the app. Party links sync playback for friends far away. |
| **Music videos** | Switch any song to its official video in one tap, with the lyrics still in sync. |
| **Bring your history** | Bring in your plays and playlists from Spotify's data download, YouTube Music or Last.fm. They stay on your device. |
| **Connect other services** | Optional Last.fm scrobbling and Discord status. Spotify connects through a free developer app you make yourself, not a regular Spotify sign-in, and Prismatica walks you through it. |
| **Android Auto** | Your library, your mixes, local files, and lyrics on the car screen. |
| **Your language** | Comes in 31 languages. They were translated by AI (Claude), so [corrections are welcome](CONTRIBUTING.md#translations). |
| **Slower phones** | Performance mode is one switch that makes the app much lighter to run. |

<img src="docs/screenshots/android-auto-lyrics.jpg" width="600" alt="Android Auto with the sung line shown in place of the song title">

> [!WARNING]
> **Android Auto lyrics are for passengers and for use while parked only.** Do not read lyrics while driving. You can turn car lyrics off in Settings → Car, or with the lyrics button on the car's player.

## Privacy

There is no Prismatica server and no tracking. Your history, recommendations, downloads and settings stay on your devices. If you sign in, your session is stored only inside the app.

<details>
<summary><b>What Prismatica connects to</b></summary>
<br>

Prismatica connects directly from your device to YouTube Music, to lyric services, and to a few music services for genres and release dates. A few features also send what they need to work:

- **Song recognition** sends an audio fingerprint to Shazam, never the sound itself.
- **Lyrics translation** and some pronunciation guides send the lyrics' text to Google Translate.
- **Extras you turn on,** such as Last.fm, Spotify, Discord, Wikipedia bios, MusicBrainz genres, SoundProof, and RSS podcasts, talk to those services.

Listen Together, Blend, phone-desktop sync, and Handoff only talk to other devices on your Wi-Fi (or over USB-ADB), and only while enabled. A party link holds only the songs and the start time, and goes only to the people you send it to.

The only thing Prismatica draws over other apps is the floating lyrics bubble, and only while you have that setting on (it's off until you turn it on). Turn it off and the bubble goes at once.
</details>

## Contributing

To build Prismatica or send a change, see [CONTRIBUTING.md](CONTRIBUTING.md).

## Credits

Prismatica is a fork of [Prism](https://github.com/Yigder/Prism) by Yigder.

<details>
<summary><b>Ideas, sources and code</b></summary>
<br>

**Ideas**

- **Apple Music:** artist pages, starred album tracks, artist name styles, animated covers and Sing's controls. **BitChord**, itself modeled on Apple Music, inspired the player.
- **Spotify:** Daily Mixes, Release Radar, Smart Shuffle, Blend, Crossfade, DJ-style mixing, share cards, and Listen Together (from Spotify Jam). **Spotify Wrapped** inspired Replay and Rewind.
- **Spotify Connect** and **Apple's Handoff:** playing on and moving music between devices. Open-source projects such as [pychromecast](https://github.com/home-assistant-libs/pychromecast) and [node-castv2](https://github.com/thibauts/node-castv2) document how Google Cast works.

**Sources and code**

- **Music and song info:** YouTube Music. Genres from Apple's iTunes Search API, Deezer, and MusicBrainz. Release dates from Deezer.
- **Lyrics:** [Better Lyrics](https://betterlyrics.org), NetEase, KuGou, LyricsPlus, Bini, [LRCLIB](https://lrclib.net), Unison, Genius and YouTube Music. Lyrics belong to their rights holders.
- **Animated covers:** Apple Music, Tidal and the ViVi Music canvas list.
- **Playlist import:** handed off to [TuneMyMusic](https://www.tunemymusic.com), a separate service. Prismatica shares nothing with it.
- **Signed-in playback:** [yt-dlp's EJS solver](https://github.com/yt-dlp/ejs) (Unlicense), with [meriyah](https://github.com/meriyah/meriyah) and [astring](https://github.com/davidbonnet/astring).
- **Song recognition:** Shazam's service, with the fingerprint code ported from [SongRec](https://github.com/marin-m/SongRec) (GPL-3.0).
- **Sing & GPU enhancement:** Deezer's [Spleeter](https://github.com/deezer/spleeter) model (MIT) via [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) on [ONNX Runtime](https://github.com/microsoft/onnxruntime); optional desktop GPU separation with BS-PolarFormer (MIT) and forced alignment with Qwen3-ForcedAligner-0.6B (Apache-2.0).
- **Headphone correction:** [AutoEq](https://github.com/jaakkopasanen/AutoEq) (MIT).
- **AI music filtering:** SoundProof and the list of AI artists' channels from [Soul Over AI](https://github.com/xoundbyte/soul-over-ai) (CC BY 4.0).
- **Fonts:** Outfit, Manrope, Plus Jakarta Sans, Urbanist, Nunito, Fraunces, Geist Mono, Atkinson Hyperlegible Next and OpenDyslexic, all under the SIL Open Font License.
- **Libraries:** [NewPipe Extractor](https://github.com/TeamNewPipe/NewPipeExtractor), [Haze](https://github.com/chrisbanes/haze), [Coil](https://coil-kt.github.io/coil/), Media3 ExoPlayer and more. The app lists them all with their licenses in Settings → Backup & about → Open-source licenses.

All trademarks belong to their owners.
</details>

## License

Copyright (C) 2026 Yigder & Prismatica contributors

Prismatica is free software: you can redistribute it and/or modify it under the terms of the [GNU General Public License](LICENSE) as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version. It is distributed in the hope that it will be useful, but without any warranty; see the license for details.

The license covers Prismatica's own code. The libraries it's built with keep their own licenses. Music, artwork, lyrics and the YouTube and YouTube Music names belong to their respective owners, and Prismatica is not affiliated with Google or YouTube.
