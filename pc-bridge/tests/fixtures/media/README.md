# Media fixtures

Small files for `FfmpegDecoder` and `DecodeProbe` (tests `MediaDecoderTests`, `MediaProbeTests`): one deterministic
2.5 s stereo 48 kHz signal (120000 frames) in every container the library receives.

Made with the FFmpeg build `build.ps1` pins (`ffmpeg-n9.0.2-39-g7adfbe40dc-win64-lgpl-shared-9.0`, its `ffmpeg.exe`
in `tools/ffmpeg-cache/<build>/bin/`), from `pc-bridge/tests/fixtures/media`:

```sh
FF=../../../tools/ffmpeg-cache/ffmpeg-n9.0.2-39-g7adfbe40dc-win64-lgpl-shared-9.0/bin/ffmpeg.exe
$FF -y -f lavfi -i "aevalsrc=exprs='0.5*sin(2*PI*(300+400*t)*t)*(0.3+0.7*lt(mod(t*4\,1)\,0.3))|0.4*sin(2*PI*523.25*t)*exp(-6*mod(t\,0.5))':s=48000:d=2.5" \
    -c:a pcm_s16le -fflags +bitexact -map_metadata -1 source.wav
$FF -y -i source.wav -c:a libopus -b:a 96k     -fflags +bitexact -map_metadata -1 opus.webm
$FF -y -i source.wav -c:a aac -b:a 128k        -fflags +bitexact -map_metadata -1 aac.m4a
$FF -y -i source.wav -c:a libmp3lame -b:a 128k -fflags +bitexact -map_metadata -1 mp3.mp3
$FF -y -i source.wav -c:a flac                 -fflags +bitexact -map_metadata -1 flac.flac
$FF -y -i source.wav -c:a libvorbis -q:a 3     -fflags +bitexact -map_metadata -1 vorbis.ogg

# A FLAC with an attached cover (the audio stream must be chosen, never the picture).
$FF -y -f lavfi -i color=c=0x336699:s=200x200:d=1 -frames:v 1 -q:v 12 cover.jpg
$FF -y -i source.wav -i cover.jpg -map 0:a -map 1 -c:a flac -c:v mjpeg -disposition:v attached_pic \
    -fflags +bitexact -map_metadata -1 flac-cover.flac

# A lossless file whose first 2 s are silent: the probe still places frame 0 at 0 (no correlation needed).
$FF -y -i source.wav -af "volume=0:enable='lt(t,2)'" -c:a flac -fflags +bitexact -map_metadata -1 silent-start.flac

# A FLAC damaged mid-file: copy flac.flac and overwrite 2 KB at its middle with junk (invalid sync/residual).
python - <<'PY'
import pathlib
b = bytearray(pathlib.Path('flac.flac').read_bytes())
start, span = len(b) // 2, 2048
for i in range(span):
    b[start + i] = (i * 73 + 41) & 0xFF
pathlib.Path('flac-damaged.flac').write_bytes(b)
PY

# Other WAV depths, and the short intact WAV the broken chunk fixtures are spliced from.
$FF -y -i source.wav -c:a pcm_s24le -fflags +bitexact -map_metadata -1 wav-24bit.wav
$FF -y -i source.wav -c:a pcm_f32le -fflags +bitexact -map_metadata -1 wav-float.wav
$FF -y -i source.wav -t 0.2 -c:a pcm_s16le -fflags +bitexact -map_metadata -1 wav-short.wav
# wav-broken-list.wav, wav-odd-chunk.wav and wav-truncated-data.wav are spliced from wav-short.wav in the tests'
# fixture generator: a LIST whose size overruns the file, a 5-byte JUNK chunk, and a data size past the end.
```

| File | What it exercises |
| --- | --- |
| `source.wav` | the reference (16-bit PCM); WAV decoding |
| `flac.flac` | lossless, exact against the source |
| `opus.webm` | Opus in Matroska/WebM: CodecDelay (pre-skip 312), DiscardPadding at the end, millisecond timestamps |
| `aac.m4a` | AAC-LC in MP4 with an edit list (media time 1024: the encoder's priming) |
| `mp3.mp3` | LAME with its Xing/LAME header (delay 1105 including the decoder's 529, end padding) |
| `vorbis.ogg` | Vorbis in Ogg (granule positions trim both ends) |
| `flac-cover.flac` | FLAC with an attached mjpeg cover as a second stream: the audio stream is picked, never the picture |
| `silent-start.flac` | lossless with a silent first 2 s: the probe places frame 0 at 0 without correlating |
| `flac-damaged.flac` | a FLAC with a 2 KB junk span at its middle: the damaged frames play as silence, the timeline stays exact |
| `wav-24bit.wav`, `wav-float.wav` | 24-bit integer and 32-bit float PCM: the in-house WavDecoder's conversions |
| `wav-short.wav` | 0.2 s intact 16-bit PCM, the reference for the broken-chunk fixtures |
| `wav-broken-list.wav` | a LIST chunk whose size overruns the file, spliced before `data` |
| `wav-odd-chunk.wav` | a 5-byte JUNK chunk (with its pad byte) before `data` |
| `wav-truncated-data.wav` | a `data` chunk whose declared size runs past the file |

The signal: left a rising chirp gated at 4 Hz (sharp edges for the offset probe), right a 523 Hz tone decaying every
0.5 s. The encoders aren't guaranteed bit-identical across FFmpeg versions; regenerate them all together if needed.
