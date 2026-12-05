# Library sync to the PC

The PC keeps its own copy of the phone's library: every song's details, cover and lyrics, and the audio of every song
already on the phone. With it the PC:

1. plays from its own copy while the phone is connected, with the phone's sound re-created on the PC ("render
   streams"): the phone stays in charge of what plays and when, but no audio crosses the link;
2. plays on its own when the phone isn't there (a full player in Prismatica Bridge);
3. times lyrics word by word while the phone isn't there, and hands the results to the phone when it connects.

It sits on top of the bridge's protocol (docs/pc-bridge.md) and its lyrics engine ("Lyrics enhancement on the PC").

## Decisions (with the listener, 2026-12-04)

| Question | Decision |
| --- | --- |
| What is synced | All of Library: liked and library songs, every playlist's songs, downloads, local files, episodes and music videos' audio |
| Audio copied | Only songs whose audio is already on the phone (local files, downloads, matched files, the player's cache). Others: details, cover and lyrics only (they stream from the phone when connected, and can't play standalone) |
| Connected playback of a song the PC has | The PC plays its copy with the phone's effects re-created on the PC |
| Playback without the phone | A full player: browse, search, queue, play, lyrics |
| Lyrics timed without the phone | Word timing shown on the PC at once (the phone's repairs ported to C#); delivered to the phone on the next connection |
| Songs removed on the phone | Hidden at once, their files deleted after 30 days unless they come back |
| The phone connects while the PC plays on its own | The phone takes over: local playback pauses, its queue is kept |
| Where the library lives | Picked in the bridge (default `%LOCALAPPDATA%\PrismaticaBridge\library`, cap 80 % of free space) |
| Changes made on the PC (likes, playlists, history) | Read-only on the PC for now |
| Decoding on the PC | FFmpeg, bundled (LGPL, about 3 MB: a build of only the demuxers and decoders the bridge uses, made by `pc-bridge/tools/build-ffmpeg-slim.ps1`; the full prebuilt build is the fallback) |
| How files travel | Over the cable only; lists, details and lyrics over either link |
| The sync itself | Pausable, resumable (across disconnects and restarts too), cancellable, incremental |

## What the phone does today (the parts this builds on)

- **The audio chain.** The main player's processors are `vocals → edges → headphoneEq → spatial → normalizer → bridgeFx
  → Tee(visualizer)` (`PlaybackService.kt`, `setAudioProcessors`), then Media3's own silence skipper and Sonic (speed and
  pitch). Mix's tail player: `shift → tailEq → tailSpatial → tailNormalizer → BridgeEffectsProcessor`, no Sing (Mix never
  blends while Sing is on).

  | Effect | Where | Kind |
  | --- | --- | --- |
  | Sing | `VocalStemProcessor.kt`: music − (1 − level) × vocals; stems 16-bit stereo at the song's rate (`StemStore.kt`), lined up by cross-correlation (±150 ms) | PCM |
  | Key and pitch | `singPitch()` × `musicPitch` → `PlaybackParameters.pitch` | Sonic |
  | Speed | `musicSpeed`; Mix beat-matching also sets speed (`Mix.kt`) | Sonic |
  | Skip silence (songs) | `EdgeSilenceProcessor`: drops leading and trailing silence, counts the dropped frames | changes frame counts |
  | Skip silence (episodes) | Media3's own | changes frame counts, inside Media3 |
  | Headphone EQ | `ParametricEqProcessor` (`EqProfile` filters × strength, 20 ms crossfade) | PCM |
  | Prism Spatial | `SpatialAudioProcessor` (mid/side, crossfeed, early reflections, comb/all-pass tail, 50 ms glide) | PCM |
  | Normalization, app volume, sleep fade | One gain per song worked out on the phone (`applyNormalization`, `startingGain`, `NormalizerProcessor.gainFor`), × app × fade × sleep volume (30 ms glide), then a −1 dBFS limiter | PCM |
  | EQ, bass boost, loudness boost | Android effects on the phone (`AudioEffects.kt`); their PCM version for the bridge is `BridgeEffectsProcessor.kt` | Android effects; PCM on the bridge |
  | Play/pause fade, Mix crossfade, ducking | `player.volume` → `STREAM_GAIN` | output gain |
  | Mix sync | `ShiftProcessor` (skips frames or adds silence), seeks and speeds | changes frame counts |

- **A song's audio.** `AppContainer.audioOnPhone`/`cachedAudio`: a local file, a file picked as a version, a matched
  file of one's own, a finished download, or the player's cache filled whole by `warmUp(whole = true)`. The recording
  heard is the *form* (`versions.streamedOf` / `fileOf`). YouTube audio is Opus in WebM or AAC in MP4 (`AudioPick.kt`).
- **Identity.** `Song.id` (prefixes `local:`, `rss:`). `EnhanceKeys.audioKey` and `EnhanceKeys.fingerprint` (length and
  SHA-256 of the first, middle and last 128 KB). `AlignmentRecord` is keyed by `lyricsHash`, `audioKey`,
  `audioFingerprint`, `modelVersion` and `settingsKey`.
- **Lyrics on the PC today.** `EnhancementService.alignOnPc`: `CreditLines.strip` → `ChunkPlanner.plans(PC_WHOLE_SONG_MS,
  ruby, PC_MAX_UNITS)` → `LyricsUnits.perCharacter`; aligned with the readings and, when there are any, the kanji as
  written; `AlignRepair.pickByLine` → `regroup`/`anchor`/`untangle`/`fill` → `AlignmentQualityCheck.evaluate` →
  `overlayLines`. After the model, all of it needs only 20 ms RMS frames of the 16 kHz audio aligned.
- **The library's lists** are gathered for the bridge already (`BridgeLists.rebuild`: liked, downloads, local files,
  Prism playlists and YouTube Music playlists; a YouTube playlist is cut at 2000 songs).
- **The PC.** Data under `%LOCALAPPDATA%\PrismaticaBridge`. Audio: `StreamBuffer.Append` → `IStreamOutput` (WASAPI). The
  window draws snapshots (`ListSnapshot`, `CatalogSnapshot`). Packages: NAudio, Concentus.

## Architecture

- **The copy is the original encoded file** the phone has (WebM/Opus, MP4/AAC from YouTube; local FLAC, MP3… as they
  are): the smallest (about 4 MB a song against 28 MB as FLAC), nothing to transcode on the phone, and the PC computes
  `EnhanceKeys.fingerprint` on the same bytes, so the phone's cache keys match. A file the PC can't decode
  (`LIB_FILE_DONE` result 2) is skipped for now: the phone notes it and doesn't send it again this run, and a FLAC
  fallback from the phone's decoder may come later.
- **The PC decodes with FFmpeg** (libavformat/libavcodec through FFmpeg.AutoGen): Opus pre-skip, MP4 edit lists and
  LAME/iTunes gapless are honoured as ExoPlayer does. A per-file `decoder_offset` measured at sync time covers what's left.
- **The PC's index is SQLite** (Microsoft.Data.Sqlite, WAL, FTS5 for search):

  ```
  library\library.db
  library\audio\<2 hex>\<sha256(formId)>.<ext>    (.part while it comes)
  library\art\<sha1(songId|albumId)>.jpg          (512 px)
  library\stems\<formHash>.v.pcm / .i.pcm         (least recently used go first; capped)
  ```

  Tables: `songs(song_id PK, form_id, title, artists_json, album, album_id, duration_ms, flags, meta_rev, lufs, peak_db,
  loud_src, removed_at)`, `forms(form_id PK, path, mime, size, sha256, fingerprint, rate, channels, frames,
  decoder_offset, state, received)`, `lists(list_id PK, kind, title, rev, ord)`, `list_songs(list_id, pos, song_id)`,
  `lyrics(song_id PK, lyrics_hash, audio_key, language, display_blob, extra_blob, plan_blob, plan_hash, wants_align)`,
  `align_results(song_id, lyrics_hash, audio_key, settings_key, fingerprint, aligner, separator, used_vocals, raw_blob,
  rms_blob, final_blob, delivered, created_at)`, `sound(key, value)`, `fts_songs`.
- **Keys.** Songs by `Song.id`; audio by its form id. Integrity by a full SHA-256; cache compatibility by the PC's port of
  `EnhanceKeys.fingerprint` (byte for byte, with test vectors).
- **Who decides.** The phone: what the library is (lists, details, lyrics source and text, effect settings, the records
  it keeps), the sync run, and all timing while connected. The PC: what it holds (its inventory), and its own lyrics
  results until the phone takes them.

## Protocol

Conventions as docs/pc-bridge.md: little-endian, `str` = `u16` length + UTF-8, unknown types skipped, later fields
appended. **HELLO and WELCOME flags bit 0** say "library sync and render streams": a phone uses these messages only when
WELCOME has it, a PC only when HELLO has it (the PC sets it only while an extension that answers them is registered). `LIBRARY` and `LIB_STATUS` carry a `u16` schema (1). Files (`LIB_FILE_DATA`)
go only on the wired link, in the Upload lane after audio (one piece every 50 ms at most, ≤ 1 MiB); so do the
separated vocals the PC sends back (`LIB_STEM_*`), one set at a time, after audio; everything else may go on either
link, after audio. One file at a time. A LIB_FILE_DATA anywhere but the next expected offset (or past the
size) ends the transfer with LIB_FILE_DONE 4; the PC keeps the `.part` up to the last piece in order, so the next
LIB_FILE resumes from there. Pieces of a transfer that has ended are dropped. The PC checks a file (SHA-256, decode
probe, fingerprint) beside its receiver: once its last piece is in, the file is whole on disk and the *next* LIB_FILE is
answered at once, while LIB_FILE_DONE for earlier transfers goes out when their checks finish — in any order, by
transfer id (at most 8 checks are in flight; a ninth LIB_FILE waits for a slot before its ACK).

| Type | Name | Direction | Payload |
| --- | --- | --- | --- |
| `0x4A` | LIBRARY | PC → phone | `u16` schema, `str` library id (a GUID: the phone keeps its sync state per PC), `u8` state (0 off, 1 ready, 2 disk full), `u64` bytes used, `u64` bytes free, `u64` cap, `u32` songs held, `u32` inventory revision, `u32` lyrics results waiting. After WELCOME and when it changes (at most once a second) |
| `0x4B` | LIB_CONTROL | PC → phone | `u8` 1 start (then `u8` scope bits: 1 liked, 2 playlists, 4 downloads, 8 local files), 2 pause, 3 resume, 4 cancel (the sync run); 5 pause the delivery of timed lyrics and vocals, 6 resume it |
| `0x4C` | LIB_STATUS | phone → PC | `u16` schema, `u8` state (0 idle, 1 listing, 2 comparing, 3 sending, 4 paused, 5 waiting for the cable, 6 waiting for Wi-Fi, 7 done, 8 failed), `u32` songs done, `u32` songs to do, `u32` failed, `u64` bytes done, `u64` bytes to do, `str` song, `str` step, `f32` 0–1 within the song. At most 4 a second |
| `0x4D` | LIB_HAVE_REQUEST | phone → PC | `u32` request, `u32` first, `u16` count (≤ 500) |
| `0x4E` | LIB_HAVE | PC → phone | `u32` request, `u32` revision, `u32` total, `u32` first, `u16` n, n × (`str` song id, `str` form id, 32 bytes SHA-256, `u32` details revision, `str` lyrics hash, `u8` flags: bit 0 audio complete (whole, decodes on the PC and its frame 0 placed: render streams may copy it), 1 cover, 2 lyrics, 3 lyrics result waiting, 4 stems, 5 held but not playable here (whole, but it doesn't decode on the PC or its frame 0 couldn't be placed: don't send it again, play it inline; never with bit 0)) |
| `0x4F` | LIB_LISTS | phone → PC | `u32` revision, `u16` n, n × (`str` list id, `u8` kind 1 liked, 2 downloads, 3 local, 4 playlist, `str` title, `u32` count) |
| `0x50` | LIB_LIST_SONGS | phone → PC | `str` list id, `u32` revision, `u32` total, `u32` first, `u16` n, n × `str` song id. The list is replaced when its last part is in |
| `0x51` | LIB_SONG | phone → PC | `str` song id, `str` form id, `u32` details revision, `str` title, `u8` n × (`str` artist, `str` artist id), `str` album, `str` album id, `u32` duration ms, `u8` flags (1 explicit, 2 local, 4 upload, 8 episode, 16 video), `f32` LUFS (NaN unknown), `f32` peak dBFS, `u8` where the loudness came from |
| `0x52` | LIB_FILE | phone → PC | `u32` transfer, `str` song id, `str` form id, `str` MIME, `str` extension, `u64` size, 32 bytes SHA-256, `u32` duration ms as the phone's player knows it, `u16` n + n × `f32`: the first second's energy, 10 ms frames, as the phone decodes it (for the offset check) |
| `0x53` | LIB_FILE_ACK | PC → phone | `u32` transfer, `u8` 0 send from the offset (resume) / 1 stored already / 2 no room / 3 refused, `u64` offset (always there; 0 unless resuming) |
| `0x54` | LIB_FILE_DATA | phone → PC | `u32` transfer, `u64` offset, then the bytes (≤ 1 MiB), in order |
| `0x55` | LIB_FILE_DONE | PC → phone | `u32` transfer, `u8` 0 stored / 1 SHA-256 mismatch / 2 can't decode (skipped for now; a FLAC fallback may come later) / 3 no room / 4 cancelled, `str` fingerprint, `u32` rate, `u8` channels, `u64` frames |
| `0x56` | LIB_ART | phone → PC | `str` song id, then a JPEG (square, 512 px) |
| `0x57` | LIB_LYRICS | phone → PC | `str` song id, `u32` + bytes of a LYRICS body (as `0x36`), `u32` + bytes of a LYRICS_EXTRA body (`0x38`), then what to time: `str` lyrics hash, `str` audio key, `str` language, `u8` wants (0 no, 1 time it, 2 time it on the vocals), `u32` plan hash, `u16` pieces × (`u32` from ms, `u32` to ms, `u16` units × (`str` spoken, `str` clean (empty when the same), `u16` line, `u16` start, `u16` end, `u16` group)). A body's length 0: none |
| `0x58` | LIB_REMOVE | phone → PC | `u16` n × `str` song id (no longer in any synced list) |
| `0x59` | LIB_SOUND | phone → PC | The phone's sound settings (EQ, spatial on/amount, normalization on/target/albums, pause fade, crossfade length/auto/curve, skip silence, speed and pitch), as `u16` length + UTF-8 JSON (`schema` 1). For render streams' defaults and the player |
| `0x5A` | LIB_RESULT_REQUEST | phone → PC | `str` song id (empty: the next one waiting) |
| `0x5B` | LIB_RESULT | PC → phone | `str` song id, `str` lyrics hash, `str` audio key, `str` language, `u8` used vocals, `str` fingerprint, `str` aligner, `str` separator, `u32` plan hash, `u64` created (Unix ms), then a JOB_ALIGNED body (`0x46` after its job id, by readings), `u8` 1 + a JOB_ALIGNED body (as written) or 0, then `u32` n + n × `f32` RMS (20 ms frames of the 16 kHz mono aligned). An embedded body always carries its per-piece certainty block (`u16` 0 for a piece without), since fields follow it |
| `0x5C` | LIB_RESULT_ACK | phone → PC | `str` song id, `u8` 0 stored / 1 stale, dropped / 2 kept the phone's own. After 0 the phone sends LIB_LYRICS again with the final word timing |
| `0x5D` | RSTREAM_OPEN | phone → PC | `u32` stream id, `u32` rate, `u8` channels, `u32` channel mask, `u32` start threshold ms (250), `f32` gain, then an FX block (RSTREAM_FX's from its `u8` n on; it applies at frame 0) |
| `0x5E` | RSTREAM_PIECE | phone → PC | `u32` id, `u64` at (pre-Sonic frame), `u8` kind: 1 copy (`str` form id, `str` song id, `u64` source frame), 2 silence, 3 inline (the PCM comes as STREAM_AUDIO FLAC frames numbered in pre-Sonic frames). A piece lasts until the next one or DRAIN |
| `0x5F` | RSTREAM_FX | phone → PC | `u32` id, `u64` at (pre-Sonic frame; all ones: now), `u8` n × (`u8` parameter, value): 1 song gain dB (`f32`) + glide s (`f32`); 2 chain volume (`f32`, app × fade × sleep); 3 EQ (`u8` on, `f32` preamp, `u8` bands + `f32` each, `f32` bass, `f32` loudness); 4 headphone EQ (`u8` n × (`u8` type, `f32` Hz, `f32` gain, `f32` Q), `f32` strength, `f32` the profile's preamp dB; n = 0 none); 5 spatial amount (`f32`, 0 off); 6 Sing (`u8` on, `f32` level, `u8` 0 the song's vocals out, 1 generated instrumental, 2 the listener's); 7 speed and pitch (`f32`, `f32`). A value has no length, so a reader stops at a parameter it doesn't know and ignores the rest of the block: a new parameter goes last, and the block stays the message's last field |
| `0x60` | RSTREAM_GRANT | phone → PC | `u32` id, `u64` output frames the phone has produced (after Sonic). The PC never plays past it. At least every 100 ms while it grows |
| `0x61` | RSTREAM_MISS | PC → phone | `u32` id, `str` form id, `u8` 1 not held, 2 can't decode, 3 no stems. The phone stops copying that form for the session and seeks to where it is, which opens a new stream that sends it inline |
| `0x62` | LIB_STEM_OFFER | PC → phone | `u32` offer, `str` song id, `str` form id, `u32` rate, `u8` channels (2), `u64` frames, `u64` bytes: separated vocals the PC holds (16-bit stereo PCM at the song's rate). Wired link only, a few offers at a time, one stem streamed at a time |
| `0x63` | LIB_STEM_REQUEST | phone → PC | `u32` offer, `u64` offset: send the stem from there (0 first; the kept `.part`'s length after a drop) |
| `0x64` | LIB_STEM_DATA | PC → phone | `u32` offer, `u64` offset, then the bytes (≤ 1 MiB), in order, one piece at most every 50 ms |
| `0x65` | LIB_STEM_END | phone → PC | `u32` offer, `u8` 0 stored / 1 cancelled / 2 no room, `str` reason (the phone's short words for a decline, "not on the cable", "nothing keeps vocals here"; empty from an older phone). Stored: not offered again; 1 or 2: skipped for this connection |

Render streams share stream ids with `0x10`–`0x16`: STREAM_PLAY, PAUSE, GAIN, DRAIN, CLOSE and STATUS apply to them
unchanged; in STATUS, a render stream's received frames are the frames granted.

## Render streams (connected playback from the PC's copy)

The phone's player and processor chain keep running as they do, so Mix, Sing, the clock, the queue and transitions
keep working as before; only the audio's *content* comes from the PC's copy.

1. **`RenderTrace`** (one per player) hears, from `EdgeSilenceProcessor` (main) and `ShiftProcessor` (tail) — the last
   processors that change frame counts — runs of `emitted(mediaId, formId, sourceFrame, frames)` and `silence(frames)`,
   and positional events from the hooks: the song gain from the normalizer, speed and pitch from the chain.
2. **`BridgeRenderTap`**, last in both lists, counts pre-Sonic frames (everything between the edges/shift and the tap is
   1:1). A run is *copyable* when the PC holds its form (inventory from LIB_HAVE), it isn't live, an episode with Media3's
   skipper on, or (with Sing) a song the PC has no stems for. Copyable runs become `PIECE copy`; the rest `PIECE inline`
   with the processed pre-Sonic PCM as FLAC. Falling back happens per run, inside one stream.
3. **`BridgeAudioOutput` in render mode** takes PCM as today (`min(want, room)`), drops it, and advances the GRANT. The
   position from the PC's played frames, DRAIN/ENDED, parking and stalls stay as they are.
4. **Live settings** (EQ, headphone EQ, spatial, chain volume, Sing level) go as `FX now`; the PC renders only about
   0.5 s ahead of what it plays, so they're heard within about 0.5 s (today: up to the 8 s buffer).
5. **The PC's `RenderPipeline`** per stream: copy pieces → FFmpeg decode (seek, `decoder_offset`) → SingMix (the PC's
   stems by source frame) → ParametricEq → Spatial → Normalizer (gain, glide, volume, limiter) → BridgeEffects; inline
   pieces skip the chain; then Sonic (a port of Media3's `Sonic.java`, Apache-2.0) → `StreamBuffer.Append`, never past
   the grant. At DRAIN it pads or trims to the grant, so the played frames reach it exactly.
6. **Seeks and skips** open a new stream as today; the PC starts on 250 ms (rendered here) instead of 1 s. Mix: the two
   players are two render streams; crossfade gains stay STREAM_GAIN; beat-matching speed is a positional `FX 7`.

**Not exact:** decoders' lowest bits (AAC, Opus); gapless placement where the offset can't be measured (those play
inline); 24-bit files (the phone's chain is 16-bit, the PC renders in float); Sing (the PC's own stems, better); EQ, bass
and loudness boost (the bridge's approximation, as today's bridged sound); Sonic's frame counts after speed changes
(absorbed by the grant and DRAIN); Media3's episode silence skipper and music videos' audio (inline); Android's system
spatializer and Dolby (not in today's bridged sound either).

## The player on the PC

- `IPlayerBackend` (Core): catalog, queue, now playing, lyrics, commands, song actions, snapshots. `PhoneBackend` wraps
  today's mirrors; `LocalBackend` reads `library.db` into the same `CatalogSnapshot`/`ListSnapshot`, so `LibraryView`'s
  tabs, pills, lists and search work unchanged (search by FTS5). Tabs: Liked, Playlists, Downloads, Local files, Albums,
  Artists, Episodes.
- `LocalPlayer` uses the same `RenderPipeline` and WASAPI path, its own clock. Queue, shuffle, repeat, play next, add to
  queue; crossfade (two streams, equal-power, length and curve from LIB_SOUND); normalization (`gainFor` ported, on the
  stored LUFS and peak, albums grouped by album id); skip silence (EdgeSilence's decision ported); Sing (the PC's stems,
  separated on demand); speed and pitch (Sonic). Not in v1: sleep timer, headphone EQ.
- Lyrics: `LyricsView` shows the stored LYRICS/LYRICS_EXTRA; offline word timing from the C# AlignRepair port until the
  phone sends its final version.
- The phone opening a stream pauses local playback (its queue kept). The window says "On this PC" or "From <phone>".

## Lyrics timed on the PC

- **The phone sends ahead** (LIB_LYRICS): the display LYRICS and EXTRA, `lyricsHash` of `enhancementSource`, `audioKey`,
  language, `wants` (0 when the phone already has a current `pc:` record for these keys), and the exact plan `alignOnPc`
  would send (spoken and clean units). It keeps that plan (by song id and plan hash): readings depend on the furigana
  dictionary and the listener's choices, so they can't be rebuilt safely later.
- **The PC** decodes its copy, separates first when `wants` is 2, resamples to 16 kHz mono, aligns by readings and, when
  they differ, as written (the same engine), and keeps the raw answers, the 20 ms RMS envelope, the engines' versions and
  the fingerprint. For its own display it runs the C# port of the phone's tail.
- **Delivery.** `LIBRARY` says results are waiting; the phone asks (`LIB_RESULT_REQUEST`), finishes them with the same
  tail as today (`PcAlignFinish.finish`, refactored out of `alignOnPc`, with RMS overloads of `AlignRepair.voiced` and
  `AlignmentQualityCheck.evaluate`), and stores an `AlignmentRecord` (`modelVersion` = `pc:` + aligner; `audioFingerprint`
  = the PC's, equal to the phone's since the bytes are the same).
- **Conflicts:** stale (dropped) if the lyrics hash isn't the current `enhancementSource`'s, the audio key differs, the
  fingerprint conflicts, or the plan is gone; the phone's own kept if it has a valid `pc:` record newer than the result
  or one the listener asked for; otherwise replaced. Then `overlayChanged()`, and LIB_LYRICS goes back with the final words.
- **Stems** the PC separates for this (and for a phone's job) are kept (capped) and sent to the phone when it connects:
  see "Delivery to the phone" below.

## Delivery to the phone

Both kinds of work the PC did while the phone was away reach it on its own, over the cable, with no button needed:
**timed lyrics** as soon as they exist (the store's `Changed` resends LIBRARY, whose "results waiting" makes the phone
ask), and **separated vocals** as soon as a wired phone connects (and whenever stems are added), a few offers at a time.

- **Vocals** (`LIB_STEM_OFFER`/`REQUEST`/`DATA`/`END`): the PC offers the stems its store holds and the phone hasn't
  fetched yet, for songs the library still has (removed ones are never offered). The phone answers with the offset to
  send from (0 first), writes the pieces to a `.part` beside its enhancement store, and once whole stores them as the
  song's vocals (`StemStore.Meta` as the phone's own separations write it: the song's rate, its frames, complete,
  method `PC`) and offers them to Sing, which takes them in place of the phone's own. A drop resumes from the kept
  `.part`'s length on the next connection. Only the vocals travel: Sing's mix takes the voice out of the song with
  them, so no instrumental file is needed. Offers go only on a link that is already the cable (never beside WELCOME,
  which can come before the wired connector is up) and are tried again every 60 s while any wait; one the phone
  declines is offered again after 5 minutes, one it had no room for not again in that session.
- **Pause / Continue** (LIB_CONTROL 5/6): Pause stops the phone asking for timed lyrics and stops the stem stream after
  the piece in flight; Continue asks again and carries the stem on from that offset. Both are on the bridge's window.
- **The window** has "Send to the phone" beside "Time lyrics…" (enabled when a phone is connected and something is
  waiting: timed lyrics or vocals), with two lines and bars: "Timed lyrics to the phone: 12 of 40 songs" (the batch's
  size when the phone connected, grown if a result is timed meanwhile, one per LIB_RESULT_ACK) and "Vocals to the phone:
  <song> — 42% of 38 MB" while a stem goes (bytes sent of its size). "Send to the phone" resends LIBRARY and offers the
  stems again (a manual retry of what a session skipped).

## The sync

- **Phone (`PcLibrarySync`, its state kept per PC library id; the forms' hashes and can't-decode ones in their own
  `known-<id>.json`, so a run's state reset never makes every file be hashed again):** listing (liked, downloads, local files, every
  playlist, episodes and videos in them) into a manifest (song id → form, details revision, lyrics hash); comparing with
  the PC's inventory (LIB_HAVE pages): details where they changed, the file where the form is missing or different and
  the audio is on the phone, lyrics where the hash changed, LIB_REMOVE for songs in no list; lists always. Sending one
  song at a time (never a new download): its bytes read where they are — a file as it is, a finished download or a
  wholly cached song read straight from ExoPlayer's cache at an offset (no scratch copy), one read per byte — SHA-256,
  LIB_FILE → ACK (resume offset) → DATA, then cover and lyrics; downloads and local files first. Lossless forms send no
  energy envelope (the PC places them at offset 0); a run ends with one log line: songs, MB and the average MB/s.
- **Pause** finishes the current piece and stops; **losing the cable** waits ("waiting for the cable"), cursor kept; **an
  app restart** resumes from the kept cursor and the PC's `.part` offsets; **cancel** drops the plan (complete files
  stay, `.part` files go). The bridge's buttons send LIB_CONTROL; the phone has a card in Settings → PC audio.
- **Incremental:** later runs only send differences. A light check runs on each wired connection (inventory revision).
- **Progress** on both sides (songs and bytes). **Disk:** an estimate before starting; the cap (state 2 pauses the run);
  stems capped separately (10 GB). **Removed songs:** hidden at once, files deleted after 30 days unless they come back.
- **Decode check** on the PC before DONE, beside the receiver (pipelined): the first 2 s decoded (and for lossy formats
  the last 2 s too); the phone's first-second energy envelope cross-correlated (±50 ms) for `decoder_offset`; a file that
  won't decode or whose offset can't be found plays inline. Lossless formats (FLAC, WAV, AIFF, ALAC) are placed at
  offset 0 after the head decodes: the tail is never read.

## Work packages

Each owns its files; the shared ones are touched only in package 0, and later packages plug in through its seams.

| Package | Owns | Builds | After | Tests |
| --- | --- | --- | --- | --- |
| 0 Protocol and seams | the protocol sections of docs, `BridgeProtocol.kt`, `Messages.cs`, `MessageCodec.cs`, `ProtocolTests.cs`; an extension registry in `BridgeServer.cs`, a handler map in `PcBridge.kt`; flags bit 0; `LibraryContracts.cs`/`.kt` | every message record and codec; interfaces `ILibraryStore`, `IAudioFileDecoder`, `IRenderPipeline`, `IPlayerBackend` | — | round trips; an older reader skips them |
| 1 PC store | `Core/Library/LibraryStore.cs`, `LibraryPaths.cs`, `Schema.sql`, Microsoft.Data.Sqlite | SQLite, FTS, transactions, the cap | 0 | upsert, list replace, search, removal grace, crash mid-transaction |
| 2 PC decoding | `Core/Media/FfmpegDecoder.cs`, `DecodeProbe.cs`, `Fingerprint.cs`, FFmpeg in `build.ps1` | sample-accurate seek, offset probe, fingerprint port | 0 | Opus/WebM, AAC/M4A with an edit list, LAME MP3, FLAC fixtures; fingerprint vectors from a Kotlin test |
| 3a DSP fixtures (phone) | `app/src/test/.../DspGoldenFixtures.kt` → `pc-bridge/tests/fixtures/dsp/*` | input/output PCM of Normalizer, Spatial, ParametricEq, BridgeEffects, Sonic, Sing | 0 | itself |
| 3b DSP ports (PC) | `Core/Dsp/*.cs` | Sonic, Biquad, ParametricEq, Spatial, Normalizer, BridgeEffects, SingMix, EdgeSilence, GainFor | 0, 3a | within 1 LSB at 16 bits; Sonic's frame counts equal |
| 4 PC render streams | `Core/Render/*.cs` | `0x5D`–`0x61`, grants, inline pieces, MISS | 0, 1, 2, 3b | never past the grant, DRAIN, piece switching, FX at a frame, STATUS |
| 5 PC sync receiver | `Core/Library/LibrarySyncServer.cs` | `0x4A`–`0x58`, resume, verify, decode check | 0, 1, 2 | resume after a drop, mismatch, no room, removal |
| 6a PC offline aligner | `Core/Library/OfflineAligner.cs`, `ResultDelivery.cs` | idle-time queue, separate + align, RMS, `0x5A`–`0x5C`, stems to the phone | 0, 1, 2, 5 | with a fake engine |
| 6b PC AlignRepair port | `Core/Enhance/AlignRepair.cs`, `AlignFinish.cs` | the PC's own word timing | 6a, 9 | equal to the Kotlin `finish()` on fixtures |
| 7 PC player and UI | `PrismaticaBridge/Local/*`, `MainForm.Library.cs`, the backend switch | the player, sync progress, Library settings (folder, cap) | 1, 3b, 4, 5 | queue, crossfade curve, screenshot smoke |
| 8 Phone sync | `bridge/PcLibrarySync.kt`, `PcLibraryUpload.kt`, `PcLibraryState.kt`, the Settings card, strings in every language | manifest, diff, run, persistence, controls, LIB_STATUS | 0 | manifest/diff/plan, resume cursor, piece sizes |
| 9 Phone lyrics plan and intake | `data/enhance/PcAlignFinish.kt`; `EnhancementService.kt` (the tail of `alignOnPc` moved out), RMS overloads in `AlignRepair.kt`/`QwenAligner.kt`, stored plans in `EnhanceStore.kt` | the plan for LIB_LYRICS; LIB_RESULT intake; conflict rules | 0 | the old tail and `finish()` give the same record; RMS overloads equal the audio versions; staleness |
| 10 Phone render mode | `bridge/RenderTrace.kt`, `BridgeRenderTap.kt`; `BridgeAudioOutput.kt`, `BridgeLink.kt`, `EdgeSilenceProcessor.kt`, `ShiftProcessor.kt`, `NormalizerProcessor.kt`, `PlaybackService.kt` (the chains), `PcBridge.kt` (through the seam) | render streams on the phone | 0 | trace (edges, gapless, shift, speed events), output pacing and position, a loopback end to end |

Order: 0 → {1, 2, 3a, 8, 9, 10} → 3b → {4, 5} → {6a, 7} → 6b → together: docs, every test, a check on the device over
the cable.

## Risks

- FFmpeg and ExoPlayer may place frame 0 differently per container (the offset probe mitigates it; measured against the
  device's own decodes).
- Media3's internals: when `applyPlaybackParameters` takes effect against the tap's count, and whether a parameter change
  flushes the processors (the trace resets only when a new output opens).
- The phone still decodes and processes everything: it saves the encoding and the radio, not the decoding.
- Headphone EQ while bridging: which profile is active when the output is the PC.
- FFmpeg: size and licence notice. Disk: about 20 GB per 5,000 songs; stems capped.
- Plans depend on the furigana dictionary's state (hence kept).
- YouTube playlists over 2000 songs are cut; `likedShown` may filter some liked songs.
