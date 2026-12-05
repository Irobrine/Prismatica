using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge.Tests;

/// <summary>A one-direction blocking byte pipe.</summary>
internal sealed class BytePipe
{
    private readonly object _lock = new();
    private readonly Queue<byte> _data = new();
    private bool _writerClosed, _readerClosed;

    public void Write(ReadOnlySpan<byte> bytes)
    {
        lock (_lock)
        {
            if (_writerClosed || _readerClosed) throw new IOException("pipe closed");
            foreach (var b in bytes) _data.Enqueue(b);
            Monitor.PulseAll(_lock);
        }
    }

    public int Read(Span<byte> buffer)
    {
        lock (_lock)
        {
            while (_data.Count == 0 && !_writerClosed && !_readerClosed) Monitor.Wait(_lock);
            if (_readerClosed) throw new ObjectDisposedException("pipe");
            int n = 0;
            while (n < buffer.Length && _data.Count > 0) buffer[n++] = _data.Dequeue();
            return n; // 0 = writer closed and drained
        }
    }

    public void CloseWriter() { lock (_lock) { _writerClosed = true; Monitor.PulseAll(_lock); } }
    public void CloseReader() { lock (_lock) { _readerClosed = true; Monitor.PulseAll(_lock); } }
}

/// <summary>One end of an in-memory duplex connection.</summary>
internal sealed class PipeEnd : Stream
{
    private readonly BytePipe _in, _out;
    public PipeEnd(BytePipe input, BytePipe output) { _in = input; _out = output; }

    public static (PipeEnd a, PipeEnd b) Pair()
    {
        var ab = new BytePipe();
        var ba = new BytePipe();
        return (new PipeEnd(ba, ab), new PipeEnd(ab, ba));
    }

    public void ShutdownOutput() => _out.CloseWriter();

    public override int Read(byte[] buffer, int offset, int count) => _in.Read(buffer.AsSpan(offset, count));
    public override void Write(byte[] buffer, int offset, int count) => _out.Write(buffer.AsSpan(offset, count));
    public override void Flush() { }

    protected override void Dispose(bool disposing)
    {
        _out.CloseWriter();
        _in.CloseReader();
        base.Dispose(disposing);
    }

    public override bool CanRead => true;
    public override bool CanSeek => false;
    public override bool CanWrite => true;
    public override long Length => throw new NotSupportedException();
    public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();
}

internal sealed class PipeTransport : IBridgeTransport
{
    private readonly PipeEnd _end;
    public PipeTransport(PipeEnd end, string name) { _end = end; RemoteDescription = name; }
    public Stream Stream => _end;
    public string RemoteDescription { get; }
    public void ShutdownOutput() => _end.ShutdownOutput();
    public void Dispose() => _end.Dispose();
}

internal sealed class ManualClock : IBridgeClock
{
    public long NowMs { get; set; }
}

internal sealed class FakeAudio : IAudioOutputFactory
{
    public List<FakeOutput> Outputs { get; } = new();
    public OutputDeviceInfo CurrentOutput { get; set; } = new("Test Speakers", 48000, 2, 32);

    public IStreamOutput CreateOutput(StreamBuffer buffer, uint channelMask)
    {
        var o = new FakeOutput(buffer, channelMask);
        lock (Outputs) Outputs.Add(o);
        return o;
    }
}

internal sealed class FakeOutput : IStreamOutput
{
    public FakeOutput(StreamBuffer buffer, uint mask) { Buffer = buffer; Mask = mask; }
    public StreamBuffer Buffer { get; }
    public uint Mask { get; }
    public volatile bool Disposed;
    public void Dispose() => Disposed = true;
}

/// <summary>The phone's end of a session in tests.</summary>
internal sealed class TestPhone : IDisposable
{
    private readonly PipeEnd _end;
    private readonly MessageReader _reader;

    public TestPhone(BridgeServer server, string name = "phone")
    {
        var (phone, pc) = PipeEnd.Pair();
        _end = phone;
        _reader = new MessageReader(phone);
        server.Accept(new PipeTransport(pc, name));
    }

    public void Send(BridgeMessage m)
    {
        var b = MessageCodec.Encode(m);
        _end.Write(b, 0, b.Length);
    }

    public void SendRaw(byte[] bytes) => _end.Write(bytes, 0, bytes.Length);

    /// <summary>Next message, or null at end of stream; fails after a timeout.</summary>
    public BridgeMessage? Next(int timeoutMs = 5000)
    {
        var t = Task.Run(() =>
        {
            try { return _reader.Read(); }
            catch (ObjectDisposedException) { return null; }
            catch (IOException) { return null; }
        });
        if (!t.Wait(timeoutMs)) throw new TimeoutException("no message from the PC");
        return t.Result;
    }

    public T Expect<T>() where T : BridgeMessage
    {
        var m = Next();
        return Assert.IsType<T>(m);
    }

    public void ExpectEnd() => Assert.Null(Next());

    public void Hello(string name = "Pixel", ushort flags = 0)
    {
        Send(new HelloMessage(1, flags, name, "9.9"));
        Expect<WelcomeMessage>();
        Expect<OutputMessage>();
    }

    /// <summary>Proves nothing else is queued: a PING's PONG must be the very next message.</summary>
    public void ExpectNothingQueued(ulong token = 999)
    {
        Send(new PingMessage(token));
        Assert.Equal(new PongMessage(token), Next());
    }

    public void Dispose() => _end.Dispose();
}

internal static class SwitchGraceTestExtensions
{
    /// <summary>Lets the time a lost phone's state is kept (for another link) run out.</summary>
    public static void EndSwitchGrace(this BridgeServer server, ManualClock clock)
    {
        clock.NowMs += server.Options.SwitchGraceMs + 1;
        server.Tick();
    }
}
