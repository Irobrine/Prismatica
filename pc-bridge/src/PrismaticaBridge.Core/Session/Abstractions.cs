using System.Diagnostics;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge.Core.Session;

/// <summary>One accepted connection: an ordered, reliable byte stream (RFCOMM, TCP, or in-memory in tests).</summary>
public interface IBridgeTransport : IDisposable
{
    Stream Stream { get; }

    /// <summary>Who is on the other end, for logs (e.g. a Bluetooth address).</summary>
    string RemoteDescription { get; }

    /// <summary>
    /// Ends the sending direction after everything written (TCP/RFCOMM: shutdown(SD_SEND)), so the peer reads all of it
    /// and then end-of-stream. The receiving direction stays open until <see cref="IDisposable.Dispose"/>.
    /// </summary>
    void ShutdownOutput();
}

/// <summary>Accepts connections. <see cref="Accept"/> blocks; disposing the listener makes it throw.</summary>
public interface IBridgeListener : IDisposable
{
    /// <summary>What it listens on, for the UI (e.g. "RFCOMM channel 5", "TCP 127.0.0.1:47820").</summary>
    string Description { get; }

    IBridgeTransport Accept();
}

/// <summary>The output device's mix format, sent in OUTPUT.</summary>
public readonly record struct OutputDeviceInfo(string Name, uint SampleRate, ushort Channels, ushort BitsPerSample);

/// <summary>Plays one stream's <see cref="StreamBuffer"/> until disposed.</summary>
public interface IStreamOutput : IDisposable
{
}

/// <summary>The audio side of the bridge (WASAPI in the app, fakes in tests).</summary>
public interface IAudioOutputFactory
{
    /// <summary>Creates the output of a newly opened stream. Must not block for long and must not throw.</summary>
    IStreamOutput CreateOutput(StreamBuffer buffer, uint channelMask);

    /// <summary>The current default output, for OUTPUT messages.</summary>
    OutputDeviceInfo CurrentOutput { get; }
}

/// <summary>A monotonic millisecond clock (injectable for tests).</summary>
public interface IBridgeClock
{
    long NowMs { get; }
}

public sealed class SystemBridgeClock : IBridgeClock
{
    private readonly Stopwatch _sw = Stopwatch.StartNew();
    public long NowMs => _sw.ElapsedMilliseconds;
}

public interface IBridgeLog
{
    void Info(string message);
    void Warn(string message);
    void Error(string message, Exception? exception = null);

    /// <summary>Detail not worth the log by default (e.g. the phone's reachability probes); dropped unless a log keeps it.</summary>
    void Debug(string message) { }
}

public sealed class NullBridgeLog : IBridgeLog
{
    public static readonly NullBridgeLog Instance = new();
    public void Info(string message) { }
    public void Warn(string message) { }
    public void Error(string message, Exception? exception = null) { }
}
