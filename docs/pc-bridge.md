# PC audio bridge

Prismatica can play through a Windows PC: the phone keeps playing the queue and doing all of its own processing, and the
PC only receives the finished audio and plays it on its default output device (speakers, or earbuds connected to the
PC). The PC side is a small Windows app, **Prismatica Bridge** (`pc-bridge/`).

- The phone stays in charge: play, pause, skip, seek, the queue, Mix, Sing, the equalizer and every other setting are
  Prismatica's, on the phone. The PC shows what's playing and has buttons for play/pause, next, previous, shuffle and
  repeat, but they only ask the phone (COMMAND), which carries them out as its own buttons would.
- The audio leaves the phone after Prismatica's processing: normalization, the app volume and sleep fade, headphone
  EQ, Prismatica Spatial, Sing, speed and pitch, Mix's crossfades and the play/pause fades, and the equalizer, bass
  boost and loudness boost (see "Effects" below).
- It travels losslessly, as FLAC, at the sample rate, bit depth and channel layout Prismatica's pipeline produces.
  Nothing is resampled on the phone.
- The PC's volume is its own: the slider in Prismatica Bridge or the Windows Volume Mixer. The phone's volume keys
  don't change it.

## What was investigated, and why RFCOMM

| Option | Lossless? | Available to apps? | Verdict |
| --- | --- | --- | --- |
| A2DP (phone as source, PC as speaker: Windows 10 2004+ `AudioPlaybackConnection`) | No. SBC/AAC/aptX/LDAC are all lossy codecs (LDAC 990 kbps is still lossy), and the codec is chosen by the OS stacks | Yes | Rejected: lossy, the volume follows the phone, no control over buffering |
| Bluetooth Classic L2CAP (connection-oriented channel with a dynamic PSM) | Could be | **Android:** no public API (`BluetoothDevice.createL2capChannel` is LE only; classic L2CAP sockets are hidden). **Windows:** no user-mode API; classic L2CAP needs a kernel-mode profile driver | Not possible without system privileges on both sides |
| BLE L2CAP CoC (`createL2capChannel`, API 29+) | Could be | **Android:** yes. **Windows:** no public API for L2CAP CoC | Not possible on Windows; LE throughput (~1 Mbit/s at best with 2M PHY) is also marginal for FLAC |
| **Bluetooth Classic RFCOMM** (SPP-style stream with a custom service UUID) | **Yes**: an ordered, reliable byte stream (baseband ARQ + L2CAP), so FLAC arrives bit-exact | **Android:** `createRfcommSocketToServiceRecord`. **Windows:** Winsock `AF_BTH`/`BTHPROTO_RFCOMM` with `WSASetService` for the SDP record (works in any desktop app, no packaging) | **Chosen** |

RFCOMM limits that shape the design:

- **Throughput.** EDR's raw rate is 2–3 Mbit/s; RFCOMM in practice gives about 0.7–2 Mbit/s and varies a lot with
  distance, Wi-Fi on 2.4 GHz, and what else the PC's radio is doing. If the PC is also sending A2DP to Bluetooth earbuds,
  both links share one radio. CD-quality stereo is 1.41 Mbit/s as PCM and usually 0.6–1.0 Mbit/s as FLAC, so it fits
  with room to spare; 96 kHz stereo needs roughly twice that and may not fit. FLAC is therefore not optional: it is what
  makes lossless fit at all.
- **Stalls.** Interference can stop the flow for a second or more, so the PC keeps a large buffer (up to 8 s ahead by
  default) and starts playing once it has 1 s.
- **Disconnects are slow to detect.** The Bluetooth supervision timeout can take up to 20 s, so both sides also send
  keepalives and give up after 15 s of silence.
- **Pairing.** RFCOMM to a custom UUID needs the two devices to be paired (bonded) by the OS first. Prismatica lists the
  phone's paired devices; pairing itself happens in Android's or Windows' Bluetooth settings (both apps link there).
- **The last hop.** When the PC plays through Bluetooth earbuds, Windows encodes for them with whatever codec they use
  (SBC, AAC, aptX…), which is lossy. The bridge keeps everything up to the PC's output lossless; it can't change that hop.

## How it fits into Prismatica's playback

Media3 1.11's `DefaultAudioSink` hands its final PCM (after every `AudioProcessor`, including Sonic's speed and pitch)
to an `AudioOutput` built by an `AudioOutputProvider`. Prismatica's sinks (the main player's and Mix's tail player's) are
built with `BridgeOutputProvider`, which wraps the normal AudioTrack provider:

- With the bridge disconnected, it hands out the normal AudioTrack output: nothing changes.
- With the bridge connected, it hands out a `BridgeAudioOutput` instead: no AudioTrack at all. Each output is one
  **stream** to the PC. Its position is the PC's: what the PC has actually played. So Prismatica's position, lyrics, Mix's
  timing and the end of a song all follow what you hear on the PC, not a guess.
- Each player is its own stream, mixed by Windows exactly as Android mixes two AudioTracks. Mix's crossfades and
  beat-matching work unchanged: the volume Mix (and the play/pause fade, and ducking) sets on a player is sent to the
  PC and applied there when the audio plays, just as AudioTrack volume is applied on the phone.
- Switching between the phone and the PC happens through a seek to the current position, which makes the sink build a
  new output: the same thing that happens on every seek.

The transport is only a byte stream (`BridgeTransport`): Bluetooth RFCOMM today; a TCP socket (Wi-Fi) or USB later
needs only another transport, on both sides.

### Effects

Prismatica's equalizer (10 bands and preamp), bass boost and loudness boost are Android audio effects attached to the
AudioTrack's session, so they never touch the PCM. While the bridge is playing, `BridgeEffectsProcessor` applies the same
settings in the PCM instead: the 10 bands as peaking filters at the same frequencies, the preamp as gain, bass boost as a
low shelf, loudness boost as gain, followed by a peak limiter at −1 dBFS like the one Prismatica sets on Android's
DynamicsProcessing. It is the same EQ curve, not bit-identical to Android's own effect engine (which differs between
phones anyway). Android's system spatializer and OEM effects (Dolby) belong to the phone's output and are not part of
the bridged audio.

### Formats

The stream carries whatever format Prismatica's pipeline produces. Today that is 16-bit PCM: the processor chain runs in
16-bit, and a 24-bit file is reduced to 16-bit by the pipeline before any of Prismatica's processing (that is how
Prismatica plays on the phone too). The protocol and encoder also handle 24-bit and float output (float becomes 24-bit
FLAC; FLAC has no float), so a future higher-resolution pipeline needs no protocol change. Sample rate and channel count
are kept as they are, up to 8 channels.

On the PC, each stream is opened in WASAPI shared mode as 32-bit float at the stream's own sample rate. Windows
converts only what differs from the device's own format: if the device runs at the song's rate, no resampling happens
anywhere. Setting the output device's default format (Sound settings → device → Advanced) to the rate you listen to
most avoids Windows' resampler.

### Connection loss and resume

- While connected, the phone sends at most 8 s ahead of what the PC has played (less if the PC asks for less).
- The PC starts a stream once it has 1 s buffered. If it runs dry it stops counting played audio and waits for 1 s
  again, so the phone's position never runs past what was heard.
- When the link is lost while playing, Prismatica pauses, keeps the queue, and moves back to the last position the
  PC confirmed playing. Nothing is skipped; what the PC played after its last report (up to about 5 s, when the link
  dies silently, see "Link stall") may be heard again.
- The phone retries the connection on its own (after 1, 2, 5, 10, 15, 30, 60 s, then every 2 minutes, to spare the
  battery and the phone's own Bluetooth audio; "Connect now" tries at once). When it reconnects, playback resumes, but
  only if it was the bridge that paused it. Any pause or play you do in between cancels the resume.
- Turning the bridge off on the phone (or picking one of the phone's own outputs) brings the music back to the phone,
  playing on as it was. Pressing Disconnect on the PC pauses it; neither waits to resume, and the PC isn't called again
  until you connect.

### Latency

Reliability comes first, so the PC keeps up to 8 s ahead. Play, pause and volume act at once (they're messages, not
audio in the queue), and the position on the phone is what the PC has played. But anything that starts a new stream
waits for the PC to have 1 s buffered: a seek, a skip, and a change of sample rate between two songs (which also waits
for the previous song to finish on the PC) take about a second, or more on a slow link. Two songs at the same rate play
on without a gap.

## Protocol (version 1)

All integers are little-endian. `str` is a `u16` byte length followed by that many bytes of UTF-8. `f32` is an IEEE 754
single. The transport is an ordered, reliable byte stream.

### Transport

- Bluetooth RFCOMM. The PC advertises the service by SDP:
  - Service class UUID: `b8f1d1a4-5e3c-4c0e-9a3b-7d2f6c41e9a7`
  - Service name: `Prismatica Audio Bridge`
  - The phone connects (`createRfcommSocketToServiceRecord`, authenticated and encrypted, which needs the devices to
    be paired).
- TCP (for testing, and Wi-Fi later): the PC listens on port `47820` only when started with `--tcp [address]`
  (default address `127.0.0.1`).

### Messages

Every message is a 5-byte header, then the payload:

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 1 | `type` |
| 1 | 4 | `length`: payload bytes, `u32`, at most 4 MiB (8 MiB would mean a broken stream: close it) |
| 5 | `length` | payload |

A receiver skips message types it doesn't know (it has the length), so later versions can add messages.

| Type | Name | Direction | Payload |
| --- | --- | --- | --- |
| `0x01` | HELLO | phone → PC | `"PRSM"` (4 ASCII bytes), `u16` protocol version (1), `u16` flags (bit 0: the phone speaks library sync and render streams, `0x4A`–`0x65`; an older phone sends 0), `str` phone name, `str` app version |
| `0x02` | WELCOME | PC → phone | `"PRSM"`, `u16` protocol version, `u16` flags (bit 0: the PC speaks library sync and render streams, set only while its library is there to answer; an older PC sends 0), `u32` max buffer ms (how far ahead the phone may send), `str` PC name, `str` app version |
| `0x03` | BYE | both | `u8` reason, `str` message. Reasons: 0 normal, 1 disconnected by the user on that side (don't retry), 2 replaced by a newer connection, 3 unsupported version, 4 shutting down (retry later) |
| `0x04` | PING | phone → PC | `u64` token |
| `0x05` | PONG | PC → phone | `u64` the same token |
| `0x06` | OUTPUT | PC → phone | `str` output device name, `u32` its sample rate, `u16` its channel count, `u16` its bits per sample (32 for float). Sent after WELCOME and whenever the default output changes |
| `0x07` | LOG | phone → PC | `str` a line for the PC's log: the phone's view of the link (sent every 10 s while streaming; some phones keep no app logs) |
| `0x08` | NOW_PLAYING | phone → PC | `str` title, `str` artist, `str` album, `u8` flags (bit 0 playing, bit 1 shuffle on, bit 2 has a next song, bit 3 has a previous song or position to go back to), `u8` repeat (0 off, 1 all, 2 one), `u32` duration ms (0 unknown or live), `u32` position ms when sent: what the PC has played (the phone's position is the PC's); then `str` song id (added later: a reader ignores it if missing). After WELCOME, whenever any of it changes, when a stream starts playing on the PC, and every 10 s while playing. The PC moves the position on from it only while one of its streams is actually playing (not buffering, starved, paused or stalled), so its clock never runs ahead of what's heard. An empty title: nothing playing Then (added later; absent from older phones) `u8` flags: bit 0 liked, bit 1 marked Not for me, bit 2 Sing on, bit 3 Sing can be used (its engine is on the phone and the song isn't live or an episode); `u8` Sing's level 0–100; `i8` Sing's key in semitones; `i32` the lyrics' offset for this song in ms (as COMMAND 20 sets it). |
| `0x09` | COMMAND | PC → phone | `u8` command: 1 play/pause, 2 play, 3 pause, 4 next, 5 previous, 6 shuffle on/off, 7 repeat (off → all → one → off), 8 seek to (then `u32` position ms), 9 seek by (then `i32` ms, negative back), 10 play a queued song (then `u32` queue index and `str` uid: the phone plays the song with that uid, at that index if it's still there), 12 play from a list (then `str` list id, `u32` position, `str` key, `u8` how: 0 play the list from this song, as tapping it in that screen does; 1 play this song next; 2 add it to the end of the queue; 3 shuffle the whole list, as the list's Shuffle button in Prismatica does: position and key are ignored (send 0 and an empty key), and the phone loads the list first if it hasn't yet), 13 like (then `u32` 1 like, 0 not), 14 Not for me (then `u32` 1: marked, and the next song plays, as the player's button; 0: undone), 15 remove a queued song (then `u32` queue index and `str` uid, as 10; never the song playing), 16 clear the queue after the song playing (as Up next's Clear: the song playing and those before it stay), 17 Sing on or off (then `u32` 1 or 0; the phone's vocal removal and key change are in the audio the PC gets), 18 Sing's level (then `u32` 0–100: 0 the voice out, 100 the whole song), 19 Sing's key (then `i32` semitones, −6…+6), 20 the lyrics' offset for this song (then `i32` ms, ±120000, positive shows them earlier; 0 none; the phone sends LYRICS again with it), 11 move a queued song (then `u32` queue index and `str` uid of the song, `u32` queue index and `str` uid of the song it goes beside: it takes that song's place in the play order, the others moving along by one, as a drag in Prismatica's Up next does; shuffled, only the play order changes). The PC only moves songs still to come, to places still to come. The phone carries it out as if pressed in Prismatica (its fades, Previous's setting, its shuffle) and answers with NOW_PLAYING; a phone that doesn't know the command ignores it |
| `0x0A` | QUEUE | phone → PC | `u32` version, `u32` count, `u32` current (position of the song playing, or 0xFFFFFFFF with none). The queue in play order (what plays after, following shuffle), as Prismatica's Up next shows it: songs played, the one playing, songs to come. The version changes whenever the list itself changes (added, removed, moved, reshuffled), not when the queue only moves on. Sent after WELCOME and on every change, at most every 100 ms, ahead of audio (it's small) |
| `0x0B` | QUEUE_ITEMS | phone → PC | `u32` version, `u32` first (position), `u16` n, then n times: `str` uid (stable while the song stays in the queue), `u32` queue index (Prismatica's own, for COMMAND 10), `str` title, `str` artist, `u32` duration ms (0 unknown). At most 25 items a message. Items of an old version are dropped |
| `0x0C` | QUEUE_REQUEST | PC → phone | `u32` version, `u32` first, `u16` count (at most 100): the PC wants these positions (scrolled into view). The phone answers with QUEUE_ITEMS of its current version (and QUEUE first if the version changed) |
| `0x30` | LISTS | phone → PC | `u32` version, `u16` n, then n times: `str` list id, `u8` kind (1 library songs, 2 downloads, 3 local files, 4 playlist, 5 search results), `str` title, `u32` count (0xFFFFFFFF not known yet). The lists the PC can show as tabs, in the app's order. Kind 6 is a page opened from search (an album, artist, playlist or show, see OPEN): one at a time, replaced by the next. Kind 9 is `add:targets`, the playlists a song can be added to (as Prismatica's Add to playlist lists them: your Prism playlists, then your YouTube Music ones when signed in), not shown as a tab: the PC loads it for its Add to playlist menu. Kind 7 is a pill of Library (Playlists, Songs, Albums, Artists, History: `lib:playlists`, `lib:songs`, `lib:albums`, `lib:artists`, `lib:history`), kind 8 a section of Home as the listener arranged it (every section shown, in the phone's order, YouTube Music's shelves added by themselves after: `home:made_for_you`, `home:quick_picks`, else `home:` and the section's key, e.g. `home:local:recent`, `home:yt:shelf:mixed for you`), each titled as on the phone: the PC shows each kind as one tab with these as its pills, in LISTS order. Their rows are songs or pages (Library's playlists, albums and artists, Made for you's mixes) as LIST_ITEMS says. Then (added later; absent from older phones) search's pills: `u8` n, then n times `str` pill id, `str` label, in the listener's order on the phone; the first is the one search starts on. Then (added later) `str` the Library pill the phone opens on (its setting): Library's tab starts there; Home's starts on its first. Ids: `TOP`, `SONGS`, `VIDEOS`, `ALBUMS`, `ARTISTS`, `FEATURED_PLAYLISTS`, `PLAYLISTS`, `PODCASTS`, `EPISODES`, `LIVE`, `PHONE` (the music on the phone: its files and downloads). After WELCOME and when lists come, go or are renamed, at most every second. Counts here are a hint; LIST_INFO has the truth |
| `0x31` | LIST_INFO | phone → PC | `str` list id, `u32` version, `u32` count. A list's length and version (changes when its songs change). In answer to LIST_REQUEST, and when a list the PC has asked for changes. Then (added later) `str` the filter it answers for (empty: the whole list); a PC drops an answer for a filter it no longer shows |
| `0x32` | LIST_ITEMS | phone → PC | `str` list id, `u32` version, `u32` first, `u16` n (at most 25), then n times: `str` key (the song in this list), `str` title, `str` artist, `u32` duration ms, `u8` flags (bit 0 explicit, bit 1 downloaded, bit 2 not a song but a page that opens: bits 4–6 say what, 1 album, 2 artist, 3 playlist, 4 podcast show; its key is the page's id, its "artist" what the phone shows under it, duration 0). Then (added later) `str` the filter, as LIST_INFO's. Positions are within the filtered list |
| `0x33` | LIST_REQUEST | PC → phone | `str` list id, `u32` version the PC has (0 none), `u32` first, `u16` count (at most 100), then (optional) `str` filter: only the songs with every typed word in their title, artist or album, as the phone's own search of a list finds them (the best first). The phone answers LIST_INFO, then LIST_ITEMS of its current version, for that filter. Loading a playlist may take the phone a moment (it may come from YouTube Music) |
| `0x34` | SEARCH | PC → phone | `u32` query id, `str` query (empty: clear), then (optional) `str` pill id (from LISTS; absent: `SONGS`). The phone searches as its Search screen does with that pill and puts the results in the list `search` (kind 5), announcing it in LISTS with the query as its title; its LIST_INFO and the first page follow by themselves. Results of the pills for albums, artists, playlists and shows (and among `TOP`'s) are pages (LIST_ITEMS bit 2) |
| `0x37` | OPEN | PC → phone | `str` list id, `u32` position, `str` key: a page in a list (LIST_ITEMS bit 2) is opened. The phone loads its songs (an artist: its songs shelf; a show: its episodes) into the list `open` (kind 6) titled with the page's name, announces it in LISTS, and sends its LIST_INFO and first page. Playing from it is COMMAND 12 on `open` |
| `0x38` | LYRICS_EXTRA | phone → PC | `str` song id, `u8` romanization (0 none, 1 shown beside each line, 2 shown instead of it), `u8` 1 when beside means over the line (else under), `u16` n, then n times `u16` line, `str` its romanized text, `u16` words, per word `u32` start, `u32` end, `str` text, then `u16` background words, the same (the romanized words keep the line's timing: they're sung as the original's). Then `u16` n, then n times `u16` line, `u16` spans, per span `u16` start, `u16` end (UTF-16 units of the line's text as LYRICS sent it, end exclusive), `str` reading: furigana, drawn over that range (a kanji run). Worked out by the phone as it shows them (its settings for romanization and furigana, its choice for the song): after LYRICS (it may take a moment: a dictionary), and again when those change. Instead of the line: no furigana Then (added later) translations, when the phone translates lyrics (its setting): `u16` n, then n times `u16` line, `str` the line's translation, shown beside it as the romanization is (over or under, as the flag says). The phone may send LYRICS_EXTRA twice for a song: without translations first, then with them (they come from the network). |
| `0x39` | SONG_ACTION | PC → phone | `str` list id (a list's, `queue` for a queued song, `now` for the song playing), `u32` position, `str` key (the row's key; a queued song's uid; `now`: empty), `u8` action, `str` argument. Actions, as in Prismatica's song menu: 1 start a radio from it; 2 go to its artist (the first that has a page; opens the list `open` with the artist's songs, as OPEN does); 3 go to its album (opens `open`); 4 more from this artist and 5 more from this album (a few of its songs play next, as Prismatica's "More from"); 6 playlists with this song (YouTube Music's playlists that have it, opened as `open`, pages); 7 add to playlist (argument: a playlist id from the list `add:targets`); 8 add to a new playlist (argument: its name). The phone says how it went with NOTICE |
| `0x3F` | SONG_ACTIONS | PC → phone | `str` list id (as SONG_ACTION's; `queue` for queued songs), `u8` action, `str` argument, `u32` n, then n times `u32` position, `str` key (a queued song: its queue index and uid). One action for several songs picked together on the PC: 7 add to playlist and 8 add to a new playlist (as SONG_ACTION's), 9 play next, 10 add to the end of the queue, 11 sync lyrics (argument `all`: every song that has lyrics; `unsynced`: only those whose lyrics aren't timed word by word; the phone looks at each song's lyrics first and leaves out songs without any, then queues the rest as its own batch does, vocals first where that's its setting), 12 remove from the queue (never the song playing). Sync lyrics also comes for one song. The phone says how it went with NOTICE |
| `0x3A` | NOTICE | phone → PC | `str` text: a short message for the listener ("Added to Road trip", "Couldn't reach YouTube Music"), shown for a few seconds |
| `0x3B` | LYRICS_SOURCES_REQUEST | PC → phone | `str` song id (empty: the song playing). The phone looks for the song's lyrics in each of its sources (as Prismatica's lyrics source sheet) and answers LYRICS_SOURCES, again as each source answers |
| `0x3C` | LYRICS_SOURCES | phone → PC | `str` song id, `str` the source shown (its id; empty: none), `u16` n, then n times `str` source id, `str` its name, `u8` what it has: 0 not looked yet, 1 looking, 2 nothing, 3 plain, 4 synced by line, 5 synced by word; `u8` 1 when censored. In the listener's order of sources |
| `0x3D` | LYRICS_SOURCE | PC → phone | `str` song id, `str` source id: these lyrics for the song from now on (kept on the phone, as a choice in Prismatica). The phone sends LYRICS and LYRICS_EXTRA again |
| `0x3E` | COVER | phone → PC | `str` song id, then the rest: a JPEG, square, at most 256 px (about 10–20 KB). Once a song plays on the PC (after its start buffer), or at once while nothing plays; one per song, and again to a new connection. No JPEG (nothing after the id): no cover |
| `0x35` | LYRICS_REQUEST | PC → phone | `str` song id (from NOW_PLAYING; empty: the song playing). The PC shows lyrics: the phone answers LYRICS, and sends LYRICS again by itself when the song changes, until LYRICS_REQUEST with `str` "-" (lyrics hidden) |
| `0x36` | LYRICS | phone → PC | `str` song id, `u8` kind (0 none, 1 plain, 2 synced by line, 3 synced by word), `str` source, `i32` offset ms (the listener's lyric shift, to add to line and word times), `u16` lines, then per line: `u32` start ms, `u32` end ms, `str` text, `u8` flags (bit 0 a gap between parts, bit 1 sung on the other side), `u16` words, per word `u32` start, `u32` end, `str` text, then `u16` background words, per word the same. Then (added later; a reader ignores it if missing) the words timed in parts (syllables or characters, as Prismatica fills Japanese or Chinese lyrics): `u16` n, then n times `u16` line, `u16` word, `u8` 1 for a background word, `u16` parts, per part `u32` start, `u32` end, `u16` length (UTF-16 units of the word's text; the parts cover it exactly). Sent after audio, in one message (a song's is about 10 KB) |
| `0x10` | STREAM_OPEN | phone → PC | `u32` stream id, `u8` codec (1 = FLAC, 2 = Opus), `u32` sample rate, `u8` channels (1–8; Opus 1–2), `u8` bits per sample (16 or 24; Opus: 16), `u32` channel mask (WAVE `SPEAKER_*` bits; 0 = the default for the channel count), `u32` start threshold ms, `f32` initial gain; Opus only: `u32` pre-skip (decoded frames to drop at the stream's start). A receiver ignores bytes after the fields it knows |
| `0x11` | STREAM_AUDIO | phone → PC | `u32` stream id, `u64` first frame (index within the stream, from 0), `u32` frame count, then FLAC: exactly one FLAC frame (the rest of the payload); Opus: `u16` packet count, then per packet `u16` length and the packet |
| `0x12` | STREAM_PLAY | phone → PC | `u32` stream id |
| `0x13` | STREAM_PAUSE | phone → PC | `u32` stream id |
| `0x14` | STREAM_GAIN | phone → PC | `u32` stream id, `f32` linear gain (0 = silent, 1 = unchanged) |
| `0x15` | STREAM_DRAIN | phone → PC | `u32` stream id. No more audio follows: play what is buffered, then report ENDED |
| `0x16` | STREAM_CLOSE | phone → PC | `u32` stream id. Stop at once and discard it |
| `0x20` | STATUS | PC → phone | `u32` count, then per stream: `u32` id, `u64` played frames, `u64` received frames, `u8` state, `u32` underruns |
| `0x40` | ENGINE | PC → phone | The PC's lyrics engine ("Lyrics enhancement on the PC"): `u8` state (0 not set up, 1 setting up, 2 starting, 3 ready, 4 failed), `u8` what it does (bit 0 separate vocals, bit 1 time lyrics; 0 unless ready), `str` the separator's version, `str` the aligner's version, `str` a line for the listener (the GPU, or what failed). Sent after WELCOME and whenever it changes, only on the wired link: jobs are taken only there |
| `0x41` | JOB | phone → PC | `u32` job id (the phone's, unique within the connection), `u8` kind (1 separate, 2 align), `u32` sample rate, `u8` channels (1 or 2), `u64` frames of audio to come. Align adds `u16` pieces, per piece `u32` from ms, `u32` to ms (the part of the song it's in, at most 5 minutes), `u16` units, per unit `str` what is sung (the phone's own units, as its aligner gets them). Then (both kinds, added later; a reader takes it as absent when nothing follows) `str` the song ("Title — Artist"), for the PC's window |
| `0x42` | JOB_AUDIO | phone → PC | `u32` job id, `u64` first frame, then 16-bit little-endian interleaved PCM, whole frames, at most 1 MiB. In order, after audio streams. The job starts once the last frame is in |
| `0x43` | JOB_CANCEL | phone → PC | `u32` job id. The PC stops it (between pieces of work) and answers JOB_DONE 2 |
| `0x44` | JOB_PROGRESS | PC → phone | `u32` job id, `u8` stage (1 waiting for the engine, 2 working, 3 sending the result), `f32` 0–1 within the stage |
| `0x45` | JOB_STEM | PC → phone | `u32` job id, `u8` stem (1 vocals, 2 the rest: the instrumental), `u64` first frame, then 16-bit PCM at the job's rate and channels, at most 1 MiB. Each stem whole, in order, exactly the job's length |
| `0x46` | JOB_ALIGNED | PC → phone | `u32` job id, `u16` pieces (as JOB's), per piece `f32` confidence (0–1: how sure the model was, the mean of its chosen timestamps' probabilities), `u16` units, per unit `u32` start ms, `u32` end ms in song time (a unit it couldn't place: both the piece's start). Then (added later; absent from older PCs) per piece `u16` units and per unit `u8` how sure the model was of it, 0–255 for 0–1 (its start's and end's chosen probabilities, averaged) |
| `0x47` | JOB_DONE | PC → phone | `u32` job id, `u8` result (0 done, 1 failed, 2 cancelled, 3 no engine), `str` why (empty when done). The last message of a job: after its stems or JOB_ALIGNED |
| `0x48` | ENHANCE_STATUS | phone → PC | What the phone's enhancement queue is doing, for the PC's window, whenever it changes (at most 4 a second) and to a new connection: `str` the song ("Title — Artist"; empty: none), `u8` the job (0 none, 1 lyrics, 2 vocals, 3 instrumental), `str` its step in words ("downloading the song", "decoding the song", "sending the song to the PC", "separating on the PC", "receiving the stems", "saving the stems", "timing the lyrics on the PC"…), `f32` how far 0–1 (negative: unknown), `u16` jobs done and `u16` jobs in all since the queue was last idle, `str` what's being got ready before jobs are queued ("Looking at lyrics: 12 of 50"; empty: nothing). Then (added later) `u8` 1 when the queue is paused (jobs are waiting and none will start until resumed). All empty and 0: idle |
| `0x49` | ENHANCE_CONTROL | PC → phone | `u8` 1 pause (the job running finishes, nothing new starts), 2 resume, 3 cancel (every job waiting, and the one running, stopped where it is; a batch still looking at lyrics stops too). The phone's ENHANCE_STATUS follows |
| `0x4A` | LIBRARY | PC → phone | The PC's copy of the library: its id, state, disk and inventory revision. Payloads of `0x4A`–`0x65`: docs/pc-library-sync.md, "Protocol". Only between a phone and a PC whose HELLO and WELCOME both have flags bit 0 |
| `0x4B` | LIB_CONTROL | PC → phone | Start (with a scope), pause, resume or cancel the phone's sync run |
| `0x4C` | LIB_STATUS | phone → PC | How the sync run is going |
| `0x4D` | LIB_HAVE_REQUEST | phone → PC | A page of the PC's inventory, please |
| `0x4E` | LIB_HAVE | PC → phone | A page of what the PC holds |
| `0x4F` | LIB_LISTS | phone → PC | The synced lists |
| `0x50` | LIB_LIST_SONGS | phone → PC | Part of a synced list's songs |
| `0x51` | LIB_SONG | phone → PC | A song's details |
| `0x52` | LIB_FILE | phone → PC | A song's file is coming |
| `0x53` | LIB_FILE_ACK | PC → phone | Send it (from an offset), or not |
| `0x54` | LIB_FILE_DATA | phone → PC | Part of the file, only on the cable, after audio |
| `0x55` | LIB_FILE_DONE | PC → phone | The file is stored, or why not |
| `0x56` | LIB_ART | phone → PC | A song's cover, 512 px |
| `0x57` | LIB_LYRICS | phone → PC | A song's lyrics (LYRICS and LYRICS_EXTRA bodies) and what to time on the PC |
| `0x58` | LIB_REMOVE | phone → PC | Songs no longer in any synced list |
| `0x59` | LIB_SOUND | phone → PC | The phone's sound settings (JSON) |
| `0x5A` | LIB_RESULT_REQUEST | phone → PC | A lyrics result timed on the PC, please |
| `0x5B` | LIB_RESULT | PC → phone | A lyrics result timed on the PC (JOB_ALIGNED bodies and an RMS envelope) |
| `0x5C` | LIB_RESULT_ACK | phone → PC | What the phone did with it |
| `0x5D` | RSTREAM_OPEN | phone → PC | A render stream: the PC plays its own copy with the phone's effects; it shares stream ids, and STREAM_PLAY…CLOSE and STATUS, with `0x10` |
| `0x5E` | RSTREAM_PIECE | phone → PC | From a frame on, play a copy, silence, or inline audio (STREAM_AUDIO) |
| `0x5F` | RSTREAM_FX | phone → PC | Effects from a frame on, or now |
| `0x60` | RSTREAM_GRANT | phone → PC | How far the PC may play the stream |
| `0x61` | RSTREAM_MISS | PC → phone | The PC can't copy that form: the phone sends it inline |
| `0x62` | LIB_STEM_OFFER | PC → phone | Separated vocals the PC holds for a song (wired link only) |
| `0x63` | LIB_STEM_REQUEST | phone → PC | Send the stem from an offset (0 first, the kept part's length after a drop) |
| `0x64` | LIB_STEM_DATA | PC → phone | A piece of the stem, 16-bit stereo PCM (≤ 1 MiB) |
| `0x65` | LIB_STEM_END | phone → PC | Stored, cancelled or no room |

Stream states in STATUS: 0 BUFFERING (not started yet), 1 PLAYING, 2 PAUSED, 3 ENDED (drained and fully played),
4 STARVED (ran dry while playing; waiting for the start threshold again).

### Session

1. The phone connects and sends HELLO. The PC answers WELCOME, then OUTPUT. A PC that doesn't support the version
   sends BYE 3 and closes.
2. A new connection that completes HELLO replaces the current one: the PC sends BYE 2 on the old one and closes it.
3. The phone sends PING every 1 s while any stream is open, otherwise every 4 s; the PC answers each with PONG. The PC
   sends STATUS every 100 ms while any stream is playing or trying to (PLAY received and not paused: BUFFERING with
   play asked for, PLAYING, STARVED). Otherwise (no streams, or all of them paused or ended) it sends STATUS only when
   something in it changed, at most every 100 ms, and one more (possibly empty) when the last stream closes. A paused
   or idle link doesn't keep the phone's radio awake.
4. Either side closes the connection after 15 s without receiving any message.
5. Link stall: if the PC has received nothing for 5 s while a stream is PLAYING, it pauses playout of every stream
   (buffers kept, played frames not counted, reported as STARVED without counting an underrun) until a message arrives
   again. A link that has silently dropped then doesn't play its buffer to nobody while the phone falls back to the
   last position the PC confirmed.
6. When the connection ends, the PC stops and discards every stream at once.

### Streams

- Stream ids are chosen by the phone, unique within a connection.
- The FLAC frames are standard FLAC frames (RFC 9639): variable block size (blocking strategy 1, the frame header carries
  the first sample number), with the sample rate and sample size coded in the frame header itself (never "from
  STREAMINFO"), and with their CRC-8 and CRC-16. A receiver can decode them with any FLAC decoder, given those frames;
  no STREAMINFO is sent. A frame that fails its CRC means a broken stream: close the connection.
- A stream starts paused. The PC starts playing it once it is playing (STREAM_PLAY) and either has enough buffered
  (below) or has been drained.
- Enough buffered: the start threshold, one more threshold for each underrun the stream has had (at most four), but
  four thresholds unless audio is known to arrive with room to spare: at least 1.15x real time, measured over the
  last 2 s once there is 1 s of history (a link that went quiet counts as slow). Not yet known counts as no room: a
  link at exactly real time started on 1 s and drained to an underrun a few seconds in. A Bluetooth link that starts slowly (seen: a quarter
  of real time for the first seconds, then 1.0–1.5x) otherwise starts on 1 s and runs dry twice before the buffer
  builds.
- PAUSE stops playback at once (the buffer is kept); PLAY continues from there.
- Gain changes apply at the moment they arrive, ramped over 10 ms.
- Played frames count frames actually played by the output device (its clock), never more than were received.
- If a stream runs dry while playing and wasn't drained, the PC plays silence for it, doesn't count it as played, adds 1
  to its underruns and reports STARVED until enough is buffered again (as above).
- After DRAIN and the last frame played, the stream reports ENDED until it is closed.

### The queue on the PC

The PC shows the queue as text (no covers). To keep it from costing the audio anything:

- The phone sends QUEUE, then only a window: the song playing, 20 before and 50 after (about 10 KB). The PC asks for
  more (QUEUE_REQUEST) as the list is scrolled, and keeps what it has for that version.
- When the queue only moves on (next song), only QUEUE goes (the current position); the items are the same.
- QUEUE itself (a few bytes) goes at once, so the song playing is marked as soon as it changes. The songs
  (QUEUE_ITEMS) go after audio: the phone sends them when no audio is waiting, or at least one every 500 ms, so a long
  queue can't hold the music up; after a change, the 25 around the song playing go first.
- A song picked on the PC is marked there at once; the phone's QUEUE confirms it a moment later.

### Wired (USB, through adb)

Over a USB cable the same protocol runs on TCP, carried by adb's reverse forwarding, so nothing but the cable and
USB debugging is needed (no driver, no network):

- The PC listens on TCP `127.0.0.1:47820` (loopback only: nothing on a network can reach it) beside Bluetooth.
- The PC runs `adb reverse tcp:47820 tcp:47820` for each authorised device adb reports (again when one comes back),
  with the `adb` it finds (on PATH, the Android SDK's, or the platform-tools it downloaded from Google at the listener's
  request).
- The phone, while the bridge is on, USB debugging is on and it's plugged in, tries `127.0.0.1:47820` every few
  seconds. When it answers, the phone moves the whole session there (a BYE 0 to the Bluetooth one, then HELLO on the
  wire), and back to Bluetooth when the wire goes. A probe may open a connection and close it before HELLO: the PC
  treats that as nothing.
- On the wire the phone always sends lossless (the Opus setting is for a weak link).

### Reconnecting from the PC

The phone always makes the connection. While the bridge is on it also listens, on RFCOMM service
`b8f1d1a4-5e3c-4c0e-9a3b-7d2f6c41e9a8` (the doorbell): the PC it's set to use connecting there and hanging up has the
phone connect to it now (no message is exchanged). That's the PC's Reconnect, also after a Disconnect on the PC, which
leaves the phone waiting to be asked. The phone ignores other devices knocking.

### Lists, search and lyrics on the PC

Library songs, Downloads, Local files, each playlist and search results are lists on the PC, loaded as the queue is (or
whole, with a list's Load all; Select all loads and picks every row, and Ctrl/Shift-click picks several, for SONG_ACTIONS):
the PC asks for what it shows (LIST_REQUEST) and keeps what it has for the list's version; all of it goes after audio.
NOW_PLAYING's `title` etc. stay as they are; the PC asks for lyrics only while it shows them (LYRICS_REQUEST) and
draws them in time with its own clock (the place it shows, plus the offset), word by word when they're synced by word.

### Opus streams (low bitrate)

For a link that can't carry lossless (Settings → PC audio → Quality), the phone sends Opus instead: always 48 kHz (the
phone resamples a 44.1 kHz song first), 1 or 2 channels, 20 ms packets (960 frames), constant bit rate as chosen
(e.g. 256 kbit/s). Frames are counted at 48 kHz.

- The PC decodes every packet in order with one decoder per stream, drops the stream's first `pre-skip` decoded frames
  (the encoder's look-ahead), and appends the rest.
- A STREAM_AUDIO's frame count is how many frames the stream has after it, minus those before it (its first frame),
  counting decoded frames after the pre-skip (packets sent × 960 − pre-skip, and at the end the true total):
  the PC never appends past `first frame + frame count`. Decoded frames beyond that are held for the next message, and
  after DRAIN dropped (the last packet's padding). So `received` counts exactly the frames the phone handed over.
- The codec is chosen per stream (the setting applies from the next seek, skip or song).

### PC playback

- Each stream is its own WASAPI shared-mode stream on the default render device (multimedia role), 32-bit float at the
  stream's sample rate and channel count, with `AUTOCONVERTPCM | SRC_DEFAULT_QUALITY` so Windows converts only what
  differs from the device's format. Samples are converted exactly (16 and 24-bit integers fit float losslessly) and the
  stream gain is the only arithmetic applied.
- When the default device changes, every stream moves to the new device and keeps its buffer and counters.
- All streams belong to the app's one audio session, so the app is one entry in the Volume Mixer; the app's own volume
  slider is that session's volume. The phone has no say over it.

## Lyrics enhancement on the PC

Prismatica times lyrics word by word and separates a song's voice (for Sing and for cleaner timing) on the phone, with
small engines (HTDemucs and a 4-bit Qwen3-ForcedAligner, ONNX). A PC with a GPU does both with bigger models, faster:
on an RX 9070 XT a 3½-minute song separates in about 18 s and is timed in under a second.

- **Engines.** Separation: BS-PolarFormer (ZFTurbo's Music-Source-Separation-Training, MIT; float16 weights). Timing:
  Qwen3-ForcedAligner-0.6B (Qwen, Apache-2.0) at full precision (bfloat16), the same model the phone runs in 4-bit.
  Both run on PyTorch for the PC's GPU, through `pymss` (MIT) and `qwen-asr` (Apache-2.0): AMD's ROCm 7.2.1 build
  for a Radeon, or PyTorch's own CUDA 12.8 build for an NVIDIA card (RTX 20 to 50 series), chosen by the setup from the
  PC's display adapters (NVIDIA first when there are both). The measurements below are the AMD card's; the CUDA build
  is set up the same way and hasn't been tried on an NVIDIA card yet.
- **Where.** `pc-bridge/enhance/prism_enhance.py`, started by Prismatica Bridge and kept running so the models stay
  loaded; it answers JSON lines on stdin/stdout and reads and writes raw 16-bit PCM files (its docstring has the
  requests). Its Python, packages and models live in `%LOCALAPPDATA%\PrismaticaBridge\enhance`, set up from the bridge's
  window: uv, then the GPU's PyTorch wheels and the models, which the bridge downloads itself with a progress bar (carrying on
  where a dropped download stopped; the models checked by their SHA-256), then a short check on the GPU.
- **Shown on both sides.** The bridge's window shows the job it's on (the song, separating or timing, receiving,
  working or sending, with a bar, and how many wait). The phone's enhancement sheet says the PC does the work (its name
  and GPU) while the PC's engine is on the cable, and marks a job running there.
- **Only over the cable.** A song is tens of megabytes each way (16-bit PCM up, two stems down), which a Bluetooth link
  playing music can't spare. The PC sends ENGINE, and takes JOB, only on the wired link.
- **The phone stays in charge.** It decides what to enhance (its queue, its settings), plans the aligner's pieces and
  units as for its own engine (readings for Japanese included), and stores the results as its own: the stems for
  Sing, the word timings as the lyrics overlay. What the PC returns replaces the phone's engine, nothing else; with the
  cable out, the phone's own engines work as before.
- **Losing the PC.** A job whose connection to the PC ends (the cable out, the bridge closed) isn't failed: it goes
  back to the front of the queue (the PC drops what it had of it), and the queue waits for the PC rather than carrying
  on with the phone's own engines. So does a run that has been on the PC when the PC is gone between two jobs. It
  carries on by itself as soon as the PC's engine is offered again over the cable; Cancel empties it meanwhile.
- **Fixes found on the real song** (measured against Apple Music's line times, 45 lines):
  - ROCm's fast attention needs q, k and v of one width; PolarFormer's PoPE has v half as wide, and PyTorch quietly
    fell back to the plain path (12 GB, 5× slower). v is padded with zeros: the same attention, exactly.
  - MIOpen prepares convolution kernels for every new input length (20–37 s before each song's timing): it is turned
    off; PyTorch's own convolution takes 0.5 s for any length.
  - The aligner sometimes leaves a line's first or last characters with the neighbouring line, across an instrumental
    break (a 20 s error). A line with a silent gap of more than 1.5 s inside it has its smaller side moved up against
    the rest (`AlignRepair` on the phone).
  - When the lyrics have line times, those are better line starts than the aligner's (median 59 ms off Apple's against
    119 ms). A line whose aligned start is more than 0.3 s from its own time is moved onto it whole, keeping its words'
    spacing: the aligner's job is the words inside a line. Median 65 ms, 90 % within 212 ms.
  - Japanese and Chinese go to the PC a character at a time (a kanji's reading shared among its characters): a long
    kana run sent as one unit was timed as one span and its characters spread evenly over it, which rushed.
  - The PC sends how sure the model was of each unit. A stretch it was guessing about (under 0.12; lines it couldn't
    place came out at 0.00–0.10) is spread along the voice between the sure words around it, by syllables. Words the
    model piled onto one instant share out the time with the word that took it (日に日に: に over both に's, the
    second 日に piled on 近).
  - With readings (kanji given the dictionary's reading), the kanji as written are aligned too, and line by line the
    version the model was surer of is kept: a dictionary reading that isn't what's sung (春風 read しゅんぷう, sung
    はるかぜ) left the model guessing at 0.09, and as written it was 0.48 and where the song has it. On that song 2 of
    37 lines took the written version; overall the readings are the better choice (certainty 0.22 against 0.17).
  - Every word gets a real length: one with none, followed by a pause, moves to where the voice clearly comes back
    (頁 had been put a second early); each word's end runs on to the next while the voice carries on; a line's last
    word is held while the voice goes on.
  - A line opens at its first word when that's sung before the source's own time (Apple's ran half a second late:
    its first words were squeezed after it and tapping the line skipped them), and closes at its last.
  - Tried and not kept, as they changed nothing measurable on the song: timing finer than the model's 80 ms steps
    (a probability-weighted time), and aligning on the lead vocal only (a karaoke model after PolarFormer).
  - The whole song is aligned as one piece (up to 5 minutes; longer songs in the phone's usual pieces): aligning line
    by line in windows was worse (median 140–747 ms).
