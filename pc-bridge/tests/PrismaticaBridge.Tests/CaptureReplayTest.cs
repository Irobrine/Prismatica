using PrismaticaBridge.Core.Flac;
using PrismaticaBridge.Core.Protocol;
using Xunit.Abstractions;

namespace PrismaticaBridge.Tests;

/// <summary>
/// Replays a capture made by the Android side. Set PRISM_BRIDGE_CAPTURE to a directory with:
/// <list type="bullet">
/// <item><c>session.bin</c>: the raw phone → PC byte stream (messages back to back);</item>
/// <item><c>expected-&lt;streamId&gt;.pcm</c>: that stream's interleaved little-endian samples at its bits per sample
/// (16-bit as int16, 24-bit as 3-byte packed).</item>
/// </list>
/// Every message must parse, every STREAM_AUDIO frame must decode (CRCs included), continue its stream exactly
/// (first frame = frames so far, frame count = block size, rate/channels/depth as opened), and the decoded PCM must
/// equal the expected file byte for byte. Skipped without the variable.
/// </summary>
public class CaptureReplayTest
{
    private readonly ITestOutputHelper _out;
    public CaptureReplayTest(ITestOutputHelper output) => _out = output;

    private sealed class Replay
    {
        public required StreamOpenMessage Open;
        public readonly FlacFrameDecoder Decoder = new();
        public readonly MemoryStream Pcm = new();
        public ulong Frames;
        public int AudioMessages;
        public bool Drained, Closed;
    }

    [SkippableFact]
    public void ReplaysCaptureExactly()
    {
        string? dir = Environment.GetEnvironmentVariable("PRISM_BRIDGE_CAPTURE");
        Skip.If(string.IsNullOrEmpty(dir), "PRISM_BRIDGE_CAPTURE is not set: no capture to replay");
        string session = Path.Combine(dir!, "session.bin");
        Skip.IfNot(File.Exists(session), $"{session} doesn't exist");

        var streams = new Dictionary<uint, Replay>();
        var all = new List<Replay>();
        var counts = new Dictionary<string, int>();
        using var file = File.OpenRead(session);
        var reader = new MessageReader(file);
        BridgeMessage? m;
        int index = 0;
        while ((m = reader.Read()) is not null)
        {
            string name = m is UnknownMessage u ? $"unknown 0x{u.RawType:x2}" : m.Type.ToString();
            counts[name] = counts.GetValueOrDefault(name) + 1;
            switch (m)
            {
                case HelloMessage h:
                    Assert.Equal(ProtocolConstants.Version, h.Version);
                    _out.WriteLine($"HELLO from \"{h.PhoneName}\", app {h.AppVersion}");
                    break;
                case StreamOpenMessage o:
                    Assert.False(streams.ContainsKey(o.StreamId), $"stream {o.StreamId} opened twice");
                    Assert.Equal(StreamCodec.Flac, o.Codec);
                    Assert.InRange(o.Channels, (byte)1, (byte)8);
                    Assert.True(o.BitsPerSample is 16 or 24, $"bits per sample {o.BitsPerSample}");
                    var r = new Replay { Open = o };
                    streams[o.StreamId] = r;
                    all.Add(r);
                    break;
                case StreamAudioMessage a:
                {
                    Assert.True(streams.TryGetValue(a.StreamId, out var s), $"message {index}: audio for unknown stream {a.StreamId}");
                    Assert.False(s!.Drained, $"stream {a.StreamId}: audio after DRAIN");
                    Assert.True(a.FirstFrame == s.Frames, $"stream {a.StreamId}, message {index}: first frame {a.FirstFrame}, expected {s.Frames}");
                    int len = s.Decoder.Decode(a.Frame.Span, out var hdr);
                    Assert.Equal(a.Frame.Length, len);
                    Assert.True(hdr.VariableBlockSize, "frames must use blocking strategy 1");
                    Assert.NotEqual(0, hdr.SampleRateCode);
                    Assert.NotEqual(0, hdr.SampleSizeCode);
                    Assert.Equal(a.FirstFrame, hdr.CodedNumber);
                    Assert.Equal((int)a.FrameCount, hdr.BlockSize);
                    Assert.Equal((int)s.Open.SampleRate, hdr.SampleRate);
                    Assert.Equal(s.Open.Channels, hdr.Channels);
                    Assert.Equal(s.Open.BitsPerSample, hdr.BitsPerSample);
                    WritePcm(s.Pcm, s.Decoder.Samples, hdr.BitsPerSample);
                    s.Frames += a.FrameCount;
                    s.AudioMessages++;
                    break;
                }
                case StreamDrainMessage d:
                    if (streams.TryGetValue(d.StreamId, out var ds)) ds.Drained = true;
                    break;
                case StreamCloseMessage c:
                    if (streams.Remove(c.StreamId, out var cs)) cs.Closed = true;
                    break;
            }
            index++;
        }
        _out.WriteLine($"{index} messages: " + string.Join(", ", counts.Select(kv => $"{kv.Key} {kv.Value}")));

        int compared = 0;
        foreach (var s in all)
        {
            uint id = s.Open.StreamId;
            string expectedPath = Path.Combine(dir!, $"expected-{id}.pcm");
            _out.WriteLine($"stream {id}: {s.Open.BitsPerSample}-bit {s.Open.SampleRate} Hz {s.Open.Channels} ch, " +
                           $"{s.AudioMessages} frames, {s.Frames} sample frames, drained {s.Drained}, closed {s.Closed}");
            if (!File.Exists(expectedPath))
            {
                _out.WriteLine($"  no {Path.GetFileName(expectedPath)}: not compared");
                continue;
            }
            byte[] expected = File.ReadAllBytes(expectedPath);
            byte[] actual = s.Pcm.ToArray();
            int bytesPerFrame = s.Open.BitsPerSample / 8 * s.Open.Channels;
            int mismatch = FirstDifference(expected, actual);
            Assert.True(mismatch < 0,
                $"stream {id}: decoded PCM differs from {Path.GetFileName(expectedPath)} at byte {mismatch} (frame {mismatch / bytesPerFrame}); " +
                $"expected {expected.Length} bytes, decoded {actual.Length}");
            compared++;
            _out.WriteLine($"  matches {Path.GetFileName(expectedPath)} exactly ({expected.Length} bytes)");
        }
        Assert.True(all.Count > 0, "the capture opened no stream");
        Assert.True(compared > 0, "no expected-<streamId>.pcm file matched a stream in the capture");
    }

    private static void WritePcm(MemoryStream ms, ReadOnlySpan<int> samples, int bits)
    {
        int bytes = bits / 8;
        Span<byte> b = stackalloc byte[4];
        foreach (int v in samples)
        {
            for (int i = 0; i < bytes; i++) b[i] = (byte)(v >> (8 * i));
            ms.Write(b[..bytes]);
        }
    }

    private static int FirstDifference(byte[] a, byte[] b)
    {
        int n = Math.Min(a.Length, b.Length);
        for (int i = 0; i < n; i++) if (a[i] != b[i]) return i;
        return a.Length == b.Length ? -1 : n;
    }
}
