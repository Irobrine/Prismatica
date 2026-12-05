using PrismaticaBridge.Core.Dsp;
using PrismaticaBridge.Core.Library;

namespace PrismaticaBridge.Local;

/// <summary>
/// Skip silence for the PC's player: <see cref="EdgeSilence"/>'s decision, worked out ahead on a song's first and last
/// 10 s instead of while it plays, as the frames to start and stop at. The same rule: a frame is silent when every
/// channel's 16-bit sample is within ±0.002 of full scale; the silence before the first sound is left out when the sound
/// comes within 10 s (else nothing is), and the silence after the last sound only as far as it lies in the last 10 s.
/// </summary>
internal static class LocalEdges
{
    private const float Silence = 0.002f;

    /// <summary>The frames to play, [<c>Start</c>, <c>End</c>), of a file of about <paramref name="frames"/> frames.</summary>
    public static (long Start, long End) Find(IAudioFileDecoder decoder, long frames)
    {
        int rate = decoder.SampleRate, channels = decoder.Channels;
        long edge = (long)(EdgeSilence.EdgeSeconds * rate);
        var buffer = new float[4096 * channels];

        // The start: the first sound within the first 10 s.
        long start = 0;
        decoder.Seek(0);
        long pos = 0;
        bool found = false;
        while (pos < edge && !found)
        {
            int n = decoder.Read(buffer, (int)Math.Min(4096, edge - pos));
            if (n <= 0) break;
            for (int f = 0; f < n; f++)
                if (Sound(buffer, f, channels)) { start = pos + f; found = true; break; }
            pos += n;
        }
        if (!found) start = 0;

        // The end: read the last 10 s (or what the container's length leaves) to the real end.
        long tailFrom = Math.Max(0, frames - edge);
        decoder.Seek(tailFrom);
        pos = tailFrom;
        long lastSound = -1;
        while (true)
        {
            int n = decoder.Read(buffer, 4096);
            if (n <= 0) break;
            for (int f = 0; f < n; f++)
                if (Sound(buffer, f, channels)) lastSound = pos + f;
            pos += n;
        }
        long total = Math.Max(pos, tailFrom);
        // Silence is held back (and dropped at the end) only in the song's last 10 s.
        long end = Math.Max(lastSound + 1, total - edge);
        end = Math.Clamp(end, 0, total);
        if (end <= start) return (0, total);
        return (start, end);
    }

    private static bool Sound(float[] buffer, int frame, int channels)
    {
        int at = frame * channels;
        for (int c = 0; c < channels; c++)
        {
            // As the 16-bit chain sees it (RenderPipeline.ToShort), then EdgeSilence's float.
            float v = Math.Clamp(MathF.Round(buffer[at + c] * 32768f), short.MinValue, short.MaxValue) / 32768f;
            if (v > Silence || v < -Silence) return true;
        }
        return false;
    }
}
