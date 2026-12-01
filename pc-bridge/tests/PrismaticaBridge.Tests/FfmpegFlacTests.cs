using System.Diagnostics;
using PrismaticaBridge.Core.Flac;
using Xunit.Abstractions;

namespace PrismaticaBridge.Tests;

/// <summary>
/// Encodes generated WAV files with ffmpeg's FLAC encoder (several compression levels and options), then splits the
/// .flac into frames and decodes them one by one with <see cref="FlacFrameDecoder"/>, comparing sample-exact with the
/// source. Each frame is also rewritten to variable block size (as the phone sends) and decoded again. Skipped when
/// ffmpeg isn't on PATH.
/// </summary>
public class FfmpegFlacTests : IClassFixture<FfmpegFlacTests.TempDir>
{
    private readonly ITestOutputHelper _out;
    private readonly TempDir _dir;

    public FfmpegFlacTests(ITestOutputHelper output, TempDir dir)
    {
        _out = output;
        _dir = dir;
    }

    public sealed class TempDir : IDisposable
    {
        public string Path { get; } = System.IO.Path.Combine(System.IO.Path.GetTempPath(), "prism-bridge-flac-" + Guid.NewGuid().ToString("N")[..8]);
        public TempDir() => Directory.CreateDirectory(Path);
        public void Dispose()
        {
            try { Directory.Delete(Path, true); } catch { /* best effort */ }
        }
    }

    private static readonly Lazy<bool> FfmpegAvailable = new(() =>
    {
        try
        {
            var p = Process.Start(new ProcessStartInfo("ffmpeg", "-hide_banner -version")
            { RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false, CreateNoWindow = true });
            if (p is null) return false;
            p.StandardOutput.ReadToEnd();
            p.WaitForExit(10000);
            return p.ExitCode == 0;
        }
        catch { return false; }
    });

    public enum Sig { SineNoise, Silence, Square, LowBitsZero, Noise }

    public static IEnumerable<object[]> Cases()
    {
        // name, rate, channels, bits, signal, frames, compression level, extra ffmpeg args
        object[] C(int rate, int ch, int bits, Sig sig, int frames, int level, string extra = "") =>
            new object[] { rate, ch, bits, sig, frames, level, extra };

        foreach (int level in new[] { 0, 5, 8, 12 })
        {
            yield return C(44100, 2, 16, Sig.SineNoise, 44100, level);
            yield return C(48000, 2, 24, Sig.SineNoise, 30000, level);
        }
        yield return C(44100, 2, 16, Sig.Noise, 20000, 12);
        yield return C(96000, 2, 24, Sig.Noise, 40000, 8);
        yield return C(96000, 2, 24, Sig.SineNoise, 50000, 12, "-lpc_type cholesky -lpc_passes 2");
        yield return C(22050, 1, 16, Sig.SineNoise, 22050, 5);
        yield return C(8000, 1, 16, Sig.SineNoise, 9000, 12);
        yield return C(44100, 1, 16, Sig.Silence, 10000, 5);
        yield return C(44100, 2, 16, Sig.Square, 12000, 5);
        yield return C(48000, 2, 24, Sig.Square, 12000, 12);
        yield return C(44100, 2, 16, Sig.LowBitsZero, 20000, 8);
        yield return C(48000, 2, 24, Sig.LowBitsZero, 20000, 5);
        yield return C(48000, 6, 24, Sig.SineNoise, 15000, 8);
        yield return C(48000, 8, 16, Sig.SineNoise, 15000, 5);
        yield return C(44100, 6, 16, Sig.SineNoise, 15000, 12);
        yield return C(48000, 8, 24, Sig.SineNoise, 12000, 12);
        yield return C(44100, 2, 16, Sig.SineNoise, 20000, 5, "-frame_size 1000");
        yield return C(44100, 2, 16, Sig.SineNoise, 20000, 5, "-frame_size 100");
        yield return C(48000, 1, 24, Sig.SineNoise, 20000, 8, "-frame_size 4097");
        yield return C(44100, 2, 16, Sig.SineNoise, 20000, 12, "-frame_size 333");
        yield return C(11025, 2, 16, Sig.SineNoise, 11025, 5);
        yield return C(12000, 1, 16, Sig.SineNoise, 12000, 5);
        yield return C(44100, 2, 16, Sig.SineNoise, 20000, 8, "-lpc_type fixed");
        yield return C(44100, 2, 16, Sig.SineNoise, 20000, 8, "-lpc_type none");
        yield return C(44100, 2, 16, Sig.SineNoise, 20000, 8, "-lpc_type levinson -exact_rice_parameters 1");
        foreach (string mode in new[] { "indep", "left_side", "right_side", "mid_side" })
            yield return C(44100, 2, 16, Sig.SineNoise, 20000, 8, "-ch_mode " + mode);
        yield return C(44100, 2, 16, Sig.SineNoise, 20000, 12, "-min_prediction_order 32 -max_prediction_order 32 -prediction_order_method search");
        yield return C(96000, 2, 32, Sig.SineNoise, 10000, 5, "-strict experimental");
    }

    [SkippableTheory]
    [MemberData(nameof(Cases))]
    public void DecodesFfmpegFlacSampleExact(int rate, int channels, int bits, Sig sig, int frames, int level, string extra)
    {
        Skip.IfNot(FfmpegAvailable.Value, "ffmpeg is not on PATH: FLAC decoder tests against ffmpeg skipped");
        string name = $"{rate}_{channels}ch_{bits}b_{sig}_L{level}_{extra.Replace(" ", "").Replace("-", "_")}";
        string wav = Path.Combine(_dir.Path, name + ".wav");
        string flac = Path.Combine(_dir.Path, name + ".flac");
        var source = Generate(rate, channels, bits, sig, frames);
        WriteWav(wav, rate, channels, bits, source);

        var (code, err) = Run("ffmpeg", $"-hide_banner -loglevel error -y -i \"{wav}\" -c:a flac -compression_level {level} {extra} \"{flac}\"");
        if (bits == 32 && code != 0)
        {
            Skip.If(true, $"this ffmpeg can't encode 32-bit FLAC: {err.Trim()}");
        }
        Assert.True(code == 0, $"ffmpeg failed ({code}): {err}");

        byte[] file = File.ReadAllBytes(flac);
        var info = FlacFile.ReadMetadata(file, out int pos);
        Assert.Equal(rate, info.SampleRate);
        Assert.Equal(channels, info.Channels);
        Assert.Equal(bits, info.BitsPerSample);

        var stats = new FlacDecodeStats();
        var decoder = new FlacFrameDecoder(info.SampleRate, info.BitsPerSample) { Stats = stats };
        var variableDecoder = new FlacFrameDecoder();
        long sample = 0;
        int frameCount = 0;
        while (pos < file.Length)
        {
            var frameSpan = file.AsSpan(pos);
            int len = decoder.Decode(frameSpan, out var h);
            Assert.Equal(channels, h.Channels);
            Assert.Equal(bits, h.BitsPerSample);
            Assert.Equal(sample, (long)h.FirstSample(info.MaxBlockSize));
            var pcm = decoder.Samples;
            for (int i = 0; i < pcm.Length; i++)
            {
                if (pcm[i] != source[sample * channels + i])
                    Assert.Fail($"frame {frameCount}, sample {sample + i / channels}, channel {i % channels}: expected {source[sample * channels + i]}, got {pcm[i]}");
            }

            // The same frame as the phone sends it: variable block size, sample number in the header, no STREAMINFO.
            var v = FlacFile.ToVariableBlockSize(frameSpan[..len], (ulong)sample, info.SampleRate, info.BitsPerSample);
            Assert.Equal(v.Length, variableDecoder.Decode(v, out var vh));
            Assert.True(vh.VariableBlockSize);
            Assert.Equal((ulong)sample, vh.CodedNumber);
            Assert.True(variableDecoder.Samples.SequenceEqual(pcm));

            sample += h.BlockSize;
            pos += len;
            frameCount++;
        }
        Assert.Equal(frames, sample);
        _out.WriteLine($"{name}: {file.Length} bytes, {frameCount} frames; {stats}");

        if (level == 12 && sig is Sig.SineNoise or Sig.Noise && extra.Length == 0)
            Assert.True(stats.Lpc > 0, "compression level 12 should use LPC subframes");
        if (extra.Contains("max_prediction_order 32"))
            Assert.Equal(32, stats.MaxLpcOrder);
        if (sig == Sig.LowBitsZero) Assert.True(stats.WastedBits > 0, "expected wasted-bits subframes");
        if (sig == Sig.Silence) Assert.True(stats.Constant > 0);
    }

    [SkippableFact]
    public void CoverageAcrossCases_IncludesRice2AndHighLpcOrders()
    {
        Skip.IfNot(FfmpegAvailable.Value, "ffmpeg is not on PATH");
        // 24-bit full-scale noise needs Rice parameters above 14: the 5-bit form.
        string wav = Path.Combine(_dir.Path, "rice2.wav"), flac = Path.Combine(_dir.Path, "rice2.flac");
        var src = Generate(48000, 2, 24, Sig.Noise, 20000);
        WriteWav(wav, 48000, 2, 24, src);
        var (code, err) = Run("ffmpeg", $"-hide_banner -loglevel error -y -i \"{wav}\" -c:a flac -compression_level 12 \"{flac}\"");
        Assert.True(code == 0, err);
        var file = File.ReadAllBytes(flac);
        var info = FlacFile.ReadMetadata(file, out int pos);
        var stats = new FlacDecodeStats();
        var d = new FlacFrameDecoder(info.SampleRate, info.BitsPerSample) { Stats = stats };
        long sample = 0;
        while (pos < file.Length)
        {
            pos += d.Decode(file.AsSpan(pos), out var h);
            Assert.True(d.Samples.SequenceEqual(src.AsSpan((int)(sample * 2), h.BlockSize * 2)));
            sample += h.BlockSize;
        }
        _out.WriteLine(stats.ToString());
        Assert.True(stats.Rice2 > 0, "expected 5-bit Rice parameters");
    }

    // ---- Signals and WAV ----

    internal static int[] Generate(int rate, int channels, int bits, Sig sig, int frames)
    {
        var rnd = new Random(rate ^ (channels * 31) ^ (bits * 7) ^ (int)sig);
        long max = (1L << (bits - 1)) - 1, min = -max - 1;
        var s = new int[frames * channels];
        for (int i = 0; i < frames; i++)
        {
            for (int c = 0; c < channels; c++)
            {
                double t = (double)i / rate;
                double v = sig switch
                {
                    Sig.Silence => 0,
                    Sig.Square => ((int)(t * (220 + 50 * c) * 2) & 1) == 0 ? 1.0 : -1.0,
                    Sig.Noise => rnd.NextDouble() * 2 - 1,
                    _ => 0.6 * Math.Sin(2 * Math.PI * (440 + 110 * c) * t) + 0.25 * Math.Sin(2 * Math.PI * 3150 * t) + 0.05 * (rnd.NextDouble() * 2 - 1),
                };
                long q = v >= 1.0 ? max : v <= -1.0 ? min : (long)Math.Round(v * max);
                if (sig == Sig.LowBitsZero) q &= ~((1L << (bits / 3)) - 1);
                s[i * channels + c] = (int)Math.Clamp(q, min, max);
            }
        }
        return s;
    }

    internal static void WriteWav(string path, int rate, int channels, int bits, int[] samples)
    {
        int bytesPer = bits / 8;
        bool extensible = channels > 2 || bits > 16;
        using var w = new BinaryWriter(File.Create(path));
        int dataLen = samples.Length * bytesPer;
        int fmtLen = extensible ? 40 : 16;
        w.Write("RIFF"u8); w.Write(4 + 8 + fmtLen + 8 + dataLen); w.Write("WAVE"u8);
        w.Write("fmt "u8); w.Write(fmtLen);
        w.Write((ushort)(extensible ? 0xFFFE : 1)); w.Write((ushort)channels); w.Write(rate);
        w.Write(rate * channels * bytesPer); w.Write((ushort)(channels * bytesPer)); w.Write((ushort)bits);
        if (extensible)
        {
            w.Write((ushort)22); w.Write((ushort)bits); w.Write(PrismaticaBridge.Core.Streams.ChannelMasks.Default(channels));
            w.Write(new Guid("00000001-0000-0010-8000-00aa00389b71").ToByteArray());
        }
        w.Write("data"u8); w.Write(dataLen);
        var buf = new byte[dataLen];
        for (int i = 0; i < samples.Length; i++)
        {
            int v = samples[i];
            for (int b = 0; b < bytesPer; b++) buf[i * bytesPer + b] = (byte)(v >> (8 * b));
        }
        w.Write(buf);
    }

    internal static (int code, string stderr) Run(string exe, string args)
    {
        var p = Process.Start(new ProcessStartInfo(exe, args)
        { RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false, CreateNoWindow = true })!;
        var err = p.StandardError.ReadToEndAsync();
        p.StandardOutput.ReadToEnd();
        p.WaitForExit(120000);
        return (p.ExitCode, err.Result);
    }
}
